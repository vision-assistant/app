package com.visionassistant.application.mode.currency

import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.FrameBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

class CurrencyTallyTask(
    private val specialistEngine: SpecialistVisionEngine,
    private val modelStore: ModelStore,
) : VisionTask(FeatureMode.CURRENCY, usesVlmPrimary = false, strictGlareCheck = true) {

    override fun executeSingleShot(frame: FrameBuffer): Flow<TaskOutput> = flow {
        val desc = modelStore.getDescriptor(ModelRole.BANKNOTE_FUSION)
        if (!specialistEngine.load(desc)) throw InferenceFailure(TaskFailureReason.ENGINE_UNAVAILABLE)
        val rawNotes = specialistEngine.detectAndClassifyNotes(frame, desc)

        val nms = BanknoteNmsTally.forModel(desc)
        val evaluated = nms.evaluate(rawNotes, hasExcludedInput = false)
        val missingModel = desc.artifactRootPath.isEmpty() && rawNotes.isEmpty()
        emit(
            TaskOutput(
                isFinal = true,
                isOfflineModelMissing = missingModel,
                currencyResult = evaluated.copy(isOfflineModelMissing = missingModel),
            )
        )
    }
}
