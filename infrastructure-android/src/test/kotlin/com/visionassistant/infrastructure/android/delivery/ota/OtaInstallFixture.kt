package com.visionassistant.infrastructure.android.delivery.ota

import android.content.ContextWrapper
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.infrastructure.android.catalog.DeviceCapabilityProber
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import java.io.File
import java.nio.file.Path
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Actual planner, store, verifier, serializer and upgrade flow. Only transport and tensor content are synthetic. */
internal class OtaInstallFixture(
    val home: File,
    private val checkpoint: (String) -> Unit = {},
) {
    val state = File(home, "ota/state.json")
    private var applying = false
    private fun move(source: Path, target: Path) {
        if (applying) checkpoint("synced")
        OtaReleaseStore.replaceAtomically(source, target)
        if (applying) checkpoint("switched")
    }

    val metadata = OtaReleaseStore(
        state,
        OtaGateConfig(pinnedPublicKeyHex = OtaTestChannel.testPubHex),
        ::move,
    )
    private val policy = File("src/main/assets/model_catalog.json")
    val source = HttpReleaseModelSource(
        ReleasePin.BASE_URL, initialCatalog = BundledCatalog { File("src/main/assets/releases/catalog.json").readBytes() }, otaStore = metadata,
    )
    private val host = object : ContextWrapper(null) {
        override fun getApplicationContext() = this
        override fun getNoBackupFilesDir() = home
        override fun getSystemService(name: String): Any? = null
    }
    private val cpu = DeviceProfile(
        "maker", "phone", "GENERIC", "generic", "NONE", 8192, 4500, 8000, false, false,
        PortabilityTier.TIER_3_PORTABLE_ORT_LITERT, htpSmokeProbePassed = false, genieRuntimeReady = false,
    )
    private val index = ReleaseIndex(source, { cpu }) {
        val table = (2L..4L).associate { seq ->
            val payload = bytes(seq)
            val hash = OtaTestChannel.sha256(payload)
            hash to listOf("phondata", "phontab", "phonindex", "vi_dict").associate {
                "espeak-ng-data/$it" to InstalledFile(payload.size.toLong(), hash)
            }
        }
        Json.encodeToString(table).toByteArray()
    }
    val store = LocalModelStore(home, index, { policy.readText() })
    val transfers = mutableListOf<BundleId>()
    var offline = false
    var failOn: BundleId? = null

    private val transport = object : RemoteModelSource {
        override fun takeVerifiedFiles(stagingUnpackDirPath: String) = emptyMap<String, InstalledFile>()

        override suspend fun checkAvailability(bundleId: BundleId) = RemoteDeliveryStatus.Success(0L)

        override suspend fun downloadAndStageBundle(
            bundleId: BundleId,
            profile: DeviceProfile,
            stagingUnpackDirPath: String,
            downloadPartDirPath: String,
            onBytesProgress: (Long, Long) -> Unit,
        ): RemoteDeliveryStatus {
            checkpoint("before-$bundleId")
            if (failOn == bundleId) return RemoteDeliveryStatus.Failed(DeliveryErrorCode.NETWORK_UNAVAILABLE)
            val next = checkNotNull(source.pendingGeneration()).version.substringAfterLast('.').toLong()
            val plan = index.resolve(bundleId, profile, pending = true)
            transfers += bundleId
            for (path in plan.members.keys) {
                val output = File(stagingUnpackDirPath, path)
                output.parentFile!!.mkdirs()
                if (!output.exists()) output.writeBytes(bytes(next))
            }
            onBytesProgress(plan.transferBytes, plan.transferBytes)
            checkpoint("unsealed-$bundleId")
            return RemoteDeliveryStatus.Success(plan.transferBytes)
        }
    }

    val provisioner = ModelPackageProvisioner(
        host, DeviceCapabilityProber(host), store, transport, index,
        networkGateOverride = { if (offline) ProvisionStatus.NETWORK_ERROR else null },
        freeDiskBytesProvider = { Long.MAX_VALUE },
    )

    fun stage(seq: Long, contentSequence: Long = seq): Boolean {
        val payload = bytes(contentSequence)
        val size = payload.size.toLong()
        val sha = OtaTestChannel.sha256(payload)
        val bundles = ModelRole.entries.associate { role ->
            val names = when (role) {
                ModelRole.VISION_LANGUAGE -> listOf("Qwen3VL-4B-Instruct-Q4_K_M.gguf", "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf")
                ModelRole.TRAFFIC_SIGN -> listOf("detector.onnx", "labels.json")
                ModelRole.OBJECT_DETECTOR -> listOf("detector.onnx")
                ModelRole.BANKNOTE_FUSION -> listOf("detector.onnx", "classifier.onnx")
                ModelRole.SPEECH_TO_TEXT -> listOf("frontend.onnx", "encoder.onnx", "decoder.onnx", "tokenizer.json")
                ModelRole.TEXT_TO_SPEECH -> listOf("piper_onnx_native.onnx", "voice_config.json")
            }
            val tier = if (role == ModelRole.VISION_LANGUAGE) "tier3_gguf" else "tier3_ort_onnx"
            val files = names.map { ReleaseFileDto("models/${role.wireId}/v1/portable-ort/$it", size, sha) }
            role.wireId to ReleaseBundleDto(
                role.wireId, bundleVersion = "v1", tiers = mapOf(tier to ReleaseTierDto(files = files)),
            )
        }
        val catalog = ReleaseCatalogDto(
            version = "1.0.$contentSequence", repository = ReleasePin.REPOSITORY,
            toolchain = mapOf("qairt" to ReleasePin.QNN_SDK_ABI), bundles = bundles,
            runtimePackages = mapOf("espeak-ng-data" to ReleaseRuntimePackageDto(
                "runtime/espeak-ng-data.tar.gz", sizeBytes = size, sha256 = sha,
            )),
        )
        val raw = Json.encodeToString(catalog).toByteArray()
        val manifest = OtaTestChannel.signedManifestJson(seq = seq, version = catalog.version, catalogBytes = raw)
        return metadata.stagePendingOta(
            manifest, Json.decodeFromString(SignedChannelManifestDto.serializer(), manifest), raw, ReleasePin.BASE_URL,
        )
    }

    suspend fun apply(): ProvisionStatus {
        applying = true
        try {
            val requested = checkNotNull(source.pendingGeneration()).revision
            return provisioner.ensureUpdateReady(requested, wifiOnly = false).toList().last().status
        } finally {
            applying = false
        }
    }

    suspend fun verify(seq: Long, flat: Boolean = false, contentSequence: Long = seq) {
        val generation = OtaGeneration(checkNotNull(metadata.activeOtaRelease()).manifest)
        check(source.activeGeneration() == if (flat) null else generation)
        check(generation.sequence == seq && generation.version == "1.0.$contentSequence")
        check(metadata.currentGateConfig().minAcceptedCatalogSeq == seq)
        check(provisioner.areAllRequiredBundlesVerified())
        val root = if (flat) File(home, "models") else File(home, "model-sets/${generation.directoryName}")
        for (bundle in BundleId.entries) {
            val folder = File(root, bundle.wireId)
            val receipt = Json.decodeFromString(InstalledBundleReceipt.serializer(), File(folder, "receipt.json").readText())
            check(receipt.catalogSha256 == generation.sha && receipt.version == generation.version)
            check(receipt.members.all { (name, _) -> File(folder, name).readBytes().contentEquals(bytes(contentSequence)) })
        }
        for (role in ModelRole.entries) {
            val descriptor = store.getDescriptor(role)
            check(File(descriptor.runtimeRootPath).parentFile == root && File(descriptor.artifactRootPath).parentFile == root)
            check(descriptor.bundleVersion.startsWith(generation.sha + ":" + generation.version + ":"))
        }
    }

    private fun bytes(seq: Long) = "fixture-generation-$seq".toByteArray()
}
