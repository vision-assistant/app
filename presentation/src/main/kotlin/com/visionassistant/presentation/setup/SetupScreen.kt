package com.visionassistant.presentation.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.ReaderCue
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Tone
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.presentation.R
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.AssistantRobot
import com.visionassistant.presentation.design.Wordmark
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.Mark
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.WideButton
import com.visionassistant.presentation.design.WorkPulse
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel

@Composable
internal fun SetupScreen(
    setup: StartupState,
    send: (Action) -> Unit,
    audioMessage: String = "",
    readerCue: ReaderCue? = null,
    touchExploration: Boolean = false,
) {
    val progress = setup.progress
    val colors = palette
    val pose = if (setup.smoke?.failed == true) ProvisionStatus.INTEGRITY_ERROR else progress.status
    val band = if (colors.dark || colors.strong) colors.base else Color(0xFFE6F2FF)
    BoxWithConstraints(Modifier.fillMaxSize().background(
        Brush.verticalGradient(listOf(colors.panel, band, colors.panel))
    ), contentAlignment = Alignment.TopCenter) {
        val horizontal = maxWidth >= 480.dp && maxHeight < 494.dp
        val contentWidth = maxWidth.coerceAtMost(if (horizontal) 600.dp else 510.dp)
        val contentHeight = maxHeight
        val compact = horizontal || contentHeight < 490.dp || largeText
        val size = if (compact) 20 else if (contentHeight < 640.dp || setup.failed) 23 else 27
        val factor = when {
            compact && setup.failed -> .33f
            horizontal -> .45f
            compact -> .39f
            setup.failed -> .38f
            else -> .51f
        }
        val art = minOf(contentWidth * (if (horizontal) .39f else .89f), contentHeight * factor)
        val gap = if (compact) 8.dp else 12.dp
        Column(Modifier.width(contentWidth).verticalScroll(rememberScrollState()).heightIn(min = contentHeight)
            .padding(vertical = if (compact) 10.dp else (contentHeight * .05f).coerceIn(14.dp, 48.dp)),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
            SetupHeroSection(compact, horizontal, contentWidth, size, art, pose)
            SetupStatusSection(setup, audioMessage, readerCue, touchExploration, compact, size, gap, send)
        }
    }
}

@Composable
private fun SetupHeroSection(
    compact: Boolean,
    horizontal: Boolean,
    contentWidth: Dp,
    titleSize: Int,
    artWidth: Dp,
    pose: ProvisionStatus,
) {
    @Composable fun Signature() {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Mark(if (compact) 58.dp else (contentWidth * .25f).coerceIn(64.dp, 98.dp))
            Spacer(Modifier.height(if (compact) 5.dp else 8.dp))
            Wordmark(if (compact) 18 else titleSize, maxHeight = contentWidth * .10f)
        }
    }
    if (horizontal) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { Signature() }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                AssistantRobot(Modifier.width(artWidth), pose)
            }
        }
    } else {
        Signature()
        AssistantRobot(Modifier.width(artWidth), pose)
    }
}

@Composable
private fun SetupStatusSection(
    setup: StartupState,
    audioMessage: String,
    readerCue: ReaderCue?,
    touchExploration: Boolean,
    compact: Boolean,
    titleSize: Int,
    gap: Dp,
    send: (Action) -> Unit,
) {
    val colors = palette
    val progress = setup.progress
    val message = setup.statusMessage()
    val downloadingShown = progress.status == ProvisionStatus.DOWNLOADING ||
        (progress.percent > 0 && progress.status in setOf(ProvisionStatus.VERIFYING, ProvisionStatus.CHECKING))
    Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 16.dp else 24.dp)
        .heightIn(min = if (compact) 108.dp else 128.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(gap)) {
        val titleModifier = when {
            setup.failed || downloadingShown -> Modifier.semantics { heading() }
            else -> Modifier.readerPlayback(readerCue).semantics { heading(); liveRegion = LiveRegionMode.Polite }
        }
        Label(setup.statusTitle(), titleModifier,
            if (largeText) 19 else titleSize, FontWeight.ExtraBold, color = when {
                progress.status == ProvisionStatus.WIFI_REQUIRED -> colors.warning
                setup.failed -> colors.danger
                progress.status == ProvisionStatus.READY -> colors.success
                else -> colors.text
            }, align = TextAlign.Center)
        if (audioMessage.isNotBlank()) StatusText(audioMessage, Tone.WARNING, live = !setup.failed, compact = compact)
        if (message != null) Label(
            message.visible,
            Modifier.let { base ->
                if (setup.failed) base.readerPlayback(readerCue).semantics { liveRegion = LiveRegionMode.Polite }
                else base
            }.let { base ->
                message.spoken?.let { description -> base.semantics { contentDescription = description } } ?: base
            },
            color = colors.secondary,
            align = TextAlign.Center,
        )
        if (!downloadingShown && !setup.failed && !setup.ready) {
            WorkPulse(Modifier.widthIn(max = 220.dp).fillMaxWidth(.68f), track = true)
        }
        if (downloadingShown) {
            DownloadProgress(
                download = progress,
                compact = compact,
                milestoneCue = setup.milestoneCue,
                readerCue = readerCue,
                touchExploration = touchExploration,
            )
        }
        if (setup.failed) {
            val wifi = progress.status == ProvisionStatus.WIFI_REQUIRED
            val retry = wifi || progress.status == ProvisionStatus.INSUFFICIENT_STORAGE
            WideButton(if (setup.smoke != null) "Thử lại" else if (retry) "Kiểm tra lại" else "Tải lại", { send(Action.RetrySetup) },
                Modifier.fillMaxWidth(), if (wifi) R.drawable.ic_wifi else R.drawable.ic_retry)
            if (wifi) WideButton("Dùng mạng di động lần này", { send(Action.UseMobile) },
                Modifier.fillMaxWidth(), primary = false)
        }
        if (setup.failed && setup.offerPortable)
            WideButton("Dùng chế độ tương thích", { send(Action.OfferPortable) },
                Modifier.fillMaxWidth(), primary = false)
        if (setup.failed && setup.canRestore)
            WideButton("Quay lại bản đã cài", { send(Action.KeepInstalled) },
                Modifier.fillMaxWidth(), primary = false)
    }
}
