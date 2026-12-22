package com.visionassistant.presentation.guidance

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.currentGuide
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.presentation.design.TorchGlyph
import com.visionassistant.presentation.design.homeIsLinear
import com.visionassistant.presentation.design.palette
import kotlin.math.roundToInt

private const val TALKBACK_FEATURE_GUIDE_DELAY_MS = 380L

@Composable
private fun FocusRing(host: FocusedControl, target: Rect, lit: Boolean, phase: State<Float>?) {
    val colors = palette
    val lamp = host.tip.tip.target == Target.LAMP
    val corner = host.corner
    val dim = when {
        colors.dark -> Color(0xC1000308)
        colors.strong -> Color(0xBD17181B)
        else -> Color(0xB8151820)
    }
    if (lamp) {
        // Repaint just the original bolt over the dim layer. No cutout, disc or outline.
        Spacer(Modifier.fillMaxSize().background(dim))
        val bounds = with(LocalDensity.current) { target.size.toDpSize() }
        Box(Modifier.offset { IntOffset(target.left.roundToInt(), target.top.roundToInt()) }.size(bounds),
            contentAlignment = Alignment.Center) {
            TorchGlyph(lit)
        }
        return
    }
    Spacer(Modifier.fillMaxSize().drawWithCache {
        val path = Path().apply { addRoundRect(RoundRect(target, CornerRadius(corner.toPx()))) }
        val shade = Path.combine(PathOperation.Difference, Path().apply { addRect(Rect(Offset.Zero, size)) }, path)
        val trace = GuideTrace(path, 2.dp.toPx(), colors.strong, colors.text)
        onDrawBehind {
            drawPath(shade, dim)
            with(trace) { render(phase?.value ?: 0f) }
        }
    })
}

