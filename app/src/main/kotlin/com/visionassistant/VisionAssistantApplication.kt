package com.visionassistant

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.visionassistant.application.api.SystemRequest
import com.visionassistant.application.bootstrap.AssistantController
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.infrastructure.android.DataGraph
import com.visionassistant.infrastructure.android.featureServices
import com.visionassistant.infrastructure.android.storage.assets.AssetPaths
import com.visionassistant.infrastructure.android.storage.photo.DocumentDestination
import com.visionassistant.infrastructure.android.storage.photo.PhotoDestination
import com.visionassistant.infrastructure.android.storage.photo.exportPhoto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VisionAssistantApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // NFR-SEC-03: Remove any stale ephemeral .bmp / .tmp files (or legacy symlinks) at startup.
        val ephemeralDir = java.io.File(cacheDir, AssetPaths.EPHEMERAL_DIR)
        ephemeralDir.listFiles()?.forEach { file ->
            val lower = file.name.lowercase(java.util.Locale.ROOT)
            if (lower.endsWith(".bmp") || lower.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    val services by lazy { DataGraph(this) }
}

class AssistantModel(application: Application) : AndroidViewModel(application) {
    private val data = (application as VisionAssistantApplication).services
    val preview get() = data.previewBinder
    val controller = AssistantController(viewModelScope, data.preferencesStore, data.modelProvisioner, data.modelSmoke) {
        data.featureServices()
    }

    init {
        viewModelScope.launch { data.memoryPressure.collect { controller.trimMemory() } }
    }

    // Activity recreation during Android 9's system picker must not start a second save.
    private var pendingExport: SystemRequest.SavePhoto? = null
    val pickingPhoto get() = pendingExport != null

    private fun canExport(request: SystemRequest.SavePhoto): Boolean {
        return controller.state.value.session?.accepts(request) == true
    }

    fun startPhotoPicker(request: SystemRequest.SavePhoto): Boolean {
        if (pendingExport != null || !canExport(request)) return false
        pendingExport = request
        return true
    }

    fun finishPhotoPicker(uri: Uri?, failed: Boolean = false) {
        val request = pendingExport ?: return
        pendingExport = null
        if (!canExport(request)) return
        if (uri == null) {
            controller.photoSaved(request, if (failed) Saving.FAILED else Saving.CANCELLED)
        } else {
            writePhoto(request, DocumentDestination(getApplication<Application>().contentResolver, uri))
        }
    }

    internal fun writePhoto(request: SystemRequest.SavePhoto, destination: PhotoDestination) {
        if (!canExport(request)) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { exportPhoto(controller.photos, request.photoId, destination) }
            controller.photoSaved(request, result)
        }
    }

    override fun onCleared() {
        pendingExport = null
        controller.dispose()
        super.onCleared()
    }
}
