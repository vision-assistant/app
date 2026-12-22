package com.visionassistant.presentation.workspace.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.ViewfinderZoom
import com.visionassistant.application.api.ZoomLevel
import com.visionassistant.application.api.FirstUse
import com.visionassistant.presentation.guidance.hintAnchor
import com.visionassistant.presentation.design.type
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

val LocalViewfinderZoom = staticCompositionLocalOf<ViewfinderZoom?> { null }

/** Keep changes at pinch frequency local to the button, not the viewfinder layout. */
@Composable
internal fun supportedZoom(state: AssistantState): ViewfinderZoom? {
    val control = LocalViewfinderZoom.current ?: return null
    if (!state.previewWanted) return null
    val level = control.level.collectAsStateWithLifecycle()
    val capable by remember(level) {
        derivedStateOf(structuralEqualityPolicy()) { level.value != null }
    }
    return control.takeIf { capable }
}

@Composable
internal fun ZoomButton(control: ViewfinderZoom, modifier: Modifier) {
    val value by control.level.collectAsStateWithLifecycle()
    val level = value ?: return
    val format = remember { DecimalFormat("0.#", DecimalFormatSymbols.getInstance(Locale.forLanguageTag("vi"))) }
    val number = format.format(level.ratio)
    val indicator = RoundedCornerShape(50)
    val zoomIn = { control.setRatio(level.increase()) }
    val zoomOut = { control.setRatio(level.decrease()) }
    val actions = buildList {
        if (level.ratio < level.maximum) add(CustomAccessibilityAction("Phóng to", zoomIn))
        if (level.ratio > level.minimum) add(CustomAccessibilityAction("Thu nhỏ", zoomOut))
    }
    val density = LocalDensity.current
    val zoomWidth = CameraToolLayout.zoomWidthFor(density.fontScale)
    Box(modifier.size(zoomWidth, CameraToolLayout.zoomHeight).testTag("live-zoom")
        .hintAnchor(FirstUse.Target.OPTICS, corner = CameraToolLayout.zoomHeight / 2)
        .clip(indicator)
        .onKeyEvent {
            when {
                it.type != KeyEventType.KeyDown -> false
                it.key == Key.DirectionUp -> zoomIn()
                it.key == Key.DirectionDown -> zoomOut()
                else -> false
            }
        }
        .semantics {
            contentDescription = "Thu phóng camera"
            stateDescription = "$number lần"
            customActions = actions
        }
        .clickable(role = Role.Button, onClickLabel = "Đặt lại 1 lần") {
            control.setRatio(ZoomLevel.NORMAL)
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.sizeIn(minWidth = 48.dp, maxWidth = zoomWidth).height(34.dp).clip(indicator).background(Color(0xEE0D233F))
            .border(1.dp, Color.White.copy(alpha = .64f), indicator).padding(horizontal = 5.dp),
            contentAlignment = Alignment.Center) {
            BasicText("$number×", Modifier.clearAndSetSemantics {},
                style = type(17, FontWeight.Bold, Color.White), maxLines = 1, softWrap = false,
                autoSize = TextAutoSize.StepBased(minFontSize = with(density) { 14.dp.toSp() },
                    maxFontSize = 17.sp, stepSize = .5.sp))
        }
    }
}

/** A second finger disqualifies point focus. A stationary pair must not change magnification. */
internal suspend fun PointerInputScope.pinchCamera(zoom: ViewfinderZoom) = awaitEachGesture {
    val first = awaitFirstDown(requireUnconsumed = false)
    var initialSpan = 0f
    var initialRatio = ZoomLevel.NORMAL
    var pinching = false
    while (true) {
        val changes = awaitPointerEvent().changes
        if (changes.size > 2 || changes.any { !it.pressed }) break
        if (changes.size != 2 || changes.none { it.id == first.id }) continue
        val span = (changes[0].position - changes[1].position).getDistance()
        if (span <= 0f) continue
        if (initialSpan == 0f) {
            initialSpan = span
            initialRatio = zoom.level.value?.ratio ?: break
        }
        if (!pinching && abs(span - initialSpan) <= viewConfiguration.touchSlop) continue
        pinching = true
        changes.forEach { it.consume() }
        zoom.setRatio(initialRatio * (span / initialSpan))
    }
}
