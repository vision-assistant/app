package com.visionassistant.presentation.workspace.preview

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FocusState
import com.visionassistant.application.api.FocusState.Phase
import com.visionassistant.application.api.ViewfinderFocus
import com.visionassistant.application.api.ViewfinderZoom
import com.visionassistant.application.api.canAimCamera

val LocalViewfinderFocus = staticCompositionLocalOf<ViewfinderFocus?> { null }

/** Only the uncovered preview receives pointer input. Touch exploration keeps the existing camera landmark. */
@Composable
internal fun ViewfinderMetering(state: AssistantState, zoom: ViewfinderZoom?, status: @Composable (Modifier) -> Unit) {
    val focus = LocalViewfinderFocus.current
    val metering = focus?.state?.collectAsStateWithLifecycle()?.value ?: FocusState.Unavailable
    if (!state.canAimCamera || (metering == FocusState.Unavailable && zoom == null)) {
        status(Modifier)
        return
    }
    val phase = (metering as? FocusState.Point)?.phase
    val binding = state.session?.bindGeneration
    var gesture = Modifier.fillMaxSize().testTag("focus-surface")
    if (!state.settings.access.touchExploration) {
        if (focus != null && metering != FocusState.Unavailable) {
            gesture = gesture.pointerInput(focus, binding) { meterSingleFinger(focus) }
        }
        if (zoom != null) gesture = gesture.pointerInput(zoom, binding) { pinchCamera(zoom) }
    }
    Box(gesture) {
        (metering as? FocusState.Point)?.let { FocusReticle(it) }
    }
    if (focus == null || metering == FocusState.Unavailable) {
        status(Modifier)
        return
    }
    status(Modifier.semantics {
        when (phase) {
            Phase.LOCKED -> stateDescription = "Đã khóa nét"
            Phase.FOCUSED -> stateDescription = "Đã lấy nét"
            Phase.MISSED -> stateDescription = "Chưa lấy nét được"
            else -> Unit
        }
        customActions = if (phase == Phase.LOCKED) {
            listOf(CustomAccessibilityAction("Bỏ khóa nét") { focus.resumeAuto(); true })
        } else listOf(
            CustomAccessibilityAction("Lấy nét ở giữa") { focus.aim(.5f, .5f, lock = false) },
            CustomAccessibilityAction("Khóa nét ở giữa") { focus.aim(.5f, .5f, lock = true) },
        )
    })
}

private suspend fun PointerInputScope.meterSingleFinger(focus: ViewfinderFocus) = awaitEachGesture {
    val down = awaitFirstDown()
    val origin = down.position
    down.consume()
    val tapped = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var finger = down
        while (finger.pressed) {
            finger = awaitPointerEvent().changes.singleOrNull() ?: return@withTimeoutOrNull false
            if (finger.id != down.id || finger.isConsumed ||
                (finger.position - origin).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
        }
        finger.consume()
        true
    }
    if (tapped != false && size.width > 0 && size.height > 0) {
        focus.aim(origin.x / size.width, origin.y / size.height, lock = tapped == null)
    }
}
