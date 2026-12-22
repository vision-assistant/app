package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.DownloadTransferPolicy
import com.visionassistant.infrastructure.android.delivery.transport.Sha256StreamVerifier
import com.visionassistant.infrastructure.android.storage.disk.DiskSpace
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reuse finished, immutable payloads across model revisions. The old receipt is only a hint.
 * The new APK decides the digest. The downloader and the final seal still verify the staged bytes.
 * The caller owns the installation lock. No active file is ever opened for writing.
 */
internal class ReuseModels(
    private val availableBytes: (File) -> Long = DiskSpace::availableAt,
    private val bufferBytes: Int = DownloadTransferPolicy.DEFAULT_BUFFER_BYTES,
    private val link: (File, File) -> Unit = { target, source -> Files.createLink(target.toPath(), source.toPath()) },
) {
    suspend fun stage(
        installed: Map<String, File>,
        prior: Map<String, InstalledFile>,
        staging: File,
        required: Map<String, InstalledFile>,
        verifiedOut: MutableMap<String, InstalledFile>? = null,
    ): Long {
        if (installed.isEmpty() || required.isEmpty()) return 0L
        val lookup = prior.entries.filter { it.key in installed }.associate { it.value to installed.getValue(it.key) }
        if (lookup.isEmpty()) return 0L
        val root = staging.canonicalFile
        if (Files.isSymbolicLink(staging.toPath()) || (!root.isDirectory && !root.mkdirs())) return 0L
        var bytes = 0L
        for ((name, entry) in required) {
            currentCoroutineContext().ensureActive()
            val source = lookup[entry] ?: continue
            if (entry.bytes <= 0 || !source.isFile || Files.isSymbolicLink(source.toPath()) ||
                source.length() != entry.bytes) continue
            val target = File(root, name)
            val part = File(root, "$name.part")
            require(target.canonicalPath.startsWith(root.path + File.separator) &&
                target.canonicalFile == target.absoluteFile && part.canonicalFile == part.absoluteFile)
            if (target.exists() || part.exists() || Files.isSymbolicLink(target.toPath()) ||
                Files.isSymbolicLink(part.toPath())) continue
            val parent = requireNotNull(target.parentFile)
            if (!parent.isDirectory && !parent.mkdirs()) continue
            if (!Sha256StreamVerifier.verifyFileDigestConstantTime(source, entry.sha256, bufferBytes)) continue
            val linked = try {
                link(target, source)
                true
            } catch (_: IOException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (!linked) {
                // Copy happens before the main download preflight. Keep its reserve intact too.
                if (target.exists() || !InstallationSpace.canCopy(availableBytes(parent), entry.bytes)) continue
                copyPart(source, part, target)
            }
            verifiedOut?.put(name, InstalledFile(entry.bytes, entry.sha256.lowercase()))
            bytes += entry.bytes
        }
        return bytes
    }

    private suspend fun copyPart(source: File, part: File, target: File) {
        val owner = currentCoroutineContext()
        val buffer = ByteArray(bufferBytes)
        Files.newOutputStream(part.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE).use { out ->
            source.inputStream().use { input ->
                while (true) {
                    owner.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }
}
