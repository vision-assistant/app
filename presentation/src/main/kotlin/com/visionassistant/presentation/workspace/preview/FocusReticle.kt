package com.visionassistant.presentation.workspace.preview

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.FocusState.Phase
import com.visionassistant.application.api.FocusState.Point
import com.visionassistant.presentation.design.palette

/** The mark is decoration. Never move the actual metering point to make a glyph fit at a corner. */
@Composable
internal fun FocusReticle(point: Point) {
    val seeking = point.phase == Phase.SEEKING
    val locked = point.phase == Phase.LOCKED
    val missed = point.phase == Phase.MISSED
    val sizeDp by animateFloatAsState(if (seeking) 66f else 54f, tween(160), label = "focus-brackets")
    val color = when {
        seeking -> Color.White
        missed -> Color(0xFFFF867C)
        else -> palette.torchYellow
    }
    Canvas(Modifier.fillMaxSize().testTag("focus-mark")) {
        val side = minOf(sizeDp.dp.toPx(), size.minDimension * .55f)
        if (side <= 0f) return@Canvas
        val inset = minOf(side * .5f + 3.dp.toPx(), size.minDimension * .5f)
        val center = Offset((point.x * size.width).coerceIn(inset, size.width - inset),
            (point.y * size.height).coerceIn(inset, size.height - inset))
        fun outline(ink: Color, stroke: Float) {
            val radius = side * .5f
            val arm = side * .26f
            for (dx in -1..1 step 2) for (dy in -1..1 step 2) {
                val corner = center + Offset(dx * radius, dy * radius)
                drawLine(ink, corner, corner - Offset(dx * arm, 0f), stroke, StrokeCap.Round)
                drawLine(ink, corner, corner - Offset(0f, dy * arm), stroke, StrokeCap.Round)
            }
            if (locked) padlock(center, side, ink, stroke)
            if (missed) for (dy in -1..1 step 2) {
                val offset = Offset(side * .10f, dy * side * .10f)
                drawLine(ink, center - offset, center + offset, stroke, StrokeCap.Round)
            }
        }
        outline(Color.Black.copy(alpha = .68f), 3.6.dp.toPx())
        outline(color, 2.dp.toPx())
    }
}

private fun DrawScope.padlock(center: Offset, side: Float, ink: Color, stroke: Float) {
    val unit = side / 54f
    drawArc(ink, 180f, 180f, false, center - Offset(5f, 10f) * unit, Size(10f, 16f) * unit,
        style = Stroke(stroke, cap = StrokeCap.Round))
    drawRoundRect(ink, center - Offset(8f, 2f) * unit, Size(16f, 11f) * unit, CornerRadius(2f * unit), style = Stroke(stroke))
}
