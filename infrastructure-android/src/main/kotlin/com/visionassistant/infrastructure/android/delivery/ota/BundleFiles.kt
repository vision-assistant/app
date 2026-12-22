package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.Sha256StreamVerifier
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

/** A receipt is local evidence of installation. The APK pins the trust root for the original downloads. */
internal class BundleFiles(
    private val root: File,
    private val expectedVersion: () -> String = { ReleasePin.VERSION },
    private val expectedCatalogSha: () -> String = { ReleasePin.CATALOG_SHA },
    private val matches: (BundleId, InstalledBundleReceipt) -> Boolean,
) {
    private val json = Json { ignoreUnknownKeys = false }
    private fun live(id: BundleId) = File(root, id.wireId)
    private fun backup(id: BundleId) = File(root, "${id.wireId}.previous")

    fun receipt(folder: File): InstalledBundleReceipt? {
        val f = File(folder, RECEIPT)
        if (Files.isSymbolicLink(folder.toPath()) || Files.isSymbolicLink(f.toPath()) || !f.isFile || f.length() !in 10L..MAX_RECEIPT_BYTES) return null
        return runCatching { json.decodeFromString(InstalledBundleReceipt.serializer(), f.readText()) }.getOrNull()
    }

    /** A fresh seal already hashed every member. Reject a missing file or swapped receipt at commit. */
    fun matchesSeal(id: BundleId, folder: File, checked: InstalledBundleReceipt): Boolean {
        if (checked.bundleId != id.wireId || checked.members.isEmpty() || receipt(folder) != checked ||
            !matches(id, checked) || !complete(id, folder, checked.installedTier, checked.dspArch)) return false
        val files = inventory(folder)
        return checked.members.keys == files.keys && checked.members.all { (name, entry) ->
            files.getValue(name).length() == entry.bytes
        }
    }

    private fun inventory(dir: File): Map<String, File> {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return emptyMap()
        val files = linkedMapOf<String, File>()
        dir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
            if (Files.isSymbolicLink(file.toPath())) return emptyMap()
            if (file.isFile) {
                val name = file.relativeTo(dir).invariantSeparatorsPath
                if (name != RECEIPT) files[name] = file
            }
        }
        return files
    }

    suspend fun seal(
        dir: File,
        id: BundleId,
        meta: InstalledBundleReceipt,
        preVerified: Map<String, InstalledFile> = emptyMap(),
        targetCatalogSha: String = expectedCatalogSha(),
        targetMatches: (BundleId, InstalledBundleReceipt) -> Boolean = matches,
    ): Boolean {
        if (!complete(id, dir, meta.installedTier, meta.dspArch)) return false
        File(dir, "receipt.tmp").delete()
        val files = inventory(dir)
        if (files.isEmpty() || files.keys.any {
            it.endsWith(".part") || it.endsWith(".part.chunks") || it.endsWith(".tmp")
        }) return false
        val digests = files.mapValues { (name, file) ->
            currentCoroutineContext().ensureActive()
            val verified = preVerified[name]
            if (verified != null && file.isFile && verified.bytes == file.length() &&
                verified.sha256.matches(HEX)) {
                // Single-pass SHA-256: skip redundant multi-GB re-read when ReleaseTransfer/ReuseModels
                // already verified this exact staging file's stream digest in the current session.
                InstalledFile(verified.bytes, verified.sha256.lowercase())
            } else {
                InstalledFile(file.length(), Sha256StreamVerifier.computeHex(file))
            }
        }
        val receipt = meta.copy(catalogSha256 = targetCatalogSha, members = digests)
        if (!targetMatches(id, receipt)) return false
        return writeReceipt(dir, receipt)
    }

    private fun writeReceipt(dir: File, receipt: InstalledBundleReceipt): Boolean {
        val bytes = json.encodeToString(InstalledBundleReceipt.serializer(), receipt).toByteArray()
        if (bytes.size > MAX_RECEIPT_BYTES) return false
        val next = File(dir, "receipt.tmp")
        return runCatching {
            if (Files.isSymbolicLink(next.toPath())) return false
            FileOutputStream(next).use { it.write(bytes); it.fd.sync() }
            val dest = File(dir, RECEIPT).toPath()
            try {
                Files.move(next.toPath(), dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(next.toPath(), dest, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.onFailure {
            runCatching { Files.deleteIfExists(next.toPath()) }
        }.getOrDefault(false)
    }

    suspend fun validate(id: BundleId, folder: File = live(id)): InstalledBundleReceipt? =
        inspect(id, folder, upgrade = false)

    // During an APK update, a changed release pin alone need not invalidate an unchanged 3 GB VLM.
    // Compare the complete target plan first, then rehash every member before rebinding the receipt.
    private suspend fun inspect(id: BundleId, folder: File, upgrade: Boolean): InstalledBundleReceipt? {
        val old = receipt(folder) ?: return null
        val targetVersion = expectedVersion()
        val targetSha = expectedCatalogSha()
        val changed = old.version != targetVersion || old.catalogSha256 != targetSha
        if (changed && !upgrade) return null
        val meta = if (changed) old.copy(
            version = targetVersion, catalogSha256 = targetSha, activeTier = old.installedTier
        ) else old
        if (meta.bundleId != id.wireId || meta.members.isEmpty() ||
            !complete(id, folder, meta.installedTier, meta.dspArch) || !matches(id, meta)) return null
        val files = inventory(folder)
        // This reserved file may remain if the process stopped before the atomic receipt rename.
        val pending = "receipt.tmp"
        if (upgrade && pending in files && pending !in meta.members && files.keys - pending == meta.members.keys) {
            if (!files.getValue(pending).delete()) return null
        } else if (files.keys != meta.members.keys) return null
        for ((name, entry) in meta.members) {
            currentCoroutineContext().ensureActive()
            val f = files.getValue(name)
            if (entry.bytes != f.length() || !entry.sha256.matches(HEX) ||
                !Sha256StreamVerifier.verifyFileDigestConstantTime(f, entry.sha256)) return null
        }
        currentCoroutineContext().ensureActive()
        if (changed && !writeReceipt(folder, meta)) return null
        return meta
    }

    suspend fun reuse(
        id: BundleId,
        staging: File,
        required: Map<String, InstalledFile>,
        verifiedOut: MutableMap<String, InstalledFile>? = null,
    ): Long {
        if (id == BundleId.RUNTIME) return 0L // Runtime members are unpacked from complete archives.
        val from = live(id)
        val prior = receipt(from)?.takeIf { it.bundleId == id.wireId } ?: return 0L
        return ReuseModels().stage(inventory(from), prior.members, staging, required, verifiedOut)
    }

    /** Both directory names are on noBackupFilesDir's filesystem. A killed process can recover the previous name. */
    fun publish(id: BundleId, staged: File): Boolean {
        val old = backup(id)
        val target = live(id)
        val sealed = receipt(staged) ?: return false
        if (sealed.bundleId != id.wireId || sealed.members.isEmpty()) return false
        if (target.exists()) {
            if (old.exists() && !old.deleteRecursively()) return false
            if (!target.renameTo(old)) return false
        }
        if (!staged.renameTo(target)) {
            if (!target.exists()) old.renameTo(target)
            return false
        }
        return true
    }

    fun finish(id: BundleId) {
        // Called only after the new target has passed verification.
        backup(id).deleteRecursively()
    }

    suspend fun recover(id: BundleId): InstalledBundleReceipt? {
        val target = live(id)
        val old = backup(id)
        val active = inspect(id, target, upgrade = true)
        if (active != null) {
            finish(id)
            return active
        }
        val previous = inspect(id, old, upgrade = true) ?: return null
        if (target.exists() && !target.deleteRecursively()) return null
        return if (old.renameTo(target)) previous else null
    }

    companion object {
        const val RECEIPT = "receipt.json"
        private const val MAX_RECEIPT_BYTES = 2L * 1024 * 1024
        private val HEX = Regex("[a-fA-F0-9]{64}")
        private val portable = mapOf(
            ModelRole.OBJECT_DETECTOR to listOf("detector"),
            ModelRole.TRAFFIC_SIGN to listOf("detector"),
            ModelRole.BANKNOTE_FUSION to listOf("detector", "classifier"),
            ModelRole.SPEECH_TO_TEXT to listOf("frontend", "encoder", "decoder"),
            ModelRole.TEXT_TO_SPEECH to listOf("piper_onnx_native"),
        )

        fun complete(id: BundleId, dir: File, tier: PortabilityTier, arch: String): Boolean {
            fun present(path: String) = File(dir, path).let { it.isFile && it.length() > 0L }
            val htp = tier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN
            return when (id) {
                BundleId.RUNTIME -> present("espeak-ng-data/phondata") && present("espeak-ng-data/phontab") &&
                    present("espeak-ng-data/phonindex") && present("espeak-ng-data/vi_dict") &&
                    (!htp || arch.isNotBlank() && File(dir, "dsp/$arch").walkTopDown().any {
                        it.isFile && it.length() > 0 && it.name.endsWith("Skel.so")
                    })
                BundleId.VLM -> if (htp) {
                    val core = listOf("genie_config.json", "embedding_weights.raw", "vision_encoder.bin", "tokenizer.json",
                        "htp_backend_ext_config.json").all(::present) && (1..4).all { present("part${it}_of_4.bin") }
                    if (!core) {
                        false
                    } else {
                        val r4Metadata = listOf("config.json", "preprocessor_config.json", "img-enc-htp.json",
                            "chat_template.json", "merges.txt")
                        val hasExtendedR4 = present("genie_config_lade.json") || r4Metadata.any(::present)
                        !hasExtendedR4 || r4Metadata.all(::present)
                    }
                } else {
                    present("Qwen3VL-4B-Instruct-Q4_K_M.gguf") && present("mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf")
                }
                BundleId.SPECIALISTS -> {
                    val flat = tier == PortabilityTier.TIER_3_PORTABLE_ORT_LITERT
                    val preferred = if (htp) "bin" else "dlc"
                    fun resolvedSubdir(model: ModelRole): String = model.allWireIds.firstOrNull { candidate ->
                        val onnxProbe = if (flat) "$candidate/${portable.getValue(model).first()}.onnx" else "$candidate/ort-onnx/${portable.getValue(model).first()}.onnx"
                        present(onnxProbe)
                    } ?: model.wireId
                    portable.all { (model, stems) ->
                        val base = resolvedSubdir(model)
                        stems.all { stem ->
                            val onnx = if (flat) "$base/$stem.onnx" else "$base/ort-onnx/$stem.onnx"
                            present(onnx) && (flat || model == ModelRole.TEXT_TO_SPEECH ||
                                present("$base/$stem.$preferred"))
                        }
                    } && present("moonshine-tiny-vi/tokenizer.json") && present("piper-vie/voice_config.json") &&
                        present("yolo11s-vietnam82/labels.json")
                }
            }
        }
    }
}
