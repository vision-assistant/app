package com.visionassistant.presentation.workspace.photo

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.PhotoPose
import com.visionassistant.application.workspace.photo.PhotoViewport
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.hintAnchor

/** Buttons, keyboard and accessibility actions share one set of clamped moves. */
internal data class PhotoCommand(
    val label: String,
    val icon: Int,
    val next: PhotoPose,
    val spoken: String = label,
    val target: FirstUse.Target? = null,
    val degrees: Float = 0f,
)

internal class PhotoControls(viewport: PhotoViewport, val position: PhotoPose) {
    private val stepX = viewport.viewportWidth * PhotoPose.PAN_STEP
    private val stepY = viewport.viewportHeight * PhotoPose.PAN_STEP
    private val scale = position.scale
    val zoom = listOf(
        PhotoCommand("Thu nhỏ", R.drawable.ic_minus, viewport.move(position, scale - PhotoPose.ZOOM_STEP),
            "Thu nhỏ ảnh"),
        PhotoCommand("Đặt lại", R.drawable.ic_focus, PhotoPose(),
            "Đặt lại kích thước và vị trí ảnh", FirstUse.Target.PHOTO_RESET),
        PhotoCommand("Phóng to", R.drawable.ic_plus, viewport.move(position, scale + PhotoPose.ZOOM_STEP),
            "Phóng to ảnh", FirstUse.Target.PHOTO_ZOOM),
    )
    val left = PhotoCommand("Xem phần bên trái", R.drawable.ic_arr, viewport.move(position, panX = stepX), degrees = 180f)
    val up = PhotoCommand("Xem phần bên trên", R.drawable.ic_arr, viewport.move(position, panY = stepY), degrees = -90f)
    val down = PhotoCommand("Xem phần bên dưới", R.drawable.ic_arr, viewport.move(position, panY = -stepY), degrees = 90f)
    val right = PhotoCommand("Xem phần bên phải", R.drawable.ic_arr, viewport.move(position, panX = -stepX))
    val arrows = listOf(left, up, down, right)

    fun available(target: FirstUse.Target?): List<PhotoCommand> = when (target) {
        null -> zoom + arrows
        FirstUse.Target.PHOTO_ZOOM -> zoom.filter { it.target == target }
        FirstUse.Target.PHOTO_RESET -> zoom.filter { it.target == target } + arrows
        else -> emptyList()
    }.filter { it.next != position }
}

@Composable
internal fun PhotoTopBar(
    saving: Saving,
    hasImage: Boolean,
    scalePercent: Int,
    hideWords: Boolean,
    send: (Action) -> Unit,
) {
    val writing = saving == Saving.WRITING
    val saved = saving == Saving.SAVED
    val saveLabel = when (saving) {
        Saving.FAILED -> "Thử lưu lại"
        Saving.SAVED -> "Đã lưu"
        Saving.WRITING -> "Đang lưu"
        else -> "Lưu ảnh"
    }
    Row(
        Modifier.heightIn(min = 50.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Tool("Đóng ảnh", R.drawable.ic_back, !writing, Modifier.hintAnchor(FirstUse.Target.BACK)) {
            send(Action.TogglePhoto)
        }
        if (hasImage) {
            Label(
                "$scalePercent%",
                Modifier.weight(1f).semantics {
                    contentDescription = "Thu phóng $scalePercent phần trăm"
                },
                if (largeText) 16 else 20,
                FontWeight.Bold,
                align = TextAlign.Center,
            )
            Tool(saveLabel, if (saved) R.drawable.ic_check else R.drawable.ic_download,
                !saved && !writing, Modifier.hintAnchor(FirstUse.Target.SAVE),
                caption = !hideWords, primary = !saved && !writing,
                spoken = if (saved || writing || saving == Saving.FAILED) saveLabel else "Lưu ảnh vào thiết bị") {
                send(Action.SavePhoto)
            }
        }
    }
}

@Composable
internal fun PhotoZoomControls(
    controls: PhotoControls,
    hideWords: Boolean,
    target: FirstUse.Target?,
    onPoseChange: (PhotoPose) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (command in controls.zoom) {
            val enabled = command.next != controls.position && (target == null || target == command.target)
            Tool(command.label, command.icon, enabled, Modifier.weight(1f).hintAnchor(command.target),
                caption = !hideWords, spoken = command.spoken, stacked = true) {
                onPoseChange(command.next)
            }
        }
    }
}

@Composable
internal fun PhotoPanControls(controls: PhotoControls, modifier: Modifier, onPoseChange: (PhotoPose) -> Unit) {
    Row(modifier.padding(6.dp).clip(RoundedCornerShape(17.dp)).background(Color(0xF00D2139)).padding(2.dp)) {
        for (arrow in controls.arrows) {
            Tool(arrow.label, arrow.icon, controls.position != arrow.next, Modifier,
                degrees = arrow.degrees, onImage = true) { onPoseChange(arrow.next) }
        }
    }
}

@Composable
private fun Tool(
    label: String, icon: Int, enabled: Boolean, modifier: Modifier,
    degrees: Float = 0f, caption: Boolean = false, primary: Boolean = false, spoken: String = label,
    onImage: Boolean = false, stacked: Boolean = false, choose: () -> Unit,
) {
    val colors = palette
    val ink = when {
        onImage -> Color.White.copy(alpha = if (enabled) 1f else .44f)
        !enabled -> colors.secondary
        primary -> colors.onFilled
        else -> colors.accent
    }
    val fill = when {
        onImage -> Color.Transparent
        primary && enabled -> colors.filled
        else -> colors.tint
    }
    val shape = RoundedCornerShape(16.dp)
    val chip = modifier.widthIn(min = 48.dp).heightIn(min = 48.dp)
        .clip(shape).background(fill)
        .then(if (!onImage && colors.strong) Modifier.border(colors.outline, colors.text, shape) else Modifier)
        .semantics { contentDescription = spoken }
        .clickable(enabled = enabled, role = Role.Button, onClick = choose)
        .padding(horizontal = if (caption) 7.dp else 0.dp, vertical = 5.dp)
    val title: @Composable () -> Unit = {
        if (caption) Label(label, Modifier.clearAndSetSemantics { }, 16, FontWeight.Bold, ink)
    }
    if (stacked) {
        Column(chip, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Glyph(icon, tint = ink, size = 24.dp)
            title()
        }
    } else {
        Row(chip, horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Glyph(icon, Modifier.rotate(degrees), ink, 24.dp)
            title()
        }
    }
}
