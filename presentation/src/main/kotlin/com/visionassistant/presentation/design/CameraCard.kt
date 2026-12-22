package com.visionassistant.presentation.design

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

internal fun cameraCardRadius(compact: Boolean) = if (compact) 18.dp else 20.dp

@Composable
internal fun cameraGlass(): Color {
    val colors = palette
    return when {
        colors.strong -> colors.panel
        colors.dark -> Color(0xE0091B2D)
        else -> Color(0xDEFFFFFF)
    }
}

// Only the live surface or the captured image contributes to this display list.
// Neither the camera buffer nor a second photo bitmap is exposed to the UI.
private class Backdrop(val pixels: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Zero)
}

private val LocalBackdrop = staticCompositionLocalOf<Backdrop?> { null }

@Composable
internal fun CameraBackdrop(enabled: Boolean, content: @Composable () -> Unit) {
    val backdrop = if (enabled && !palette.strong && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        LocalView.current.isHardwareAccelerated) {
        val layer = rememberGraphicsLayer()
        remember(layer) { Backdrop(layer) }
    } else null
    CompositionLocalProvider(LocalBackdrop provides backdrop, content = content)
}

@Composable
internal fun Modifier.cameraPixels(): Modifier {
    val source = LocalBackdrop.current ?: return this
    return onGloballyPositioned { source.origin = it.positionInRoot() }.drawWithContent {
        source.pixels.record { this@drawWithContent.drawContent() }
        drawLayer(source.pixels)
    }
}

private const val DOWNSAMPLE = 4f

@Composable
private fun Modifier.frostedBackground(): Modifier {
    val source = LocalBackdrop.current ?: return this
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin = it.positionInRoot() }.drawWithCache {
        // Restrict the filtered layer to the card at one quarter of each dimension.
        val crop = IntSize(ceil(size.width / DOWNSAMPLE).toInt(), ceil(size.height / DOWNSAMPLE).toInt())
        val filter = obtainGraphicsLayer()
        val radius = 19.dp.toPx() / DOWNSAMPLE
        filter.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
        onDrawBehind {
            if (crop.width == 0 || crop.height == 0) return@onDrawBehind
            val offset = source.origin - origin
            filter.record(size = crop) {
                scale(1f / DOWNSAMPLE, pivot = Offset.Zero) {
                    translate(offset.x, offset.y) { drawLayer(source.pixels) }
                }
            }
            scale(DOWNSAMPLE, pivot = Offset.Zero) { drawLayer(filter) }
        }
    }
}

@Composable
internal fun Modifier.cameraCard(compact: Boolean): Modifier {
    val colors = palette
    val shape = RoundedCornerShape(cameraCardRadius(compact))
    val stroke = when {
        colors.strong -> colors.text
        colors.dark -> colors.line
        else -> Color(0xADFFFFFF)
    }
    return clip(shape).frostedBackground().background(cameraGlass()).border(colors.outline, stroke, shape)
}
