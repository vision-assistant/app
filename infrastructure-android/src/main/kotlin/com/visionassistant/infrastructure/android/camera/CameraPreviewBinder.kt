package com.visionassistant.infrastructure.android.camera

import android.content.Context
import android.view.View
import androidx.lifecycle.LifecycleOwner
import com.visionassistant.application.api.ViewfinderFocus
import com.visionassistant.application.api.ViewfinderZoom

interface CameraPreviewBinder {
    val pointFocus: ViewfinderFocus
    val zoom: ViewfinderZoom
    fun createPreviewView(context: Context, lifecycleOwner: LifecycleOwner, onFrameStatus: (Boolean) -> Unit): View
    fun detach(view: View)
}
