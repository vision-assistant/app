package com.visionassistant.presentation.workspace.photo

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.presentation.R
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.WorkPulse
import com.visionassistant.presentation.design.cameraPixels
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.guidance.GuideRow
import com.visionassistant.presentation.guidance.guideRow
import com.visionassistant.presentation.guidance.hintAnchor
import com.visionassistant.presentation.workspace.preview.ViewfinderPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Decode on a worker. The returned mutable bitmap is exclusively owned by this composition. */
val LocalPhotoDecoder = staticCompositionLocalOf<suspend (PhotoId) -> Bitmap?> {
    { error("Provide the photo decoder at the Android host boundary") }
}

internal sealed interface PhotoState {
    data object Loading : PhotoState
    data object Failed : PhotoState
    data class Ready(val bitmap: Bitmap) : PhotoState
}

@Composable
internal fun rememberPhoto(photoId: PhotoId): PhotoState {
    val decode = LocalPhotoDecoder.current
    return key(photoId, decode) {
        val photo by produceState<PhotoState>(PhotoState.Loading) {
            var owned: Bitmap? = null
            try {
                withContext(Dispatchers.Default) {
                    // Keep ownership inside the worker assignment even if the UI leaves during handoff.
                    owned = try {
                        decode(photoId)
                    } catch (_: OutOfMemoryError) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                }
                val bitmap = owned
                if (bitmap != null && photoId.isValid) {
                    value = PhotoState.Ready(bitmap)
                    awaitDispose { }
                } else value = PhotoState.Failed
            } finally {
                owned?.eraseColor(android.graphics.Color.TRANSPARENT)
                runCatching { owned?.recycle() }
            }
        }
        photo
    }
}

/** Share decoding feedback between the result and the conversation. */
@Composable
internal fun BoxWithConstraintsScope.CapturedPixels(photo: PhotoState?, plan: ViewfinderPlan) {
    when (photo) {
        is PhotoState.Ready -> {
            val bounds = if (plan.glassWidth < 1f && photo.bitmap.height > photo.bitmap.width) {
                // The photo was taken upright. Rotation should not hide it behind the panel.
                Modifier.align(Alignment.CenterEnd).fillMaxWidth(1f - plan.glassWidth).fillMaxHeight()
            } else Modifier.fillMaxSize()
            Image(photo.bitmap.asImageBitmap(), null, bounds.cameraPixels().testTag("rendered-photo"), contentScale = ContentScale.Fit)
        }
        PhotoState.Loading -> WorkPulse(Modifier.align(Alignment.Center), Color.White)
        PhotoState.Failed -> Glyph(R.drawable.ic_alert,
            Modifier.align(Alignment.TopCenter).padding(top = 18.dp)
                .semantics { contentDescription = "Chưa mở được ảnh" }, Color.White)
        null -> Unit
    }
}

/** The same pixels the model consumed, never a fresh live frame behind the previous answer. */
@Composable
internal fun ResultPhoto(photo: PhotoState?, plan: ViewfinderPlan, send: (Action) -> Unit, enabled: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp))
        .background(Color(0xFF12253D)).testTag("result-image")) {
        CapturedPixels(photo, plan)
        if (enabled && (plan.glassWidth < 1f || maxHeight >= 182.dp)) PhotoButton(plan.glassWidth < 1f, plan.glassInset.dp, plan.compact, send)
    }
}

@Composable
internal fun BoxScope.PhotoButton(
    landscape: Boolean, inset: androidx.compose.ui.unit.Dp, compact: Boolean, send: (Action) -> Unit,
) {
    Row(Modifier.align(Alignment.TopEnd).padding(inset)
        .heightIn(min = 48.dp)
        .guideRow(GuideRow.PHOTO).hintAnchor(com.visionassistant.application.api.FirstUse.Target.PHOTO, corner = 14.dp)
        .clip(RoundedCornerShape(14.dp)).background(Color(0xEE0D233F))
        .semantics { contentDescription = "Xem toàn bộ ảnh" }
        .clickable(role = Role.Button) { send(Action.TogglePhoto) }
        .padding(horizontal = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(R.drawable.ic_expand, tint = Color.White, size = 22.dp)
        if (!compact && !largeText && !landscape) Label("Xem ảnh", Modifier.clearAndSetSemantics {}.padding(start = 8.dp),
            16, FontWeight.Bold, Color.White)
    }
}
