package com.visionassistant.presentation.workspace.preview

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import com.visionassistant.domain.vision.RectNorm
import kotlin.math.roundToInt

/** CameraX FIT_CENTER and Compose Fit both center the rotated, unmirrored rear image. */
internal fun fittedFrame(view: Size, frameWidthPx: Int, frameHeightPx: Int): Rect {
    if (frameWidthPx <= 0 || frameHeightPx <= 0 || view.isEmpty()) return Rect.Zero
    val source = Size(frameWidthPx.toFloat(), frameHeightPx.toFloat())
    val scale = ContentScale.Fit.computeScaleFactor(source, view)
    val width = source.width * scale.scaleX
    val height = source.height * scale.scaleY
    val left = ((view.width - width.roundToInt()) / 2f).roundToInt().toFloat()
    val top = ((view.height - height.roundToInt()) / 2f).roundToInt().toFloat()
    return Rect(left, top, left + width, top + height)
}

internal fun Rect.project(box: RectNorm): Rect = Rect(
    left + width * box.left, top + height * box.top,
    left + width * box.right, top + height * box.bottom,
)
