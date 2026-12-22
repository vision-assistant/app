package com.visionassistant.presentation.guidance

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SweepGradient
import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.presentation.design.LocalStillGuide
import com.visionassistant.presentation.design.palette

/** The control and card share one clock. A repaint never recreates the animation. */
private const val REVOLUTION_MS = 3_600
internal val LocalGuidePhase = staticCompositionLocalOf<State<Float>?> { null }

@Composable
internal fun rememberGuidePhase(active: Boolean): State<Float>? {
    if (!active || LocalStillGuide.current) return null
    return rememberInfiniteTransition(label = "Viền hướng dẫn").animateFloat(
        0f, 1f, infiniteRepeatable(tween(REVOLUTION_MS, easing = LinearEasing)), label = "Vị trí",
    )
}

private val spectrum = intArrayOf(
    0xFFFF304E.toInt(), 0xFFFF8411.toInt(), 0xFFFFE135.toInt(), 0xFF03E692.toInt(),
    0xFF10C9FF.toInt(), 0xFF305BFF.toInt(), 0xFFC545FF.toInt(), 0xFFFF304E.toInt(),
)

/** One unbroken stroke. Rotate its shader only, never the outline or its hit target. */
internal class GuideTrace(path: Path, pixels: Float, private val strong: Boolean, ink: Color) {
    private val outline = path.asAndroidPath()
    private val pivot = path.getBounds().center
    private val matrix = Matrix()
    private val spectrumShader = SweepGradient(pivot.x, pivot.y, spectrum, null)
    private val width = if (strong) pixels * 1.18f else pixels
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = width
        shader = spectrumShader
    }
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = width + pixels * .75f
        color = ink.copy(alpha = if (strong) 1f else .52f).toArgb()
    }

    fun DrawScope.render(turn: Float) = drawIntoCanvas { canvas ->
        matrix.setRotate(turn * 360f, pivot.x, pivot.y)
        spectrumShader.setLocalMatrix(matrix)
        val surface = canvas.nativeCanvas
        // A dim outer glow and a contrast keyline keep the slender stroke legible on photos.
        if (!strong) {
            paint.alpha = 28
            paint.strokeWidth = width * 5f
            surface.drawPath(outline, paint)
            paint.alpha = 58
            paint.strokeWidth = width * 2.7f
            surface.drawPath(outline, paint)
        }
        surface.drawPath(outline, backing)
        paint.strokeWidth = width
        paint.alpha = 255
        surface.drawPath(outline, paint)
    }
}

@Composable
internal fun Modifier.guideFrameBorder(radius: Dp): Modifier {
    val phase = LocalGuidePhase.current
    val colors = palette
    return drawWithCache {
        val inset = .85.dp.toPx()
        val perimeter = Path().apply {
            addRoundRect(RoundRect(Rect(Offset.Zero, size).deflate(inset),
                CornerRadius((radius.toPx() - inset).coerceAtLeast(0f))))
        }
        val trace = GuideTrace(perimeter, 1.85.dp.toPx(), colors.strong, colors.text)
        onDrawWithContent {
            drawContent()
            with(trace) { render(phase?.value ?: 0f) }
        }
    }
}
