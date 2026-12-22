package com.visionassistant.presentation.design

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Tone
import com.visionassistant.presentation.R

internal fun Palette.ink(tone: Tone): Color = when (tone) {
    Tone.ERROR -> danger
    Tone.WARNING -> warning
    Tone.SUCCESS -> success
    Tone.NORMAL -> accent
}

@Composable
internal fun StatusText(text: String, tone: Tone, live: Boolean = true, compact: Boolean = false, working: Boolean = false) {
    val colors = palette
    val ink = colors.ink(tone)
    val symbol = when (tone) {
        Tone.ERROR -> R.drawable.ic_alert
        Tone.WARNING -> R.drawable.ic_warning
        Tone.SUCCESS -> R.drawable.ic_check
        Tone.NORMAL -> R.drawable.ic_info
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        if (live) liveRegion = LiveRegionMode.Polite
        if (tone == Tone.ERROR) error(text)
    }, verticalAlignment = Alignment.CenterVertically) {
        if (working && tone == Tone.NORMAL) WorkPulse(ink = ink)
        else Glyph(symbol, tint = ink, size = if (compact) 24.dp else 26.dp)
        Spacer(Modifier.width(8.dp))
        Label(text, Modifier.weight(1f), if (compact) 16 else 17, FontWeight.SemiBold, ink)
    }
}
