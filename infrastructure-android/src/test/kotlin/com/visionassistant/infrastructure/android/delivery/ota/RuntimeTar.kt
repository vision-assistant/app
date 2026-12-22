package com.visionassistant.infrastructure.android.delivery.ota

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream

internal fun createTarGz(entryName: String, content: ByteArray): ByteArray =
    createMultiEntryTarGz(mapOf(entryName to content))

internal fun createMultiEntryTarGz(entries: Map<String, ByteArray>): ByteArray {
    val baos = ByteArrayOutputStream()
    GZIPOutputStream(baos).use { gz ->
        TarArchiveOutputStream(gz).use { tar ->
            for ((name, content) in entries) {
                val entry = TarArchiveEntry(name)
                entry.size = content.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(content)
                tar.closeArchiveEntry()
            }
        }
    }
    return baos.toByteArray()
}
