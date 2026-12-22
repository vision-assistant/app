package com.visionassistant.presentation.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.ReaderCue
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.LocalReducedMotion
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.type
import kotlinx.coroutines.delay

@Composable
internal fun DownloadProgress(
    download: ProvisionProgress,
    compact: Boolean = false,
    milestoneCue: String = "",
    readerCue: ReaderCue? = null,
    touchExploration: Boolean = false,
) {
    val colors = palette
    val progress = download.percent.coerceIn(0, 100)
    val tips = FirstUse.bootTips
    var tip by remember { mutableIntStateOf(0) }
    val reduced = LocalReducedMotion.current
    val pauseTips = reduced || touchExploration
    LaunchedEffect(pauseTips) {
        val rotationMs = SessionTimingPolicy().bootTipRotationMs
        while (!pauseTips) {
            delay(rotationMs)
            tip = (tip + 1) % tips.size
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 11.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().height(13.dp).clip(CircleShape).background(colors.line)
            .testTag("downloadTrack").readerPlayback(readerCue).clearAndSetSemantics {
                contentDescription = "Tiến độ tải"
                if (milestoneCue.isNotBlank()) {
                    stateDescription = milestoneCue
                    liveRegion = LiveRegionMode.Polite
                }
                progressBarRangeInfo = ProgressBarRangeInfo(progress / 100f, 0f..1f)
            }) {
            Box(Modifier.fillMaxWidth(progress / 100f).fillMaxHeight().clip(CircleShape).background(colors.accent))
        }
        Label(
            "$progress%",
            Modifier.testTag("downloadPercent").clearAndSetSemantics { testTag = "downloadPercent" },
            19,
            FontWeight.Bold,
            color = colors.accent,
        )
        // The status and progress retain focus. The rotating tips are never live announcements.
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val style = type(16, FontWeight.Medium, colors.secondary, TextAlign.Center)
            val pixels = constraints.maxWidth
            val reserved = remember(pixels, style, measurer, density) {
                val width = Constraints(maxWidth = pixels)
                val tallest = tips.maxOf { measurer.measure(it, style = style, constraints = width).size.height }
                with(density) { tallest.toDp() }
            }
            Box(Modifier.fillMaxWidth().heightIn(min = reserved), contentAlignment = Alignment.TopCenter) {
                Label(tips[tip], Modifier.testTag("setupTip"), 16, color = colors.secondary, align = TextAlign.Center)
            }
        }
    }
}
