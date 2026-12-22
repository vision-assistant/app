package com.visionassistant.e2e

import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** Never run a prediction against the catalog defaults returned before receipt verification. */
internal suspend fun installedDescriptors(store: ModelStore): Map<ModelRole, ModelDescriptor> {
    for (id in BundleId.entries) {
        check(store.isBundleVerified(id)) { "Missing or invalid E2E bundle: ${id.wireId}" }
    }
    return ModelRole.entries.associateWith { role ->
        store.getDescriptor(role).also { descriptor ->
            check(descriptor.modelId == role && descriptor.bundleVersion.isNotBlank() &&
                descriptor.installedTier != null && descriptor.artifactRootPath.isNotBlank() &&
                descriptor.runtimeRootPath.isNotBlank()) { "Unbound E2E descriptor: ${role.wireId}" }
        }
    }
}

/** Imported receipts live in a private test home. No path here can reset a production OTA set. */
internal class DatasetImport(private val source: File, private val appHome: File) {
    val home = File(appHome, "dataset-import")
    private val destination = File(home, "models")
    private val buffer = ByteArray(256 * 1024)
    private val bundles = BundleId.entries.map { it.wireId }.toSet()

    fun stage(reset: Boolean) {
        val src = source.canonicalFile.toPath()
        val privateRoot = appHome.canonicalFile.toPath()
        require(!src.startsWith(privateRoot) && !privateRoot.startsWith(src)) {
            "The dataset must be separate from app storage"
        }
        require(!Files.isSymbolicLink(source.toPath()) &&
            source.listFiles()?.map { it.name }?.toSet() == bundles &&
            bundles.all { File(source, it).isDirectory }) { "Expected a complete dataset model set" }
        check(!Files.isSymbolicLink(home.toPath()) && !Files.isSymbolicLink(destination.toPath()))
        if (reset && destination.exists()) {
            val paths = safeTree(destination)
            for (path in paths.asReversed()) check(path.delete())
        }
        val files = safeTree(source)
        for (input in files) {
            val output = File(destination, input.relativeTo(source).path)
            check(!Files.isSymbolicLink(output.toPath()))
            if (input.isDirectory) {
                check(output.isDirectory || output.mkdirs())
            } else {
                require(input.isFile)
                if (output.isFile && sameBytes(input, output)) continue
                input.copyTo(output, overwrite = true)
            }
        }
    }

    // Call only after the app has verified the seals, when cleanup was explicitly requested.
    fun removeVerifiedSource() {
        val files = safeTree(source)
        for (input in files) {
            if (input.isFile) {
                val copy = File(destination, input.relativeTo(source).path)
                check(sameBytes(input, copy)) { "Input changed after E2E staging" }
            }
        }
        for (input in files.asReversed()) check(input.delete())
    }

    private fun safeTree(root: File) = root.walkTopDown()
        .onFail { _, cause -> throw cause }
        .onEach { check(!Files.isSymbolicLink(it.toPath())) }
        .toList()

    private fun sameBytes(a: File, b: File) =
        b.isFile && a.length() == b.length() && sha256(a).contentEquals(sha256(b))

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest()
    }
}
