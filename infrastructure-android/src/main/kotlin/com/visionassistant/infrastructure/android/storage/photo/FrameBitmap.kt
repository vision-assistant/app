package com.visionassistant.infrastructure.android.storage.photo

import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.createBitmap
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.application.workspace.photo.PhotoReader
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// One stripe of at most 128 KiB (or one scanline if wider) beside the single output bitmap.
private const val SCRATCH_BYTES = 128 * 1024

/**
 * Use only from a worker dispatcher. FrameBuffer already contains the upright, cropped RGB pixels.
 * This does not read the preview surface or include its overlays, prompt, metadata or chat.
 * The caller owns the returned pixels and must wipe them when done.
 */
internal suspend fun FrameBuffer.makePhotoBitmap(): Bitmap? {
    if (!isUsable) return null
    val rows = (SCRATCH_BYTES / Int.SIZE_BYTES / widthPx).coerceIn(1, heightPx)
    val strip = IntArray(widthPx * rows)
    val result = createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    var handedOff = false
    try {
        for (top in 0 until heightPx step rows) {
            currentCoroutineContext().ensureActive()
            if (!isUsable) return null
            val count = minOf(rows, heightPx - top)
            var pos = top * widthPx * 3
            for (i in 0 until widthPx * count) {
                strip[i] = Color.rgb(rgbBytes[pos].toInt() and 255, rgbBytes[pos + 1].toInt() and 255,
                    rgbBytes[pos + 2].toInt() and 255)
                pos += 3
            }
            result.setPixels(strip, 0, widthPx, 0, top, widthPx, count)
        }
        if (!isUsable) return null
        handedOff = true
        return result
    } finally {
        strip.fill(0)
        if (!handedOff) {
            result.eraseColor(Color.TRANSPARENT)
            result.recycle()
        }
    }
}

suspend fun PhotoReader.decodePhoto(photoId: PhotoId): Bitmap? =
    read(photoId) { frame -> frame.makePhotoBitmap() }
