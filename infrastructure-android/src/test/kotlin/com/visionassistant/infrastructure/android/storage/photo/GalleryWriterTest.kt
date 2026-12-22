package com.visionassistant.infrastructure.android.storage.photo

import android.graphics.BitmapFactory
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.vision.FrameBuffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GalleryWriterTest {
    private fun frame() = FrameBuffer(32, 16, ByteArray(32 * 16 * 3) { if (it % 3 == 0) (-1).toByte() else 0 }, 1, 1)
    private class Target(private val failAt: String? = null, private val onClose: () -> Unit = {}) : PhotoDestination {
        val events = mutableListOf<String>()
        val stream = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                events += "close"
                onClose()
                if (failAt == "close") throw IOException("no more room")
            }
        }
        override fun open(): OutputStream {
            events += "open"
            if (failAt == "open") throw SecurityException("denied")
            return stream
        }
        override fun commit() {
            events += "commit"
            if (failAt == "commit") throw IOException("cannot publish")
        }
        override fun rollback() { events += "rollback" }
    }

    @Test fun jpegContainsOnlyAcceptedPixelsAndGetsPublishedOnceAfterClose() = runBlocking {
        val source = frame()
        val photo = Target()
        assertEquals(Saving.SAVED, exportPhoto(source, photo))
        assertEquals(listOf("open", "close", "commit"), photo.events)
        val bytes = photo.stream.toByteArray()
        assertTrue(bytes[0].toInt() and 255 == 255 && bytes[1].toInt() and 255 == 216)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(32, decoded.width)
        assertEquals(16, decoded.height)
        assertTrue(android.graphics.Color.red(decoded.getPixel(7, 5)) > 240)
        assertTrue(source.isUsable)
        decoded.recycle()
    }

    @Test fun openCloseOrPublishFailureRollsBackWithoutReportingSuccess() = runBlocking {
        for (failure in listOf("open", "close", "commit")) {
            val photo = Target(failure)
            assertEquals(Saving.FAILED, exportPhoto(frame(), photo))
            assertEquals("rollback", photo.events.last())
            assertEquals(1, photo.events.count { it == "rollback" })
        }
    }

    @Test fun expiredImageCannotBePublished() = runBlocking {
        val frame = frame()
        val photo = Target { frame.closeZeroFill() }
        assertEquals(Saving.CANCELLED, exportPhoto(frame, photo))
        assertFalse("commit" in photo.events)
        assertEquals("rollback", photo.events.last())
        val another = Target()
        assertEquals(Saving.FAILED, exportPhoto(frame, another))
        assertFalse("open" in another.events)
    }
}
