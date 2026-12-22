package com.visionassistant.presentation.design

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.visionassistant.presentation.R

private const val viewport = 24f
private const val slashWidth = 2.34f
private val glyphSize = 34.dp
private data class TorchPaints(val bolt: Paint, val slash: Paint?)

/** The same unframed icon is drawn over the viewfinder and over the walkthrough scrim. */
@Composable
internal fun TorchGlyph(lit: Boolean) {
    val shape = stringResource(R.string.torch_bolt)
    val slash = stringResource(R.string.torch_off_slash)
    val gap = stringResource(R.string.torch_off_gap)
    val bolt = remember(shape, gap, lit) {
        val path = PathParser().parsePathString(shape).toPath()
        if (lit) path else Path.combine(PathOperation.Difference, path, PathParser().parsePathString(gap).toPath())
    }
    val mark = remember(slash) { PathParser().parsePathString(slash).toPath() }
    val colors = palette
    val face = if (lit) colors.torchYellow else colors.torchGray
    val strong = colors.strong
    val ink = if (lit) colors.lightOnInk else colors.lightOffInk
    val fill = if (lit) colors.lightOnFill else colors.lightOffFill
    val shadow = if (!strong || lit && colors.dark) ink else fill
    val paints = remember(face, shadow, strong, lit) {
        fun paint(stroke: Boolean) = Paint().apply {
            color = face
            if (stroke) {
                style = PaintingStyle.Stroke
                strokeCap = StrokeCap.Round
                strokeWidth = slashWidth
            }
            // A tight shadow travels with the bolt on both white paper and dark scenes.
            val opacity = if (strong) .98f else .82f
            asFrameworkPaint().setShadowLayer(if (strong) 1.45f else 1.15f, 0f, .65f, shadow.copy(alpha = opacity).toArgb())
        }
        TorchPaints(paint(stroke = false), if (lit) null else paint(stroke = true))
    }
    Canvas(Modifier.size(glyphSize)) {
        scale(size.minDimension / viewport, pivot = Offset.Zero) {
            drawIntoCanvas { canvas ->
                canvas.drawPath(bolt, paints.bolt)
                paints.slash?.let { canvas.drawPath(mark, it) }
            }
        }
    }
}
