package com.visionassistant

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.visionassistant.application.workspace.photo.PhotoReader
import com.visionassistant.infrastructure.android.storage.photo.decodePhoto
import com.visionassistant.presentation.workspace.photo.LocalPhotoDecoder

@Composable
internal fun WithPhotoDecoder(photos: PhotoReader, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalPhotoDecoder provides photos::decodePhoto, content = content)
}
