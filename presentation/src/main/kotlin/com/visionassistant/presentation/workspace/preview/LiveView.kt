package com.visionassistant.presentation.workspace.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.ViewfinderZoom
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.guideKey
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.TorchGlyph
import com.visionassistant.presentation.design.WorkPulse
import com.visionassistant.presentation.design.cameraPixels
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.LocalCurrentTip
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor

@Composable
internal fun LightSwitch(state: AssistantState, session: Workspace, send: (Action) -> Unit, modifier: Modifier) {
    val lit = state.light == CameraLight.ON
    Box(modifier.size(CameraToolLayout.lightSide)
        .guideRow(GuideRow.LAMP).hintAnchor(FirstUse.Target.LAMP).testTag("rear-light").semantics {
            contentDescription = "Đèn trợ sáng"
            stateDescription = when {
                session.lightBusy -> "Đang chuyển"
                lit -> "Đã bật"
                else -> "Đã tắt"
            }
        }.toggleable(value = lit, interactionSource = remember { MutableInteractionSource() },
            indication = null, enabled = state.canChangeLight, role = Role.Switch) {
            send(Action.ChangeLight(session.bindGeneration, it))
        }, contentAlignment = Alignment.Center) {
        TorchGlyph(lit)
    }
}

@Composable
internal fun LiveView(
    state: AssistantState,
    session: Workspace,
    modifier: Modifier,
    camera: @Composable (Modifier) -> Unit,
    zoom: ViewfinderZoom? = null,
) {
    val colors = palette
    val fill = colors.viewfinderFill
    val status = Instructions.cameraStatus(session, state.settings.access.camera)
    Box(modifier.clip(RoundedCornerShape(22.dp)).background(fill).testTag("viewfinder"),
        contentAlignment = Alignment.Center) {
        if (state.previewWanted && session.feed != Feed.FAILED) {
            camera(Modifier.fillMaxSize().cameraPixels().clearAndSetSemantics {})
        }
        if (status.isBlank()) {
            ViewfinderOverlay(session.search.guidance, state.lightAvailable)
            ViewfinderMetering(state, zoom) { focusActions ->
                if (!session.following && !session.busy) {
                    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                        .padding(end = if (state.lightAvailable) 68.dp else 0.dp)
                        .height(48.dp).then(focusActions)
                        .then(if (zoom == null) Modifier.hintAnchor(FirstUse.Target.OPTICS) else Modifier)
                        .semantics {
                            contentDescription = "Camera sẵn sàng"
                            val idleBlank = session.notice.isBlank() && session.output.isBlank() &&
                                !session.hasPhoto && session.feed == Feed.READY
                            if ((state.guideKey == null || !state.settings.preferences.showGuides) && idleBlank) {
                                liveRegion = LiveRegionMode.Polite
                            }
                        })
                }
            }
        } else {
            val access = state.settings.access.camera
            val guide = LocalCurrentTip.current
            val guideSpeaks = guide != null && !guide.tucked && guide.tip.automaticNarration
            val ink = when {
                access == Access.UNAVAILABLE -> colors.viewfinderErrorInk
                access != Access.GRANTED -> colors.viewfinderWarningInk
                session.feed == Feed.FAILED -> colors.viewfinderErrorInk
                session.search.finderStopped -> when (session.noticeTone) {
                    Tone.ERROR -> colors.viewfinderErrorInk
                    Tone.WARNING -> colors.viewfinderWarningInk
                    Tone.NORMAL, Tone.SUCCESS -> colors.viewfinderOkInk
                }
                else -> colors.viewfinderOkInk
            }
            Column(
                Modifier.fillMaxSize().background(fill).padding(12.dp).verticalScroll(rememberScrollState())
                    .semantics { if (!guideSpeaks) liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Glyph(R.drawable.ic_cam, tint = ink, size = 32.dp)
                Spacer(Modifier.height(10.dp))
                Label(status.removeSuffix("."), size = 18, color = ink, align = TextAlign.Center)
                if (session.feed == Feed.OPENING && access == Access.GRANTED && !session.search.finderStopped) {
                    Spacer(Modifier.height(14.dp))
                    WorkPulse(Modifier.widthIn(max = 180.dp).fillMaxWidth(.6f), ink, track = true)
                }
            }
        }
    }
}

@Composable
private fun ViewfinderOverlay(update: com.visionassistant.domain.finder.GuidanceUpdate?, lamp: Boolean) {
    val latestUpdate by rememberUpdatedState(update)
    val colors = palette
    val boxInk = colors.feature.darkInk
    Spacer(
        Modifier.fillMaxSize().drawWithCache {
            val left = minOf(7.dp.toPx(), size.minDimension * .04f)
            val right = size.width - left
            val bottom = size.height - left
            val arm = minOf(32.dp.toPx(), size.minDimension * .15f)
            val radius = arm * .45f
            val path = Path()
            for (x in listOf(left, right)) for (y in listOf(left, bottom)) {
                if (y == left && lamp && x == right) continue
                val dx = if (x == left) 1f else -1f
                val dy = if (y == left) 1f else -1f
                path.moveTo(x, y + dy * arm)
                path.lineTo(x, y + dy * radius)
                path.quadraticTo(x, y, x + dx * radius, y)
                path.lineTo(x + dx * arm, y)
            }
            val cornerOuter = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
            val cornerInner = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round)
            val cornerOuterColor = Color.Black.copy(alpha = .63f)
            val otherOuter = Stroke(3.dp.toPx())
            val otherOuterColor = Color.Black.copy(alpha = .58f)
            val dashed = Stroke(
                2.dp.toPx(),
                pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                    floatArrayOf(7.dp.toPx(), 5.dp.toPx()),
                ),
            )
            val corners = CornerRadius(11.dp.toPx())
            val bestOuter = Stroke(6.dp.toPx())
            val bestInner = Stroke(3.dp.toPx())
            onDrawBehind {
                drawPath(path, cornerOuterColor, style = cornerOuter)
                drawPath(path, Color.White, style = cornerInner)
                val current = latestUpdate
                val selected = current?.bestBoxNorm
                // Project both selected and secondary detections onto the exact fitted image.
                // Clear all boxes together as soon as the selected object is lost.
                if (selected != null) {
                    val image = fittedFrame(size, current.frameWidthPx, current.frameHeightPx)
                    current.visibleBoxes.forEach { item ->
                        val other = item.boxNorm
                        if (other != selected && other.width > 0f && other.height > 0f) {
                            val rect = image.project(other)
                            drawRect(otherOuterColor, rect.topLeft, rect.size, style = otherOuter)
                            drawRect(Color.White, rect.topLeft, rect.size, style = dashed)
                        }
                    }
                    val best = image.project(selected)
                    drawRoundRect(Color.White, best.topLeft, best.size, corners, style = bestOuter)
                    drawRoundRect(boxInk, best.topLeft, best.size, corners, style = bestInner)
                }
            }
        }
    )
}
