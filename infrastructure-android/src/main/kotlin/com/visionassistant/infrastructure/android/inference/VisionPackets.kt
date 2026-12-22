package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm
import kotlin.math.abs

/** Validate the JNI wire format before a partial result can reach a person. */
internal object VisionPackets {
    val moneyDetectorOrder = BanknoteHead.detector
    private const val BOX_STRIDE = 6
    private const val SIGN_HEADER_FLOATS = 7
    private const val SOFTMAX_EPSILON = 0.001f

    private fun ensure(ok: Boolean) {
        if (!ok) throw InferenceFailure(TaskFailureReason.INCOMPATIBLE_OUTPUT)
    }

    private fun FloatArray.rect(start: Int): RectNorm {
        val box = RectNorm(this[start], this[start+1], this[start+2], this[start+3])
        ensure(box.left >= 0f && box.top >= 0f && box.right <= 1f && box.bottom <= 1f &&
            box.left < box.right && box.top < box.bottom)
        return box
    }

    private fun Float.index(size: Int): Int {
        ensure(toInt().toFloat() == this && toInt() in 0 until size)
        return toInt()
    }

    fun boxes(data: FloatArray, labels: List<String>, flags: Boolean = false): List<DetectionBox> {
        val offset = if (flags) 2 else 0
        ensure(data.size >= offset && (data.size - offset) % BOX_STRIDE == 0 && data.all(Float::isFinite))
        if (flags) ensure((data[0] == 0f || data[0] == 1f) && (data[1] == 0f || data[1] == 1f))
        return List((data.size - offset) / BOX_STRIDE) { n ->
            val i = offset + BOX_STRIDE * n
            val id = data[i].index(labels.size)
            ensure(data[i+1] in 0f..1f)
            DetectionBox(id, labels[id], data[i+1], data.rect(i+2))
        }
    }

    fun signGatePacket(data: FloatArray, labels: List<String>): SignDetectionResult {
        ensure(data.all(Float::isFinite))
        if (data.size >= SIGN_HEADER_FLOATS && (data.size - SIGN_HEADER_FLOATS) % BOX_STRIDE == 0) {
            ensure((data[0] == 0f || data[0] == 1f) && (data[1] == 0f || data[1] == 1f) &&
                (data[2] == 0f || data[2] == 1f || data[2] == 2f))
            val candidateRoi = if (data[2] != 0f) data.rect(3) else null
            val candidateIsUnion = data[2] == 2f
            val boxes = List((data.size - SIGN_HEADER_FLOATS) / BOX_STRIDE) { n ->
                val i = SIGN_HEADER_FLOATS + BOX_STRIDE * n
                val id = data[i].index(labels.size)
                ensure(data[i + 1] in 0f..1f)
                DetectionBox(id, labels[id], data[i + 1], data.rect(i + 2))
            }
            return SignDetectionResult(
                boxes = boxes,
                placardEdgePassed = data[0] == 1f,
                hadAmbiguousMargin = data[1] == 1f,
                candidateRoiBox = candidateRoi,
                candidateIsUnion = candidateIsUnion,
            )
        }
        val legacyBoxes = boxes(data, labels, flags = true)
        return SignDetectionResult(
            boxes = legacyBoxes,
            placardEdgePassed = data[0] == 1f,
            hadAmbiguousMargin = data[1] == 1f,
        )
    }

    fun notes(head: BanknoteHead, data: FloatArray): List<NoteCandidate> {
        val stride = BOX_STRIDE + head.outputs + 1
        ensure(data.size % stride == 0 && data.all(Float::isFinite))
        return List(data.size / stride) { n ->
            val i = n * stride
            val id = data[i+4].index(moneyDetectorOrder.size)
            val score = data[i+5]
            ensure(score in 0f..1f)
            val labels = head.labels
            val probs = labels.indices.associate { j -> labels[j] to data[i + BOX_STRIDE + j] }
            val rejection = if (head.hasRejection) data[i + BOX_STRIDE + labels.size] else null
            ensure(probs.values.all { it in 0f..1f } && (rejection == null || rejection in 0f..1f) &&
                abs(probs.values.sum() + (rejection ?: 0f) - 1f) < SOFTMAX_EPSILON)
            NoteCandidate(data.rect(i), moneyDetectorOrder[id], score, probs, rejection, data[i + stride - 1])
        }
    }
}
