package com.visionassistant.presentation.design

import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalReducedMotion = staticCompositionLocalOf { false }
// A functional focus indicator is still useful with high contrast enabled.
internal val LocalStillGuide = staticCompositionLocalOf { false }
