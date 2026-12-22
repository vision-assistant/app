package com.visionassistant.infrastructure.android

import android.os.SystemClock
import com.visionassistant.application.bootstrap.Definitions
import com.visionassistant.application.bootstrap.FeatureServices
import com.visionassistant.domain.task.ModelRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Resolve the active detector vocabulary on the same IO path as the other release metadata. */
suspend fun DataGraph.featureServices(): FeatureServices =
    withContext(Dispatchers.IO) {
        val finderClasses = modelStore.getDescriptor(ModelRole.OBJECT_DETECTOR).perClassThresholds.size
        val definitions = Definitions(loadPromptCatalog(), loadObjectLexicon(finderClasses), loadTrafficSigns())
        FeatureServices(
            camera = frameSource,
            vision = vlmEngine,
            detectors = specialistEngine,
            voice = speechEngine,
            models = modelStore,
            haptics = haptics,
            definitions = definitions,
            thermal = { isThermalThrottling },
            now = SystemClock::elapsedRealtime,
            compute = Dispatchers.Default,
            lowMemory = { isLowMemory },
            setupCueSpeaker = setupCueSpeaker,
            thermalSevere = { isThermalSevere },
            shouldEvictVlmForSpecialist = { shouldEvictVlmForSpecialist },
        )
    }
