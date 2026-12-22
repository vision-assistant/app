package com.visionassistant.e2e

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.SystemClock
import com.visionassistant.domain.vision.FrameBuffer
import java.io.File

internal data class DecodedFrame(
    val frame: FrameBuffer,
    val exifRotationDeg: Int,
)

internal fun decodeUprightFrame(imageFile: File, seq: Long): DecodedFrame? {
    val decoded = BitmapFactory.decodeFile(imageFile.absolutePath) ?: return null
    val exif = runCatching { ExifInterface(imageFile.absolutePath) }.getOrNull()
    val orientation = exif?.getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL,
    ) ?: ExifInterface.ORIENTATION_NORMAL

    val matrix = Matrix()
    val rotDeg = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> {
            matrix.postRotate(90f)
            90
        }
        ExifInterface.ORIENTATION_ROTATE_180 -> {
            matrix.postRotate(180f)
            180
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> {
            matrix.postRotate(270f)
            270
        }
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
            matrix.postScale(-1f, 1f)
            0
        }
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
            matrix.postScale(1f, -1f)
            0
        }
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
            90
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
            270
        }
        else -> 0
    }

    val upright = if (matrix.isIdentity) {
        decoded
    } else {
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
            if (it !== decoded) decoded.recycle()
        }
    }

    val w = upright.width
    val h = upright.height
    val pixels = IntArray(w * h)
    upright.getPixels(pixels, 0, w, 0, 0, w, h)
    upright.recycle()

    val rgb = ByteArray(w * h * 3)
    for (i in pixels.indices) {
        val p = pixels[i]
        val base = i * 3
        rgb[base] = ((p ushr 16) and 0xFF).toByte()
        rgb[base + 1] = ((p ushr 8) and 0xFF).toByte()
        rgb[base + 2] = (p and 0xFF).toByte()
    }

    pixels.fill(0)
    val frame = FrameBuffer(
        widthPx = w,
        heightPx = h,
        rgbBytes = rgb,
        captureMonotonicMs = SystemClock.elapsedRealtime(),
        frameSeq = seq,
        rotationAppliedDeg = rotDeg,
    )
    return DecodedFrame(frame = frame, exifRotationDeg = rotDeg)
}