@Composable
internal fun GuideSurface(state: AssistantState, send: (Action) -> Unit, content: @Composable () -> Unit) {
    val guide = state.currentGuide
    val latestSend by rememberUpdatedState(send)
    // Panning, rotation and save completion may change the current target. Keep a
    // deliberately hidden card tucked for this photo until the viewer is closed.
    val active = state.session
    val bookmark: Any? = when {
        active?.zoomed == true -> active.photoId
        active?.following == true -> active.bindGeneration
        else -> guide?.address
    }
    val tucked = remember(bookmark) { mutableStateOf(false) }
    val host = remember(guide, tucked) {
        guide?.let { FocusedControl(it, tucked) { event -> latestSend(event) } }
    }
    var origin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { origin = it.boundsInRoot().topLeft }) {
        val localDensity = LocalDensity.current
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value
        // The home card follows the selected tile, including in TalkBack mode.
        // Only very short settings panes need a separate strip to keep their sliders reachable.
        val settings = state.page == Page.SETTINGS || state.page == Page.PERMISSIONS
        val reserve = if (settings && heightDp < 360f && host != null && !host.tucked &&
            state.foreground && state.prompt == null) {
            spokenMenuHeight(widthDp, heightDp, localDensity.fontScale)
        } else 0f
        CompositionLocalProvider(LocalCurrentTip provides host) {
            Box(Modifier.fillMaxSize().padding(bottom = reserve.dp)) { content() }
        }
        if (host == null || guide == null || !state.foreground || state.prompt != null) return@BoxWithConstraints
        val keyboard = WindowInsets.ime.getBottom(localDensity) > 0
        // The IME is temporary. Dismissing it must bring back the submit hint unless
        // the person deliberately hid the guide.
        if (keyboard) return@BoxWithConstraints
        val raw = host.target?.translate(-origin)
        val scaleDensity = localDensity.density
        val linear = homeIsLinear(maxWidth, localDensity.fontScale)
        val left = raw != null && raw.center.x < widthDp * scaleDensity / 2f
        // A clipped list item can briefly have a zero-size rectangle as the guide collapses.
        // Only the photo button uses its horizontal position in the spoken instructions.
        val namedLeft = guide.tip.target == Target.PHOTO && left
        LaunchedEffect(guide.address, raw != null, state.settings.access.touchExploration, namedLeft, guide.home && linear) {
            if (guide.automaticNarration && raw != null && !host.tucked) {
                if (state.settings.access.touchExploration && state.page == Page.FEATURE) {
                    kotlinx.coroutines.delay(TALKBACK_FEATURE_GUIDE_DELAY_MS)
                }
                send(Action.PresentHint(guide.address, linear, left))
            }
        }
        if (raw == null || host.tucked) return@BoxWithConstraints
        val visible = raw.width >= 44f * scaleDensity && raw.height >= 44f * scaleDensity
        if (!visible && reserve == 0f) return@BoxWithConstraints
        val field = host.field?.translate(-origin)?.takeIf { it.width > 0 && it.height > 0 }
        val bounds = field?.let { Rect(minOf(raw.left, it.left), minOf(raw.top, it.top),
            maxOf(raw.right, it.right), maxOf(raw.bottom, it.bottom)) } ?: raw
        val box = Rect(bounds.left / scaleDensity, bounds.top / scaleDensity, bounds.right / scaleDensity, bounds.bottom / scaleDensity)
        val panelWidth = minOf(394f, widthDp - 20f)
        fun local(rect: Rect?) = rect?.translate(-origin)?.let {
            Rect(it.left / scaleDensity, it.top / scaleDensity, it.right / scaleDensity, it.bottom / scaleDensity)
        }
        // At large font sizes the single-column menu needs the full area above a central row.
        // The top bar is already dimmed and locked. Reserving its height would cut the text in half.
        val header = if (guide.home && linear) 0f else local(host.header)?.bottom ?: 0f
        val dock = local(host.dock)?.top ?: heightDp
        val photo = local(host.photo)
        val panel = local(host.panel)
        val fold = local(host.fold)
        val lamp = local(host.lamp)
        val slot = panel?.let { photoGuidePlacement(widthDp, box, header, dock, it, photo, fold, lamp) }
        val proposal = slot ?: if (reserve > 0f) TipPlacement(TipSide.BOTTOM, (widthDp - panelWidth) / 2f,
            heightDp - reserve + 13f, panelWidth, reserve - 21f, 0f, 0f, false, true, left)
        else placeGuide(widthDp, heightDp, box,
            headerBottom = header, dockTop = dock, photoBottom = photo?.bottom ?: 0f,
            homeTile = guide.home, lamp = lamp,
        )
        val usable = if (state.page == Page.FEATURE) proposal.withReadingRoom(
            heightDp, header, dock, box, lamp, localDensity.fontScale, panel, photo, fold,
            keepHeading = state.settings.access.touchExploration,
            protectDock = guide.address.route == com.visionassistant.application.api.FirstUse.Route.FIRSTSHOT ||
                guide.address.route == com.visionassistant.application.api.FirstUse.Route.CAMERA,
        ) else proposal
        val place = usable.copy(anchorX = raw.center.x / scaleDensity - usable.x, anchorY = raw.center.y / scaleDensity - usable.y)
        if (place.width < 205f || place.room < 49f) return@BoxWithConstraints
        val phase = rememberGuidePhase(visible)
        if (visible) FocusRing(host, raw, state.light == CameraLight.ON, phase)
        val alignment = when {
            place.horizontal -> Alignment.Center
            place.side == TipSide.TOP -> Alignment.BottomCenter
            else -> Alignment.TopCenter
        }
        Box(Modifier.offset(place.x.dp, place.y.dp).width(place.width.dp).height(place.room.dp),
            contentAlignment = alignment) {
            CompositionLocalProvider(LocalGuidePhase provides phase) {
                GuideCard(
                    guide.copy(tip = guide.visibleTip(linear)), state, send, place,
                    guide.narration(linear, left, state.settings.access.touchExploration), host::tuck,
                )
            }
        }
    }
}
