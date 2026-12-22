package com.visionassistant.presentation.accessibility

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import com.visionassistant.application.api.ReaderCue

/**
 * Keep the reading on the existing speaker. The spotlight normally speaks through focus alone.
 * Rearm after one frame so two explicit requests for the same sentence can each be announced.
 * No extra stop in the swipe order and no accessibility event sent to an invisible view.
 */
@Composable
internal fun Modifier.readerPlayback(cue: ReaderCue?): Modifier {
    var ready by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(cue?.serial) {
        if (cue != null) withFrameNanos { ready = cue.serial } else ready = null
    }
    if (cue == null) return this
    return semantics {
        liveRegion = LiveRegionMode.Polite
        if (cue.serial == ready) stateDescription = cue.words
    }
}
