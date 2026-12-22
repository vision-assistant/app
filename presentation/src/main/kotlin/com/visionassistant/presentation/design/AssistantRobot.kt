package com.visionassistant.presentation.design

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.presentation.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val FLOAT_CYCLE_MS = 5_400
private val TWO_PI = (2.0 * PI).toFloat()

/** One sprite per status. Positions use the vector viewport instead of device pixels. */
@Composable
internal fun AssistantRobot(modifier: Modifier, status: ProvisionStatus? = null) {
    val home = status == null
    val sprite = when (status) {
        null -> R.drawable.va_pose_home
        ProvisionStatus.DOWNLOADING -> R.drawable.va_pose_download
        ProvisionStatus.CHECKING -> R.drawable.va_pose_checking
        ProvisionStatus.VERIFYING -> R.drawable.va_pose_verify
        ProvisionStatus.WIFI_REQUIRED -> R.drawable.va_pose_wifi
        ProvisionStatus.READY -> R.drawable.va_pose_ready
        else -> R.drawable.va_pose_error
    }
    val phase = if (LocalReducedMotion.current || palette.strong) null else
        rememberInfiniteTransition(label = "Linh vật").animateFloat(
            0f, TWO_PI, infiniteRepeatable(tween(FLOAT_CYCLE_MS, easing = LinearEasing)), label = "Nhịp bay",
        )
    val viewport = if (home) Size(308f, 290f) else Size(360f, 281f)
    BoxWithConstraints(modifier.aspectRatio(viewport.width / viewport.height), contentAlignment = Alignment.Center) {
        val unit = minOf(maxWidth / viewport.width, maxHeight / viewport.height)
        if (!palette.strong) RobotOrbit(unit, phase, home)
        val width = unit * (if (home) 232f else 198f)
        Box(Modifier.width(width).aspectRatio(170f / 194f).offset(y = unit * -8f)
            .testTag("assistantRobot").graphicsLayer {
                translationY = sin(phase?.value ?: 0f) * size.height * .014f
            }) {
            Image(painterResource(sprite), null, Modifier.fillMaxSize())
            if (status == ProvisionStatus.DOWNLOADING) DownloadArrow(phase)
        }
    }
}

@Composable
private fun RobotOrbit(unit: Dp, phase: State<Float>?, home: Boolean) {
    val night = palette.dark
    val halo = if (night) listOf(Color(0x62167EEA), Color(0x26167FE6), Color(0x002E8DFF))
        else listOf(Color(0x4D67CAFF), Color(0x1D66BEFF), Color(0x0066BEFF))
    Canvas(Modifier.fillMaxSize()) {
        drawOval(Brush.radialGradient(halo, radius = size.width * .51f))
        val edge = if (night) Color(0x5668C7FF) else Color(0x7090C9FF)
        drawOval(edge, Offset(size.width * .05f, size.height * .18f),
            Size(size.width * .90f, size.height * .57f), style = Stroke(1.dp.toPx()))
        val shade = if (night) Color(0x501E76DA) else Color(0x262782EC)
        drawOval(shade, Offset(size.width * .26f, size.height * .915f),
            Size(size.width * .48f, size.height * .057f))
    }
    if (home) {
        Satellite(-109, -91, -12f, R.drawable.ic_book, 0f, unit * 48, unit, phase)
        Satellite(118, -59, 13f, R.drawable.ic_audio, 2.1f, unit * 50, unit, phase)
        Satellite(-123, 54, -11f, R.drawable.ic_chat, 4.2f, unit * 44, unit, phase)
    } else {
        Satellite(-134, -53, -12f, R.drawable.ic_photo, 0f, unit * 56, unit, phase)
        Satellite(119, -85, 12f, R.drawable.ic_audio, 2f, unit * 55, unit, phase)
        Satellite(135, 29, 14f, R.drawable.ic_book, 3.6f, unit * 52, unit, phase)
    }
}

@Composable
private fun Satellite(x: Int, y: Int, tilt: Float, icon: Int, delay: Float, edge: Dp, unit: Dp, phase: State<Float>?) {
    val night = palette.dark
    val fill = if (night) Color(0xFF14386A) else Color(0xFFD3EAFF)
    val stroke = if (night) Color(0xFF357FC8) else Color(0xFF94C9FF)
    val ink = if (night) Color(0xFF9ADCFF) else Color(0xFF075AD2)
    Box(Modifier.offset(unit * x, unit * y).size(edge).graphicsLayer {
        rotationZ = tilt
        translationY = if (phase == null) 0f else sin(phase.value + delay) * size.height * .075f
    }.panel(edge * .34f, fill, stroke), contentAlignment = Alignment.Center) {
        Glyph(icon, tint = ink, size = edge * .64f)
    }
}

@Composable
private fun DownloadArrow(phase: State<Float>?) {
    Canvas(Modifier.fillMaxSize()) {
        val u = size.width / 170f
        val dy = if (phase == null) 0f else 1f - 3f * cos(phase.value * 4f)
        val arrow = Path().apply {
            moveTo(85*u, (122+dy)*u)
            lineTo(85*u, (144+dy)*u)
            moveTo(73*u, (133+dy)*u)
            lineTo(85*u, (145+dy)*u)
            lineTo(97*u, (133+dy)*u)
        }
        drawPath(arrow, Color(0xFF0066DF), style = Stroke(width = u * 5, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
