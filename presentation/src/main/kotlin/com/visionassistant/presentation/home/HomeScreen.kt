package com.visionassistant.presentation.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Tone
import com.visionassistant.presentation.R
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.AssistantRobot
import com.visionassistant.presentation.design.Wordmark
import com.visionassistant.presentation.design.Identity
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.Mark
import com.visionassistant.presentation.design.Palette
import com.visionassistant.presentation.design.Square
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.features
import com.visionassistant.presentation.design.homeIsLinear
import com.visionassistant.presentation.design.homeWidthLimit
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.guidance.GuideBookmark
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor

@Composable
internal fun HomeScreen(state: AssistantState, send: (Action) -> Unit) {
    val colors = palette
    val top = if (colors.strong) colors.base else lerp(colors.base, colors.logo, .04f)
    BoxWithConstraints(Modifier.fillMaxSize().semantics {
        if (state.settings.access.touchExploration && !state.walk.enabled) paneTitle = "Trang chủ"
    }.background(
        Brush.verticalGradient(0f to top, .48f to colors.base, 1f to colors.panel)
    ), contentAlignment = Alignment.TopCenter) {
        val width = maxWidth.coerceAtMost(homeWidthLimit)
        val linear = homeIsLinear(width, LocalDensity.current.fontScale)
        val small = width < 365.dp || maxHeight < 680.dp
        val gutter = if (small) 14.dp else 20.dp
        val gap = if (small) 10.dp else 14.dp
        val header = if (small) 64.dp else 78.dp
        val intro = (maxHeight * .218f).coerceIn(if (small) 92.dp else 126.dp, (width * .49f).coerceAtLeast(if (small) 92.dp else 126.dp))
        val tile = ((maxHeight - header - intro - gap * 2 - gutter) / 3f)
            .coerceIn(112.dp, (width * .56f).coerceAtLeast(112.dp))
        @Composable fun Brand() {
            Row(Modifier.fillMaxWidth().heightIn(min = header).padding(vertical = if (linear) 6.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 52.dp).hintAnchor(FirstUse.Target.BRAND),
                    verticalAlignment = Alignment.CenterVertically) {
                    Mark(if (small) 45.dp else 54.dp)
                    Spacer(Modifier.width(8.dp))
                    Wordmark(if (small || largeText) 20 else 24,
                        Modifier.weight(1f).readerPlayback(state.playback.readerCue?.takeIf { state.message.isBlank() }).semantics {
                            heading()
                            traversalIndex = -1f
                        }, maxHeight = if (linear) 26.dp else 29.dp)
                }
                if (LocalCurrentTip.current?.tucked == true) {
                    GuideBookmark()
                    Spacer(Modifier.width(6.dp))
                }
                Square("Cài đặt", R.drawable.ic_settings, { send(Action.Settings) }, Modifier.guideRow(GuideRow.HEADER).hintAnchor(FirstUse.Target.SETTINGS).semantics { traversalIndex = 1f }, color = colors.logo)
            }
        }
        @Composable fun Banner() {
            // Keep the same physical tile positions during orientation and daily use.
            if (!linear) HomeIntro(intro, small)
            if (state.message.isNotBlank()) {
                StatusText(state.message, Tone.WARNING)
                Spacer(Modifier.height(gap))
            }
        }
        @Composable fun Features() {
            if (linear) {
                Spacer(Modifier.height(12.dp))
                features.forEachIndexed { i, item ->
                    if (i > 0) Spacer(Modifier.height(gap))
                    Row(Modifier.fillMaxWidth().heightIn(min = 82.dp).hintAnchor(FirstUse.Target.OPEN, item.mode, 20.dp).panel(20.dp, item.fill(colors), item.stroke(colors))
                        .clickable(role = Role.Button) { send(Action.Open(item.mode)) }
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(item.icon), null, Modifier.size(48.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Label(item.name, size = if (small) 16 else 17, weight = FontWeight.Bold)
                        }
                    }
                }
            } else features.chunked(2).forEachIndexed { index, pair ->
                if (index > 0) Spacer(Modifier.height(gap))
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (item in pair) {
                        FeatureTile(item, tile, small, Modifier.weight(1f).fillMaxHeight()) {
                            send(Action.Open(item.mode))
                        }
                    }
                }
            }
        }
        Column(Modifier.width(width).fillMaxHeight().padding(horizontal = gutter)) {
            // The return-to-guide shortcut and Settings must stay reachable on the last row.
            Brand()
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(bottom = gutter)) {
                Banner()
                Features()
            }
        }
    }
}

@Composable
private fun HomeIntro(height: Dp, small: Boolean) {
    val colors = palette
    // The copy never shares its drawing area with the mascot, including at nonstandard scales.
    val textSize = when {
        largeText -> 23
        small -> 25
        else -> 32
    }
    Row(Modifier.fillMaxWidth().heightIn(min = height), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clearAndSetSemantics { }) {
            Label("Bạn muốn", size = textSize, weight = FontWeight.ExtraBold)
            Label("làm gì?", size = textSize, weight = FontWeight.ExtraBold, color = colors.logo)
        }
        AssistantRobot(Modifier.fillMaxWidth(.48f).heightIn(max = height))
    }
}

private fun Identity.fill(colors: Palette) = when {
    colors.strong -> colors.panel
    colors.dark -> lerp(colors.panel, bright, .14f)
    else -> lerp(colors.panel, tint, .82f)
}

private fun Identity.stroke(colors: Palette) = when {
    colors.strong -> colors.text
    colors.dark -> pale
    else -> lerp(colors.panel, darkInk, .58f)
}

@Composable
private fun FeatureTile(item: Identity, height: Dp, small: Boolean, modifier: Modifier, open: () -> Unit) {
    val colors = palette
    val stripe = item.bright.copy(alpha = if (colors.strong) 0f else .06f)
    val inset = if (small) 12.dp else 16.dp
    Column(modifier.heightIn(min = height).hintAnchor(FirstUse.Target.OPEN, item.mode, 22.dp).panel(22.dp, item.fill(colors), item.stroke(colors)).drawBehind {
        val canvasWidth = size.width
        val canvasHeight = size.height
        val sweep = Path().apply {
            moveTo(canvasWidth, canvasHeight * .07f)
            quadraticTo(canvasWidth * .61f, canvasHeight * .36f, canvasWidth * .21f, canvasHeight)
            lineTo(canvasWidth * .56f, canvasHeight)
            quadraticTo(canvasWidth * .78f, canvasHeight * .60f, canvasWidth, canvasHeight * .39f)
            close()
        }
        drawPath(sweep, Brush.linearGradient(listOf(Color.Transparent, stripe)))
    }.clickable(role = Role.Button, onClick = open)
        .padding(start = inset, end = if (small) 8.dp else 12.dp).padding(vertical = if (small) 11.dp else 14.dp),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.Center) {
        val iconSize = (height * .39f).coerceIn(44.dp, 70.dp)
        Image(painterResource(item.icon), null, Modifier.offset(x = (-5).dp).size(iconSize))
        Spacer(Modifier.height(if (small) 5.dp else 10.dp))
        Label(item.name, Modifier.fillMaxWidth(), size = if (small) 16 else 17, weight = FontWeight.Bold, align = TextAlign.Start)
    }
}
