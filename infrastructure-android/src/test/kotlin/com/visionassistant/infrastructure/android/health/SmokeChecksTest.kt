package com.visionassistant.infrastructure.android.health

import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.infrastructure.android.inference.StageLedger
import com.visionassistant.infrastructure.android.inference.StageRecord
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SmokeChecksTest {
    private fun stage(model: ModelRole, name: String, call: Long = 1, attempt: Int = 1,
                      route: String = "libonnxruntime.so", status: String = "ok") =
        StageRecord(1, call, attempt, 2, model, name, route, "revision", status, 3)

    @Test fun keepFallbackOnlyWhenTheFinalAttemptActuallyCompleted() {
        val model = ModelRole.SPEECH_TO_TEXT
        fun ok(vararg events: StageRecord) = SmokeChecks.stages(model, "revision", events.toList())
        val bad = stage(model, "encoder", route = "htp", status = "failed")
        val front = stage(model, "frontend", attempt = 2)
        val enc = stage(model, "encoder", attempt = 2, route = "htp")
        val dec = stage(model, "decoder", attempt = 2, route = "htp")
        assertTrue(ok(bad, front, enc, dec))
        assertTrue(ok(front, enc, dec.copy(stage = "decoder_kv")))
        assertFalse(ok(bad, enc, dec))
        assertFalse(ok(front, enc.copy(attempt = 1), dec))
        assertFalse(ok(front, enc, dec.copy(call = 2)))
        assertFalse(ok(front, enc, dec.copy(status = "loaded")))
        assertFalse(ok(front, enc, dec.copy(revision = "stale")))
        assertFalse(ok(front, enc, dec.copy(route = "cpu")))
    }

    @Test fun detectorCannotStandInForTheBanknoteClassifier() {
        val model = ModelRole.BANKNOTE_FUSION
        val detector = stage(model, "detector")
        val classifier = stage(model, "classifier")
        fun ok(vararg events: StageRecord) = SmokeChecks.stages(model, "revision", events.toList())
        assertFalse(ok(detector))
        assertFalse(ok(detector, classifier.copy(route = "gpu")))
        assertFalse(ok(detector, classifier.copy(status = "invalid")))
        assertFalse(ok(detector, classifier.copy(attempt = 2)))
        assertTrue(ok(detector, classifier))
    }

    @Test fun visionNeedsLoadAndNontruncatedImageDecode() {
        val model = ModelRole.VISION_LANGUAGE
        val load = stage(model, "load", route = "llama")
        val decoded = stage(model, "image+decode", call = 2, route = "llama")
        fun ok(vararg events: StageRecord) = SmokeChecks.stages(model, "revision", events.toList())
        assertTrue(ok(load, decoded))
        assertFalse(ok(load))
        assertFalse(ok(decoded))
        assertFalse(ok(load, decoded.copy(status = "truncated")))
        assertFalse(ok(load, decoded.copy(stage = "continuation")))
        assertFalse(ok(load, decoded.copy(route = "genie")))
        assertFalse(ok(load, decoded.copy(model = ModelRole.OBJECT_DETECTOR)))
    }

    @Test fun eachDetectorAndPiperNeedTheirOwnEngineEvidence() {
        for (model in listOf(ModelRole.OBJECT_DETECTOR, ModelRole.TRAFFIC_SIGN, ModelRole.TEXT_TO_SPEECH)) {
            val name = if (model == ModelRole.TEXT_TO_SPEECH) "espeak+piper_mono" else "detector"
            assertTrue(SmokeChecks.stages(model, "revision", listOf(stage(model, name))))
            assertFalse(SmokeChecks.stages(model, "revision", listOf(stage(model, name, status = "failed"))))
            assertFalse(SmokeChecks.stages(model, "revision", emptyList()))
            assertFalse(SmokeChecks.stages(model, "revision", listOf(stage(model, name, route = ""))))
        }
    }

    @Test fun signalChecksRejectSilenceClicksAndUnusableText() {
        assertFalse(SmokeChecks.speech(ShortArray(5600)))
        assertFalse(SmokeChecks.speech(ShortArray(5600) { 200 }))
        assertFalse(SmokeChecks.speech(ShortArray(5600).apply { this[800] = 1024 }))
        assertFalse(SmokeChecks.speech(ShortArray(4000) { (it * 31).toShort() }))
        assertTrue(SmokeChecks.speech(ShortArray(5600) { (it * 31).toShort() }))
        assertTrue(SmokeChecks.text("Có."))
        assertFalse(SmokeChecks.text(" ..."))
        assertFalse(SmokeChecks.text("a\uFFFD"))
        assertFalse(SmokeChecks.recognition(SttResult(SttStatus.EMPTY_SPEECH, "Có")))
        assertFalse(SmokeChecks.recognition(SttResult(SttStatus.SUCCESS, "")))
        assertTrue(SmokeChecks.recognition(SttResult(SttStatus.SUCCESS, "một chiếc cốc")))
    }

    @Test fun productionHistoryCanBeDisabledWithoutChangingAnInference() {
        val disabled = StageLedger(enabled = false)
        val call = disabled.begin(ModelRole.OBJECT_DETECTOR, "revision")
        call.record(call.nextAttempt(), "detector", "device", "ok", 1)
        assertTrue(disabled.snapshot().isEmpty())
    }

    @Test fun multiChunkVlmStreamConcatenationPassesEvenWhenTrailingChunkIsPunctuation() = runBlocking {
        // NativeVlmEngine.generateStream emits incremental UTF-8 token chunks, not cumulative prefixes.
        val trailingDotStream = flowOf("Có", ".")
        val concatenated = buildString { trailingDotStream.collect(::append) }
        assertTrue(SmokeChecks.text(concatenated))
        assertFalse(SmokeChecks.text("."))
    }
}
