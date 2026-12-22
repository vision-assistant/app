package com.visionassistant.presentation.workspace.preview

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Position the two independent targets and reserve their exact touch margins for the panel. */
internal class CameraToolLayout(
    height: Dp, landscape: Boolean, light: Boolean, zoom: Boolean, fontScale: Float = 1f,
) {
    companion object {
        val lightSide = 50.dp
        val zoomWidth = 60.dp
        val zoomHeight = 48.dp
        val lightEnd = 12.dp
        private val gap = 4.dp
        private val minimumPanel = zoomHeight * 2 + 12.dp
        fun zoomWidthFor(fontScale: Float): Dp = (zoomWidth.value * fontScale.coerceIn(1f, 1.45f)).dp
    }

    val resolvedZoomWidth = zoomWidthFor(fontScale)
    val lightTop = 12.dp
    private val rowBottom = lightTop + lightSide
    val side = (light || zoom) && (landscape || height < rowBottom + minimumPanel)
    // Only a very short portrait frame needs the two controls in a column.
    private val stacked = side && !landscape && light && zoom && height >= rowBottom + gap * 2 + zoomHeight
    val zoomEnd = if (light && !stacked) lightEnd + lightSide + gap else lightEnd
    val zoomTop = if (stacked) rowBottom + gap else lightTop + (lightSide - zoomHeight) / 2
    val clearance = when {
        !side -> 0.dp
        zoom -> zoomEnd + resolvedZoomWidth + gap
        else -> lightEnd + lightSide + gap
    }
    val topReserve = if (!side && (light || zoom)) rowBottom else 0.dp
}
