package com.visionassistant.application.workspace.photo

import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FrameBufferVaultTest {
    private fun sample() = FrameBuffer(3, 2, ByteArray(18) { 67 }, 1L, 1L)

    @Test fun aPhotoCannotBeBorrowedAcrossSessionsOrAfterIdenticalSequenceNumbers() = runTest {
        val vault = FrameBufferVault()
        val first = sample()
        val id = vault.replace(first)
        assertSame(id, vault.replace(first))
        val other = FrameBufferVault()
        other.replace(sample())
        assertNull(other.reader.read<Unit>(id) { error("Foreign image was exposed") })
        val second = sample()
        val next = vault.replace(second)
        assertNotSame(id, next)
        assertFalse(id.isValid)
        assertTrue(first.isWiped)
        assertTrue(first.rgbBytes.all { it == 0.toByte() })
        assertNull(vault.reader.read<Unit>(id) { error("Replaced image was exposed") })
        vault.reader.read(next) { assertSame(second, it) }
        vault.wipeAll()
        assertFalse(next.isValid)
        assertNull(vault.reader.read<Unit>(next) { error("Closed image was exposed") })
        assertTrue(second.isWiped)
        other.wipeAll()
    }

    @Test fun revocationDuringABorrowInvalidatesTheReaderWithoutFreezingTheWriter() = runTest {
        val vault = FrameBufferVault()
        val photo = vault.replace(sample())
        val received = vault.reader.read(photo) { frame ->
            assertTrue(frame.isUsable)
            vault.wipeAll()
            assertFalse(photo.isValid)
            assertTrue(frame.isWiped)
            frame.rgbBytes.all { it == 0.toByte() }
        }
        assertEquals(true, received)
    }
}
