package com.visionassistant.application.api

import com.visionassistant.domain.finder.FinderRequest
import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.TargetLexiconMatch

data class FinderState(
    val target: TargetLexiconMatch? = null,
    val sonarTargetVi: String? = null,
    val finderIntroLine: String = "",
    val finderDistanceNoteShown: Boolean = false,
    val guidance: GuidanceUpdate? = null,
    val stopTone: Tone? = null,
    val trackingExpired: Boolean = false,
    val request: FinderRequest = FinderRequest.Empty,
) {
    val finderStopped get() = stopTone != null
    val exactTargetName get() = (request as? FinderRequest.Track)?.match?.canonicalVi
}
