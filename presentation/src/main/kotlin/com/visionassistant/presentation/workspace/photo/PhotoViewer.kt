package com.visionassistant.presentation.workspace.photo

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.PhotoPose
import com.visionassistant.application.workspace.photo.PhotoViewport
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.guidance.GuideBookmark
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.ReportGuideLayout
import kotlin.math.roundToInt

/** The pointer target stays fixed. Only the pixels inside it are transformed. */
@Composable
internal fun FullPhoto(photo: PhotoState, state: AssistantState, send: (Action) -> Unit) {
    val session = state.session ?: return
    val image = (photo as? PhotoState.Ready)?.bitmap
    val colors = palette
    val target = LocalCurrentTip.current?.tip?.tip?.target
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.base).semantics { paneTitle = "Ảnh đã chụp" }) {
        val compact = maxHeight < 485.dp || maxWidth < 345.dp || largeText
        val inset = if (compact) 8.dp else 16.dp
        val hideWords = compact || maxWidth < 360.dp
        var pose by remember(image) { mutableStateOf(PhotoPose()) }
        var bounds by remember { mutableStateOf(IntSize.Zero) }
        val viewport = remember(bounds, image) {
            PhotoViewport(bounds.width, bounds.height, image?.width ?: 1, image?.height ?: 1)
        }
        val position = viewport.clamp(pose)
        val controls = remember(viewport, position) { PhotoControls(viewport, position) }
        LaunchedEffect(viewport) { pose = position }
        val viewer = when {
            photo == PhotoState.Failed -> FirstUse.Viewer.UNAVAILABLE
            position.scale > 1f -> FirstUse.Viewer.MAGNIFIED
            else -> FirstUse.Viewer.FIT
        }
        ReportGuideLayout(state, session, state.walk.layout.copy(viewer = viewer), send)
        Column(Modifier.fillMaxSize().padding(horizontal = inset, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PhotoTopBar(
                saving = session.saving,
                hasImage = image != null,
                scalePercent = (position.scale * 100).roundToInt(),
                hideWords = hideWords,
                send = send,
            )
            if (image == null) {
                PhotoEmptyState(failed = photo == PhotoState.Failed, modifier = Modifier.fillMaxWidth().weight(1f))
                return@Column
            }
            InteractivePhotoCanvas(
                image = image,
                session = session,
                exploring = state.settings.access.touchExploration,
                viewport = viewport,
                controls = controls,
                target = target,
                onPoseChange = { pose = it },
                onBoundsChanged = { bounds = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            PhotoZoomControls(controls, hideWords, target) { pose = it }
        }
    }
}

private fun photoSaveStatus(saving: Saving): Pair<String, Tone>? = when (saving) {
    Saving.FAILED -> "Chưa lưu được ảnh. Hãy thử lại." to Tone.ERROR
    Saving.SAVED -> "Đã lưu ảnh." to Tone.SUCCESS
    Saving.CANCELLED -> "Đã hủy lưu ảnh." to Tone.NORMAL
    Saving.WRITING -> "Đang lưu ảnh…" to Tone.NORMAL
    Saving.NONE -> null
}

@Composable
private fun PhotoEmptyState(failed: Boolean, modifier: Modifier) {
    Box(modifier.testTag(if (failed) "photo-load-error" else "photo-loading")
        .verticalScroll(rememberScrollState()).padding(12.dp), contentAlignment = Alignment.Center) {
        if (failed) StatusText("Chưa mở được ảnh. Chọn Đóng ảnh để quay lại.", Tone.ERROR)
        else StatusText("Đang mở ảnh…", Tone.NORMAL, live = false, working = true)
    }
}

@Composable
private fun InteractivePhotoCanvas(
    image: android.graphics.Bitmap,
    session: Workspace,
    exploring: Boolean,
    viewport: PhotoViewport,
    controls: PhotoControls,
    target: FirstUse.Target?,
    onPoseChange: (PhotoPose) -> Unit,
    onBoundsChanged: (IntSize) -> Unit,
    modifier: Modifier,
) {
    BoxWithConstraints(modifier.clip(RoundedCornerShape(20.dp))
        .background(Color(0xFF0B1B31)).onSizeChanged(onBoundsChanged)) {
        val position = controls.position
        val saveStatus = photoSaveStatus(session.saving)
        val actions = controls.available(target)
        val currentPose by rememberUpdatedState(position)
        val locked = target != null && target != FirstUse.Target.PHOTO_ZOOM && target != FirstUse.Target.PHOTO_RESET
        val gestures = if (exploring || locked) Modifier else Modifier
            .pointerInput(viewport) {
                detectTransformGestures { centroid, delta, factor, _ ->
                    val live = currentPose
                    onPoseChange(viewport.move(live, live.scale * factor, delta.x, delta.y, centroid.x, centroid.y))
                }
            }.pointerInput(viewport) {
                detectTapGestures(onDoubleTap = { tap ->
                    val live = currentPose
                    onPoseChange(viewport.move(live, if (live.scale > 1f) 1f else 2f, pivotX = tap.x, pivotY = tap.y))
                })
            }
        Box(Modifier.fillMaxSize().testTag("photo-viewport").semantics {
            contentDescription = if (session.previousResult) "Ảnh trước" else "Ảnh đã chụp"
            stateDescription = "${(position.scale * 100).roundToInt()} phần trăm"
            customActions = actions.map { command ->
                CustomAccessibilityAction(command.spoken) { onPoseChange(command.next); true }
            }
        }.onPreviewKeyEvent { key ->
            if (locked || key.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val command = when (key.key) {
                Key.DirectionLeft -> controls.left
                Key.DirectionUp -> controls.up
                Key.DirectionDown -> controls.down
                Key.DirectionRight -> controls.right
                else -> return@onPreviewKeyEvent false
            }
            if (command !in actions) return@onPreviewKeyEvent false
            onPoseChange(command.next)
            true
        }.focusable().then(gestures)) {
            Image(image.asImageBitmap(), null,
                Modifier.fillMaxSize().testTag("rendered-photo").graphicsLayer {
                    scaleX = position.scale
                    scaleY = position.scale
                    translationX = position.x
                    translationY = position.y
                }, contentScale = ContentScale.Fit)
        }
        if (LocalCurrentTip.current?.tucked == true) {
            Box(Modifier.align(Alignment.TopStart).padding(9.dp)) { GuideBookmark() }
        }
        if (!locked && position.scale > 1f && maxWidth >= 211.dp && maxHeight >= 78.dp) {
            PhotoPanControls(controls, Modifier.align(Alignment.BottomCenter), onPoseChange)
        }
        if (saveStatus != null) {
            val toastAlign = if (position.scale > 1f) Alignment.TopCenter else Alignment.BottomCenter
            Box(Modifier.align(toastAlign).padding(8.dp).testTag("photo-save-status").panel(14.dp).padding(10.dp)) {
                StatusText(saveStatus.first, saveStatus.second, compact = true, working = session.saving == Saving.WRITING)
            }
        }
    }
}
