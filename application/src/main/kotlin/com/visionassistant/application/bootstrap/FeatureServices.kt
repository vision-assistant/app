package com.visionassistant.application.bootstrap

import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SetupCueSpeaker
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelStore
import com.visionassistant.application.port.inference.SpecialistVisionEngine
import com.visionassistant.application.port.inference.VlmEngine
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import kotlinx.coroutines.CoroutineDispatcher

data class Definitions(val prompts: PromptCatalog, val objects: List<CocoEntry>, val signs: List<SignEntry>)

class FeatureServices(
    val camera: FrameSource,
    val vision: VlmEngine,
    val detectors: SpecialistVisionEngine,
    val voice: SpeechEngine,
    val models: ModelStore,
    val haptics: HapticFeedback,
    val definitions: Definitions,
    val thermal: () -> Boolean,
    val now: () -> Long,
    val compute: CoroutineDispatcher,
    val timing: SessionTimingPolicy = SessionTimingPolicy(),
    val lowMemory: () -> Boolean = { false },
    val setupCueSpeaker: SetupCueSpeaker = object : SetupCueSpeaker {},
    val thermalSevere: () -> Boolean = { false },
    val shouldEvictVlmForSpecialist: () -> Boolean = lowMemory,
)
