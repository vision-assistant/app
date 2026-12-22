package com.visionassistant.presentation.input

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Workspace
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.Square
import com.visionassistant.presentation.design.cameraGlass
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.design.type
import com.visionassistant.presentation.guidance.hintAnchor

@Composable
internal fun QueryField(session: Workspace, send: (Action) -> Unit, enabled: Boolean, compact: Boolean) {
    val colors = palette
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val asking = session.asking
    val hint = when {
        !asking -> "Gõ tên vật"
        largeText -> "Hỏi…"
        session.conversation.transcript.isEmpty() -> "Gõ câu hỏi…"
        else -> "Hỏi tiếp…"
    }
    val size = if (compact) 16 else 17
    val fieldStyle = type(size, FontWeight.Medium, colors.text)
    val ready = session.draft.isNotBlank() && !session.busy && enabled
    val submit = {
        if (ready) {
            focus.clearFocus()
            send(Action.Submit)
        }
    }
    val keepComposerGroup = !asking || ready
    BoxWithConstraints(Modifier.fillMaxWidth().then(
        if (keepComposerGroup) Modifier.semantics { isTraversalGroup = true; traversalIndex = -1.5f } else Modifier
    ).heightIn(min = if (compact) 52.dp else 57.dp)
        .panel(16.dp, cameraGlass(), if (focused) colors.accent else colors.secondary).padding(horizontal = 4.dp, vertical = 3.dp)) {
        // Allocate the actions first. Only text may wrap or scroll, including unbroken names.
        val showSendIcon = !largeText && !compact && maxWidth >= 296.dp
        // Count complete lines at the current Android text scale. Let the field grow
        // before it scrolls, while keeping a fixed touch target for each trailing action.
        val lineLimit = when {
            largeText -> 2
            maxWidth >= 268.dp -> 4
            else -> 3
        }
        val lines = with(LocalDensity.current) {
            (maxHeight.toPx() / fieldStyle.lineHeight.toPx()).toInt().coerceIn(1, lineLimit)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = session.draft, onValueChange = { send(Action.Edit(it)) }, enabled = enabled,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).padding(start = 6.dp, end = 4.dp)
                    .onFocusChanged { focused = it.isFocused }.hintAnchor(FirstUse.Target.FIELD)
                    .semantics {
                        if (!keepComposerGroup) traversalIndex = -1.5f
                        contentDescription = if (asking) "Câu hỏi về ảnh" else "Tên vật cần tìm"
                        if (!asking) session.search.exactTargetName?.let { stateDescription = "Sẽ tìm $it" }
                    },
                textStyle = fieldStyle, cursorBrush = SolidColor(colors.accent),
                maxLines = lines,
                keyboardOptions = KeyboardOptions(imeAction = if (asking) ImeAction.Send else ImeAction.Search),
                keyboardActions = KeyboardActions(onSend = { submit() }, onSearch = { submit() }),
                decorationBox = { field ->
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        if (session.draft.isEmpty()) Label(hint, Modifier.clearAndSetSemantics {}, size, color = colors.secondary)
                        field()
                    }
                },
            )
            if (session.draft.isNotEmpty() && enabled) {
                Square(if (asking) "Xóa câu hỏi" else "Xóa tên vật", R.drawable.ic_close, { send(Action.Edit("")) },
                    color = colors.accent, fill = colors.wash, side = 48.dp)
                if (asking) Spacer(Modifier.width(4.dp))
            }
            if (asking) {
                val ink = if (ready) colors.onFilled else colors.secondary
                Row(Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).hintAnchor(FirstUse.Target.SUBMIT, corner = 12.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (ready) colors.filled else colors.line)
                    .semantics {
                        contentDescription = "Gửi câu hỏi"
                        if (!ready) {
                            traversalIndex = 3f
                            disabled()
                            stateDescription = if (session.busy || !enabled) "Đang xử lý" else "Cần nhập câu hỏi trước"
                        }
                    }
                    .clickable(enabled = ready, role = Role.Button, onClick = submit)
                    .padding(horizontal = if (showSendIcon) 10.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    if (showSendIcon) {
                        Glyph(R.drawable.ic_send, tint = ink, size = 19.dp)
                        Spacer(Modifier.width(5.dp))
                    }
                    Label("Gửi", size = 16, weight = FontWeight.Bold, color = ink)
                }
            }
        }
    }
}
