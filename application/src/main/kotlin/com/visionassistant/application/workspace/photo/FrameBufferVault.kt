package com.visionassistant.application.workspace.photo

import com.visionassistant.domain.vision.FrameBuffer
import java.util.concurrent.atomic.AtomicReference

/** An opaque identity. It has no reference to the vault, a filename or any pixel data. */
class PhotoId internal constructor() {
    @Volatile
    var isValid: Boolean = true
        private set

    internal fun revoke() {
        isValid = false
    }
}

/** Only a live request from this workspace may borrow pixels. Do not retain them after the block. */
class PhotoReader internal constructor(private val vault: FrameBufferVault) {
    internal fun resolve(id: PhotoId): FrameBuffer? = vault.find(id)

    suspend fun <T> read(id: PhotoId, consume: suspend (FrameBuffer) -> T): T? {
        val frame = resolve(id) ?: return null
        // Long-running consumers must also check isUsable before publishing their result.
        return consume(frame)
    }
}

/** Single owner for both captured results and the VQA anchor. Only the session can replace it. */
class FrameBufferVault {
    private class Slot(val frame: FrameBuffer) {
        val id = PhotoId()

        fun clear() {
            id.revoke()
            frame.closeZeroFill()
        }
    }

    private val anchor = AtomicReference<Slot?>(null)
    val reader = PhotoReader(this)
    val currentAnchorFrame: FrameBuffer?
        get() = anchor.get()?.frame?.takeIf { it.isUsable }

    internal fun find(id: PhotoId): FrameBuffer? =
        anchor.get()?.takeIf { it.id === id && id.isValid && it.frame.isUsable }?.frame

    @Synchronized
    fun replace(frame: FrameBuffer): PhotoId {
        require(frame.isUsable)
        anchor.get()?.takeIf { it.frame === frame }?.let { return it.id }
        val next = Slot(frame)
        anchor.getAndSet(next)?.clear()
        return next.id
    }

    @Synchronized
    fun wipeAll() {
        anchor.getAndSet(null)?.clear()
    }
}
