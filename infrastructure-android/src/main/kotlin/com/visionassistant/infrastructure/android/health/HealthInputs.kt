package com.visionassistant.infrastructure.android.health

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.visionassistant.domain.vision.FrameBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Fixed app resources. No camera, microphone, media permissions or network. */
internal class HealthInputs(private val assets: AssetManager) {
    private enum class Input(val file: String, val size: Int, val sha: String) {
        DESK("desk.webp", 75126, "0e47962e155e23ead3798cfc92d8ddc9f1fa7ffc8a9978624478a62028eb81f0"),
        NOTES("notes.webp", 8202, "fa69f46ea900b169fa51ed6f2b3978f15a538e507b4206e8aad20456f43513b6"),
        VOICE("utterance.pcm16", 66240, "4a30feb1bd95f9575f7c22d7b71acffe3828bbb22a070031a7a68ad6e2908dab"),
    }

    val revision get() = Input.entries.joinToString("/") { it.sha }

    private fun <T> read(input: Input, use: (ByteArray) -> T): T {
        val bytes = assets.open("smoke/" + input.file).use { it.readBytes() }
        try {
            check(bytes.size == input.size)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            check(digest.joinToString("") { "%02x".format(it.toInt() and 255) } == input.sha)
            return use(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun audio() = read(Input.VOICE) { bytes ->
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        FloatArray(pcm.remaining()) { pcm.get() / 32768f }
    }

    fun photo(notes: Boolean = false) = read(if (notes) Input.NOTES else Input.DESK) { bytes ->
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }))
        try {
            val w = bitmap.width
            val h = bitmap.height
            val rgb = ByteArray(w * h * 3)
            val row = IntArray(w)
            var offset = 0
            for (y in 0 until h) {
                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                for (argb in row) {
                    rgb[offset++] = (argb ushr 16).toByte()
                    rgb[offset++] = (argb ushr 8).toByte()
                    rgb[offset++] = argb.toByte()
                }
            }
            row.fill(0)
            FrameBuffer(w, h, rgb, SystemClock.elapsedRealtime(), 1L)
        } finally {
            bitmap.recycle()
        }
    }
}
