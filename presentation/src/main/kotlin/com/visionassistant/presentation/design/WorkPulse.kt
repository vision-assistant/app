package com.visionassistant.presentation.design

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos

private const val PULSE_PERIOD_MS = 1_450

/** Companion to a stable status label. No fabricated percentage or additional live region. */
@Composable
internal fun WorkPulse(
    modifier: Modifier = Modifier,
    ink: Color = palette.accent,
    track: Boolean = false,
) {
    val still = LocalReducedMotion.current
    val phase = if (still) null else rememberInfiniteTransition(label = "Tiến trình").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(PULSE_PERIOD_MS, easing = LinearEasing)),
        label = "Nhịp chờ",
    )
    val footprint = if (track) Modifier.height(7.dp) else Modifier.size(22.dp)
    Canvas(modifier.then(footprint).testTag("workPulse")) {
        val radians = (phase?.value ?: .5f) * 2 * PI
        if (track) {
            val radius = CornerRadius(size.height / 2)
            val length = size.width * .34f
            val x = (size.width - length) * ((1 - cos(radians)) / 2).toFloat()
            drawRoundRect(ink.copy(alpha = .16f), cornerRadius = radius)
            drawRoundRect(ink, Offset(x, 0f), Size(length, size.height), radius)
        } else {
            val unit = size.minDimension / 6
            repeat(3) { i ->
                val weight = if (still) .65f else ((1.0 + cos(radians - i * PI / 2)) / 2.0).toFloat()
                val h = unit * (1.25f + 3.1f * weight)
                val left = center.x + unit * ((i - 1) * 1.85f - .5f)
                drawRoundRect(ink.copy(alpha = .66f + .34f * weight),
                    Offset(left, center.y - h / 2), Size(unit, h), CornerRadius(unit / 2))
            }
        }
    }
}
