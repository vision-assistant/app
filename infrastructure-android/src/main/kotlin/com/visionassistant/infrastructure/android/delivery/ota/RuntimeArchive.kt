package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.infrastructure.android.delivery.ota.InstallationSpace.MIB
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

/** Only staging files are writable. Even a previous, interrupted install may contain a hard link. */
internal object RuntimeArchive {
    private const val TRANSFER_IO_BUFFER_BYTES = 64 * 1024
    private const val MAX_RUNTIME_ENTRIES = 4096
    private const val MAX_RUNTIME_BYTES = 256L * MIB

    fun extract(
        rawInput: InputStream,
        sourceName: String,
        destDir: File,
        entryFilter: (String) -> Boolean = { true },
    ) {
        val canonicalDest = destDir.canonicalPath + File.separator
        val pushback = PushbackInputStream(BufferedInputStream(rawInput, TRANSFER_IO_BUFFER_BYTES), 4)
        val magic = ByteArray(4)
        val readLen = pushback.read(magic, 0, 4)
        if (readLen > 0) {
            pushback.unread(magic, 0, readLen)
        }
        val isGzipMagic = readLen >= 2 &&
            magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()

        val decompressed: InputStream = when {
            isGzipMagic ||
                sourceName.endsWith(".gz", ignoreCase = true) ||
                sourceName.endsWith(".tgz", ignoreCase = true) -> GZIPInputStream(pushback)
            else -> pushback
        }

        TarArchiveInputStream(decompressed).use { tarIn ->
            var count = 0
            var remaining = MAX_RUNTIME_BYTES
            val contents = mutableSetOf<String>()
            while (true) {
                val entry = tarIn.nextEntry ?: break
                val cleanName = entry.name.removePrefix("./")
                if (++count > MAX_RUNTIME_ENTRIES || entry.size !in 0L..remaining || entry.isSymbolicLink ||
                    entry.isLink || entry.isSparse || !(entry.isDirectory || entry.isFile)
                ) throw SecurityException("Invalid runtime archive")
                remaining -= entry.size
                if (entry.isDirectory && cleanName in setOf("", ".")) continue
                if (cleanName.startsWith('/') || '\\' in cleanName || ".." in cleanName.split('/')) {
                    throw SecurityException("Invalid runtime path")
                }
                val outFile = File(destDir, cleanName)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalDest)) {
                    throw SecurityException("Blocked Zip-Slip tar entry: ${entry.name}")
                }
                if (!entryFilter(cleanName)) {
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    if (!contents.add(canonicalOut)) throw SecurityException("Duplicate runtime member")
                    outFile.parentFile?.mkdirs()
                    val path = outFile.toPath()
                    if (Files.isSymbolicLink(path) || Files.isDirectory(path)) {
                        throw SecurityException("Invalid runtime destination")
                    }
                    // Truncating an existing link would write through to the live generation.
                    Files.deleteIfExists(path)
                    Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                        .buffered(TRANSFER_IO_BUFFER_BYTES).use { out ->
                            if (tarIn.copyTo(out, TRANSFER_IO_BUFFER_BYTES) != entry.size) throw IOException("Truncated member")
                        }
                }
            }
        }
    }
}
