package com.visionassistant.application.mode.sign

import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.application.workspace.capture.VisionTask
import com.visionassistant.application.workspace.generation.collectClauseStreamedVlm
import com.visionassistant.domain.sign.SignDetectionResult
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.sign.TrafficSignMatch
import com.visionassistant.domain.speech.VietnameseClauseSplitter
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

class SignInterpretTask(
    private val specialistEngine: SpecialistVisionEngine,
    private val vlmEngine: VlmEngine,
    private val modelStore: ModelStore,
    private val signEntries: List<SignEntry>,
    private val promptCatalog: PromptCatalog,
) : VisionTask(FeatureMode.TRAFFIC_SIGN, usesVlmPrimary = false, strictGlareCheck = true) {

    private data class SignPartition(
        val validRoadSigns: List<DetectionBox>,
        val blockedLights: List<DetectionBox>,
        val lightBoxes: List<RectNorm>,
        val unknownRoi: RectNorm?,
        val padFraction: Float,
    )

    companion object {
        const val SIGN_VLM_HANDOFF_PROMPT_VI = "Đang đọc biển báo, vui lòng chờ."
        const val SIGN_MIXED_SECOND_PASS_CUE_VI = "Còn biển khác trong ảnh, vui lòng chờ..."
        const val SIGN_MIXED_VLM_PROMPT_VI =
            "Chỉ đọc ngắn gọn biển báo hoặc ký hiệu trong ảnh này tối đa 1 câu bằng tiếng Việt (không bao giờ đọc màu sắc hay trạng thái đèn giao thông), không lặp lại biển khác và không suy diễn."
        const val DEFAULT_ROI_PAD_FRACTION = 0.20f
        const val UNION_ROI_PAD_FRACTION = 0.15f
        const val MIXED_ROI_PAD_FRACTION = 0.10f
        const val DEFAULT_MIN_CROP_DIM_PX = 160
        private val BLOCKED_TRAFFIC_LIGHT_CLASS_IDS = setOf(54, 55)

        fun buildMixedSignVlmPrompt(matches: List<TrafficSignMatch>): String {
            val knownTitles = matches.mapNotNull {
                it.signInfo?.titleVi?.trim()?.trimEnd('.')?.takeIf(String::isNotBlank)
            }.distinct()
            return if (knownTitles.isNotEmpty()) {
                "Đã nhận diện biển ${knownTitles.joinToString(", ")}; chỉ đọc ngắn gọn biển báo còn lại trong ảnh này, không lặp lại và không suy diễn."
            } else {
                SIGN_MIXED_VLM_PROMPT_VI
            }
        }

        /**
         * Natural Vietnamese reading order for road signs (`FR-SIGN-06`):
         * groups signs stacked on the same vertical pole top-to-bottom, and orders
         * separate poles top-to-bottom when vertically disjoint or left-to-right when aligned.
         */
        fun sortSignsNaturalReadingOrder(boxes: List<DetectionBox>): List<DetectionBox> =
            SignReadingOrder.sort(boxes)

        /**
         * Creates an RGB copy of [frame] with [boxes] painted solid black (`0x00`) so VLM
         * physically cannot observe traffic light colors (`NFR-SAF-07`, zero regex),
         * while strictly protecting any pixels intersecting [protectBoxes] (`K` / `U`).
         */
        fun maskBoxesBlackCopy(
            frame: FrameBuffer,
            boxes: List<RectNorm>,
            protectBoxes: List<RectNorm> = emptyList(),
        ): FrameBuffer? = SignRoiOps.maskBoxesBlackCopy(frame, boxes, protectBoxes)

        /**
         * Crops [frame] around [roiNorm] with proportional context padding on all sides,
         * clamping to `[0, 1]`, keeping added margins clear of [excludeBoxes], and expanding
         * small regions up to [minCropDimPx] to avoid noisy upscaling.
         */
        fun cropRgbWithContextPadding(
            frame: FrameBuffer,
            roiNorm: RectNorm,
            padFraction: Float = DEFAULT_ROI_PAD_FRACTION,
            minCropDimPx: Int = DEFAULT_MIN_CROP_DIM_PX,
            excludeBoxes: List<RectNorm> = emptyList(),
        ): FrameBuffer? = SignRoiOps.cropRgbWithContextPadding(frame, roiNorm, padFraction, minCropDimPx, excludeBoxes)
    }

    override fun executeSingleShot(frame: FrameBuffer): Flow<TaskOutput> = flow {
        val signDesc = modelStore.getDescriptor(ModelRole.TRAFFIC_SIGN)
        if (!specialistEngine.load(signDesc)) throw InferenceFailure(TaskFailureReason.ENGINE_UNAVAILABLE)
        val byId = signEntries.associateBy { it.classId }
        val rawLabels = signEntries.sortedBy { it.classId }.map { it.enKey }
        val signGate = specialistEngine.detectSignsWithGate(frame, signDesc, rawLabels)
        val partitioned = partitionDetections(signGate, byId)
        val hasEdgeClippedSigns = partitioned.validRoadSigns.any { it.boxNorm.touchesBorder() } ||
            partitioned.unknownRoi?.touchesBorder() == true

        if (partitioned.validRoadSigns.isNotEmpty() && partitioned.unknownRoi == null) {
            val matches = partitioned.validRoadSigns.map { TrafficSignMatch(it, byId[it.classId]) }
            emit(
                TaskOutput(
                    isFinal = true,
                    detections = partitioned.validRoadSigns,
                    signResult = SignResult.RoadSignsDetected(
                        signs = matches,
                        hasEdgeClippedSigns = hasEdgeClippedSigns,
                    ),
                )
            )
            return@flow
        }
        if (partitioned.validRoadSigns.isEmpty() && partitioned.blockedLights.isNotEmpty() && partitioned.unknownRoi == null) {
            emit(TaskOutput(isFinal = true, signResult = SignResult.SafetyLightBlocked))
            return@flow
        }
        if (partitioned.validRoadSigns.isEmpty()) {
            streamFallbackDescription(frame, signDesc, signGate, partitioned)
        } else {
            streamMixedSecondarySign(frame, partitioned, byId)
        }
    }

    private fun partitionDetections(
        signGate: SignDetectionResult,
        byId: Map<Int, SignEntry>,
    ): SignPartition {
        val (blockedLights, unsortedValidSigns) = signGate.boxes.partition { det ->
            det.classId in BLOCKED_TRAFFIC_LIGHT_CLASS_IDS || byId[det.classId]?.blockedSafetyClass == true
        }
        val padFrac = if (signGate.candidateIsUnion) UNION_ROI_PAD_FRACTION else DEFAULT_ROI_PAD_FRACTION
        return SignPartition(
            validRoadSigns = sortSignsNaturalReadingOrder(unsortedValidSigns),
            blockedLights = blockedLights,
            lightBoxes = blockedLights.map { it.boxNorm },
            unknownRoi = signGate.candidateRoiBox,
            padFraction = padFrac,
        )
    }

    /** Only the source belongs to the session. Release a full mask as soon as the crop owns its bytes. */
    private inline fun withFallbackFrame(
        frame: FrameBuffer,
        unknownRoi: RectNorm?,
        padFraction: Float,
        lightBoxes: List<RectNorm>,
        excludeCropBoxes: List<RectNorm>,
        protectLightBoxes: List<RectNorm>,
        useFrame: (FrameBuffer) -> Unit,
    ) {
        var owned = maskBoxesBlackCopy(frame, lightBoxes, protectBoxes = protectLightBoxes)
        try {
            val crop = unknownRoi?.let {
                cropRgbWithContextPadding(owned ?: frame, it, padFraction, excludeBoxes = excludeCropBoxes)
            }
            if (crop != null) {
                owned?.closeZeroFill()
                owned = crop
            }
            useFrame(owned ?: frame)
        } finally {
            owned?.closeZeroFill()
        }
    }

    private suspend fun FlowCollector<TaskOutput>.streamFallbackDescription(
        frame: FrameBuffer,
        signDesc: ModelDescriptor,
        signGate: SignDetectionResult,
        partitioned: SignPartition,
    ) {
        if (!signGate.placardEdgePassed && !signGate.hadAmbiguousMargin && partitioned.unknownRoi == null) {
            val outcome = if (signDesc.artifactRootPath.isEmpty()) SignResult.ModelMissing else SignResult.NoSignDetected
            emit(TaskOutput(isFinal = true, signResult = outcome))
            return
        }
        val vlmDesc = modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
        if (vlmDesc.artifactRootPath.isNotEmpty()) {
            emit(TaskOutput(latestClauseForTts = SIGN_VLM_HANDOFF_PROMPT_VI, isFinal = false))
            specialistEngine.unload(ModelRole.TRAFFIC_SIGN)
            val signVlmConfig = VlmGenerationConfig.forMode(FeatureMode.TRAFFIC_SIGN)
            withFallbackFrame(
                frame = frame,
                unknownRoi = partitioned.unknownRoi,
                padFraction = partitioned.padFraction,
                lightBoxes = partitioned.lightBoxes,
                excludeCropBoxes = partitioned.lightBoxes,
                protectLightBoxes = listOfNotNull(partitioned.unknownRoi),
            ) { vlmFrame ->
                if (vlmEngine.load(vlmDesc, signVlmConfig)) {
                    val catalog = modelStore.loadCatalog()
                    val rawStream = vlmEngine.generateStream(
                        frame = vlmFrame,
                        systemPromptVi = catalog.systemSafetyPromptVi,
                        userPromptVi = promptCatalog.publicSignPrompt,
                        resetKvCache = true,
                        maxTokensOverride = signVlmConfig.maxPredictTokens,
                    )
                    val clean = collectClauseStreamedVlm(rawStream).text
                    if (clean.isBlank()) throw InferenceFailure(TaskFailureReason.NO_OUTPUT)
                    val truncated = vlmEngine.lastGenerationTruncated
                    emit(
                        TaskOutput(
                            streamText = clean,
                            isFinal = true,
                            isPartialTruncated = truncated,
                            signResult = SignResult.PublicSignDescription(clean, isPartialTruncated = truncated),
                        )
                    )
                    return
                }
            }
        }
        emit(
            TaskOutput(
                isFinal = true,
                signResult = SignResult.ModelMissing,
                isOfflineModelMissing = vlmDesc.artifactRootPath.isBlank(),
                failureReason = TaskFailureReason.VLM_UNAVAILABLE,
            )
        )
    }

    private suspend fun FlowCollector<TaskOutput>.streamMixedSecondarySign(
        frame: FrameBuffer,
        partitioned: SignPartition,
        byId: Map<Int, SignEntry>,
    ) {
        val validRoadSigns = partitioned.validRoadSigns
        val matches = validRoadSigns.map { TrafficSignMatch(it, byId[it.classId]) }
        val hasEdgeClippedSigns = validRoadSigns.any { it.boxNorm.touchesBorder() } ||
            partitioned.unknownRoi?.touchesBorder() == true
        val knownTextVi = matches.joinToString("\n") { it.formatVi() }
        emit(
            TaskOutput(
                streamText = knownTextVi,
                latestClauseForTts = knownTextVi,
                isFinal = false,
                detections = validRoadSigns,
                signResult = SignResult.RoadSignsDetected(matches, hasEdgeClippedSigns = hasEdgeClippedSigns),
            )
        )
        val vlmDesc = modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
        val unknownRoi = partitioned.unknownRoi
        if (vlmDesc.artifactRootPath.isEmpty() || unknownRoi == null) {
            emit(
                TaskOutput(
                    streamText = knownTextVi,
                    isFinal = true,
                    detections = validRoadSigns,
                    signResult = SignResult.RoadSignsDetected(matches, hasEdgeClippedSigns = hasEdgeClippedSigns),
                )
            )
            return
        }
        emit(
            TaskOutput(
                streamText = knownTextVi,
                latestClauseForTts = SIGN_MIXED_SECOND_PASS_CUE_VI,
                isFinal = false,
                isWaitingForSecondaryVlm = true,
                detections = validRoadSigns,
            )
        )
        specialistEngine.unload(ModelRole.TRAFFIC_SIGN)
        val kBoxes = validRoadSigns.map { it.boxNorm }
        withFallbackFrame(
            frame = frame,
            unknownRoi = unknownRoi,
            padFraction = MIXED_ROI_PAD_FRACTION,
            lightBoxes = partitioned.lightBoxes,
            excludeCropBoxes = partitioned.lightBoxes + kBoxes,
            protectLightBoxes = kBoxes + unknownRoi,
        ) { vlmFrame ->
            val cleanExtra = collectMixedVlmSupplement(vlmFrame, vlmDesc, knownTextVi, validRoadSigns, matches)
            if (!cleanExtra.isNullOrEmpty()) {
                val truncated = vlmEngine.lastGenerationTruncated
                emit(
                    TaskOutput(
                        streamText = "$knownTextVi\n$cleanExtra",
                        isFinal = true,
                        isPartialTruncated = truncated,
                        detections = validRoadSigns,
                        signResult = SignResult.RoadSignsDetected(
                            signs = matches,
                            extraSignDescription = cleanExtra,
                            isPartialTruncated = truncated,
                            hasEdgeClippedSigns = hasEdgeClippedSigns,
                        ),
                    )
                )
                return
            }
        }
        emit(
            TaskOutput(
                streamText = knownTextVi,
                isFinal = true,
                secondaryVlmEmpty = true,
                detections = validRoadSigns,
                signResult = SignResult.RoadSignsDetected(matches, hasEdgeClippedSigns = hasEdgeClippedSigns),
            )
        )
    }

    private suspend fun FlowCollector<TaskOutput>.collectMixedVlmSupplement(
        vlmFrame: FrameBuffer,
        vlmDesc: ModelDescriptor,
        knownTextVi: String,
        validRoadSigns: List<DetectionBox>,
        matches: List<TrafficSignMatch>,
    ): String? {
        val signVlmConfig = VlmGenerationConfig.forMode(FeatureMode.TRAFFIC_SIGN)
        if (!vlmEngine.load(vlmDesc, signVlmConfig)) return null
        val catalog = modelStore.loadCatalog()
        val rawStream = vlmEngine.generateStream(
            frame = vlmFrame,
            systemPromptVi = catalog.systemSafetyPromptVi,
            userPromptVi = buildMixedSignVlmPrompt(matches),
            resetKvCache = true,
            maxTokensOverride = signVlmConfig.maxPredictTokens,
        )
        val acc = StringBuilder()
        val splitter = VietnameseClauseSplitter()
        rawStream.collect { part ->
            currentCoroutineContext().ensureActive()
            acc.append(part)
            val curExtra = acc.toString().trim()
            val combinedStream = if (curExtra.isBlank()) knownTextVi else "$knownTextVi\n$curExtra"
            for (clause in splitter.append(part)) {
                emit(TaskOutput(streamText = combinedStream, latestClauseForTts = clause, isFinal = false, detections = validRoadSigns))
            }
        }
        currentCoroutineContext().ensureActive()
        val cleanExtra = acc.toString().trim()
        if (cleanExtra.isNotEmpty()) {
            for (tail in splitter.finish()) {
                emit(TaskOutput(streamText = "$knownTextVi\n$cleanExtra", latestClauseForTts = tail, isFinal = false, detections = validRoadSigns))
            }
        }
        return cleanExtra.ifEmpty { null }
    }
}
