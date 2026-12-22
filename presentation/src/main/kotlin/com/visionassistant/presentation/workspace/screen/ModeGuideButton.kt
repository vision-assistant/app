package com.visionassistant.presentation.workspace.screen

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse
import com.visionassistant.presentation.R
import com.visionassistant.presentation.guidance.hintAnchor
import com.visionassistant.presentation.design.ActionIcon
import com.visionassistant.presentation.design.palette

/** Reopen the guide for this mode without replacing the photograph. */
@Composable
internal fun ModeGuideButton(action: Action.Guidance, send: (Action) -> Unit) {
    val label = if (action is Action.OpenModeGuide) "Xem hướng dẫn ${palette.feature.name}" else "Bước tiếp theo"
    ActionIcon(
        label, R.drawable.ic_book, { send(action) },
        if (action is Action.OpenModeGuide) Modifier.size(48.dp).testTag("modeGuide")
        else Modifier.size(48.dp).hintAnchor(FirstUse.Target.HELP),
    )
}
