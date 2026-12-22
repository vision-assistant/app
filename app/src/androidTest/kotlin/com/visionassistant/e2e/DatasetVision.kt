package com.visionassistant.e2e

import com.visionassistant.application.api.ResultText
import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.sign.TrafficSignMatch
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.infrastructure.android.DataGraph
import com.visionassistant.measurement.VlmProfile
import org.json.JSONArray
import org.json.JSONObject

internal data class Prediction(
    val text: String = "",
    val inferenceMs: Double = 0.0,
    val postMs: Double = 0.0,
    val status: String = "ok",
)

/** Component metrics for injected frames. The UI journey is exercised separately by AppJourneyTest. */
internal class DatasetVision(
    private val data: DataGraph,
    private val descriptors: Map<ModelRole, ModelDescriptor>,
    private val systemPrompt: String,
    private val prompts: PromptCatalog,
) {
    private val classes = descriptors.getValue(ModelRole.OBJECT_DETECTOR).perClassThresholds.size
    private val objects = data.loadObjectLexicon(classes).sortedBy { it.classId }.map { it.enLabel }
    private val signs = data.loadTrafficSigns().sortedBy { it.classId }
    private val signLabels = signs.map { it.enKey }
    private val signById = signs.associateBy { it.classId }

    suspend fun evaluate(task: String, frame: FrameBuffer, row: JSONObject, out: JSONObject): Prediction {
        val role = when (task) {
            "currency" -> ModelRole.BANKNOTE_FUSION
            "traffic_sign" -> ModelRole.TRAFFIC_SIGN
            "object_finder" -> ModelRole.OBJECT_DETECTOR
            "scene" -> return generate(FeatureMode.SCENE, frame, row, out)
            "ocr" -> return generate(FeatureMode.OCR, frame, row, out)
            "vqa" -> return generate(FeatureMode.VQA, frame, row, out)
            else -> return Prediction(status = "unknown_task")
        }
        if (data.vlmEngine.isLoaded) data.vlmEngine.unload()
        val descriptor = descriptors.getValue(role)
        if (!data.specialistEngine.load(descriptor)) return Prediction(status = "ram_budget_rejected")
        return when (role) {
            ModelRole.BANKNOTE_FUSION -> countNotes(frame, descriptor, out)
            ModelRole.TRAFFIC_SIGN -> readSigns(frame, descriptor, out)
            else -> findObjects(frame, descriptor, out)
        }
    }

    private suspend fun countNotes(frame: FrameBuffer, model: ModelDescriptor, out: JSONObject): Prediction {
        val start = System.nanoTime()
        val candidates = data.specialistEngine.detectAndClassifyNotes(frame, model)
        val post = System.nanoTime()
        val result = BanknoteNmsTally.forModel(model).evaluate(candidates)
        val text = ResultText.currency(result)
        val postMs = nanosToMs(System.nanoTime() - post)
        val notes = JSONArray()
        for (note in result.confirmedNotes) {
            notes.put(JSONObject().put("denom_vnd", note.denominationVnd)
                .put("score", note.fusedConfidence.toDouble()).put("box", note.boxNorm.json()))
        }
        out.put("total_confirmed_vnd", result.totalConfirmedVnd)
            .put("ambiguous_count", result.ambiguousNoteCount)
            .put("tally_outcome", result.outcome.name).put("confirmed_notes", notes)
        return Prediction(text, nanosToMs(post - start), postMs)
    }

    private suspend fun readSigns(frame: FrameBuffer, model: ModelDescriptor, out: JSONObject): Prediction {
        val start = System.nanoTime()
        val boxes = data.specialistEngine.detectSigns(frame, model, signLabels)
        val post = System.nanoTime()
        val result = when {
            boxes.any { signById[it.classId]?.blockedSafetyClass == true } -> SignResult.SafetyLightBlocked
            boxes.isEmpty() -> SignResult.NoSignDetected
            else -> SignResult.RoadSignsDetected(boxes.map { TrafficSignMatch(it, signById[it.classId]) })
        }
        val text = ResultText.final(FeatureMode.TRAFFIC_SIGN, TaskOutput(signResult = result, isFinal = true))
        val postMs = nanosToMs(System.nanoTime() - post)
        out.put("detections", detections(boxes))
        return Prediction(text, nanosToMs(post - start), postMs)
    }

    private suspend fun findObjects(frame: FrameBuffer, model: ModelDescriptor, out: JSONObject): Prediction {
        val start = System.nanoTime()
        val boxes = data.specialistEngine.detectObjects(frame, model, objects)
        val inferMs = nanosToMs(System.nanoTime() - start)
        out.put("detections", detections(boxes))
        return Prediction(boxes.firstOrNull()?.let { "${it.label} (${it.score})" }.orEmpty(), inferMs)
    }

    private suspend fun generate(mode: FeatureMode, frame: FrameBuffer, row: JSONObject, out: JSONObject): Prediction {
        data.specialistEngine.unloadAll()
        val request = DatasetVlmRequest(mode, row.optString("question_vi"), row.optString("prompt_vi"),
            row.optInt("max_tokens", 0))
        val previous = data.recentStages().lastOrNull()?.sequence ?: 0L
        val profile = VlmProfile()
        val result = try {
            request.execute(data.vlmEngine, descriptors.getValue(ModelRole.VISION_LANGUAGE),
                frame, prompts, systemPrompt) ?: return Prediction(status = "vlm_not_ready")
        } finally {
            profile.finish(data.recentStages().filter { it.sequence > previous }, out)
        }
        out.put("chunks_emitted", result.chunks).put("was_truncated", result.truncated)
        return Prediction(result.text, result.ms)
    }

    private fun RectNorm.json() = JSONArray(listOf(left.toDouble(), top.toDouble(), right.toDouble(), bottom.toDouble()))

    private fun detections(boxes: List<DetectionBox>) = JSONArray().apply {
        boxes.forEach { box ->
            put(JSONObject().put("class_id", box.classId).put("label", box.label)
                .put("score", box.score.toDouble()).put("box", box.boxNorm.json()))
        }
    }
}
