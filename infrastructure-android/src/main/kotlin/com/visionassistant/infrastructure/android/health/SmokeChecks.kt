package com.visionassistant.infrastructure.android.health

import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.infrastructure.android.inference.NativeLibraries
import com.visionassistant.infrastructure.android.inference.StageRecord
import kotlin.math.abs

/** A working output contract, not a benchmark score or a requirement to repeat an exact phrase. */
internal object SmokeChecks {
    fun text(value: String) = value.any { it.isLetterOrDigit() } && '\uFFFD' !in value && '\u0000' !in value

    fun recognition(value: SttResult) = value.status == SttStatus.SUCCESS && text(value.transcriptVi)

    fun speech(pcm: ShortArray): Boolean {
        // Reject silence, DC, a single click, or less than 200 ms of the fixed 22.05 kHz utterance.
        if (pcm.size < 22_050 / 5) return false
        var transitions = 0
        for (i in 1 until pcm.size) {
            if (abs(pcm[i].toInt() - pcm[i - 1].toInt()) >= 4 && ++transitions >= 100) return true
        }
        return false
    }

    fun banknotes(head: BanknoteHead, notes: List<NoteCandidate>): Boolean {
        val labels = head.labels.toSet()
        return notes.isNotEmpty() && notes.all { note ->
            val scores = note.classifierProbsByDenom
            val rejection = note.nonVndProb
            note.detectorDenomVnd in BanknoteHead.detector && scores.keys == labels &&
                (rejection != null) == head.hasRejection && (rejection == null || rejection in 0f..1f) &&
                scores.values.all { it in 0f..1f } && abs(scores.values.sum() + (rejection ?: 0f) - 1f) < .01f
        }
    }

    fun stages(model: ModelRole, revision: String, events: List<StageRecord>): Boolean {
        if (events.isEmpty() || events.any { it.model != model || it.revision != revision }) return false
        val last = events.last()
        val finalAttempt = events.filter { it.call == last.call && it.attempt == last.attempt }
        if (finalAttempt.any { it.status != "ok" || it.route.isBlank() }) return false
        val sequence = finalAttempt.map { it.stage }
        return when (model) {
            ModelRole.VISION_LANGUAGE -> events.size == 2 && events.first().let {
                it.stage == "load" && it.status == "ok" && it.route == last.route && it.call != last.call
            } && sequence == listOf("image+decode")
            ModelRole.OBJECT_DETECTOR, ModelRole.TRAFFIC_SIGN -> sequence == listOf("detector")
            ModelRole.BANKNOTE_FUSION -> sequence == listOf("detector", "classifier") &&
                finalAttempt.first().route == last.route
            ModelRole.SPEECH_TO_TEXT -> sequence in listOf(
                listOf("frontend", "encoder", "decoder"), listOf("frontend", "encoder", "decoder_kv"),
            ) && finalAttempt[1].route == last.route
            ModelRole.TEXT_TO_SPEECH -> sequence == listOf("espeak+piper_mono") && last.route == NativeLibraries.ONNX_RUNTIME
        }
    }
}
