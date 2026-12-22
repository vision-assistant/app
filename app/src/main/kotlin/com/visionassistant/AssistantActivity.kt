package com.visionassistant

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.SystemRequest
import com.visionassistant.application.api.permitsInput
import com.visionassistant.infrastructure.android.storage.photo.GalleryDestination
import com.visionassistant.infrastructure.android.storage.photo.galleryName
import com.visionassistant.presentation.design.useDarkTheme
import com.visionassistant.presentation.input.WorkspaceInput
import com.visionassistant.presentation.input.preferredVolumeAdjustStream
import com.visionassistant.presentation.shell.AssistantApp
import com.visionassistant.presentation.workspace.preview.LocalViewfinderFocus
import com.visionassistant.presentation.workspace.preview.LocalViewfinderZoom
import kotlinx.coroutines.launch

abstract class AssistantActivity : ComponentActivity() {
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val input = WorkspaceInput(
        onHoldVolumeStep = { direction ->
            val manager = audio ?: return@WorkspaceInput false
            manager.adjustSuggestedStreamVolume(
                direction,
                preferredVolumeAdjustStream(manager, accessibility?.isTouchExplorationEnabled == true),
                AudioManager.FLAG_SHOW_UI,
            )
            true
        },
    )
    private var touching = false
    private val model by viewModels<AssistantModel>()
    private val controller get() = model.controller
    private val asked by lazy { getSharedPreferences("permission_requests", MODE_PRIVATE) }
    private var pendingPermission: Pair<String, Boolean>? = null
    private val accessibility by lazy { getSystemService(AccessibilityManager::class.java) }
    private val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
        input.reset()
        audio?.let { volumeControlStream = preferredVolumeAdjustStream(it, enabled) }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) controller.foreground(deviceAccess())
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                input.reset()
                controller.background()
            }
        }
    }
    private val choosePhoto = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        model.finishPhotoPicker(uri)
    }
    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingPermission
        pendingPermission = null
        if (pending != null) {
            val (key, hadRationaleBefore) = pending
            if (granted) {
                asked.edit { remove(key) }
            } else if (hadRationaleBefore && !shouldShowRequestPermissionRationale(key)) {
                asked.edit { putBoolean(key, true) }
            }
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.foreground(deviceAccess())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val stream = audio?.let {
            preferredVolumeAdjustStream(it, accessibility?.isTouchExplorationEnabled == true)
        } ?: AudioManager.STREAM_MUSIC
        volumeControlStream = stream
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                controller.systemRequests.collect(::applyRequest)
            }
        }
        setContent {
            val view by controller.state.collectAsStateWithLifecycle()
            val dark = useDarkTheme(view)
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val keepAwake = view.keepAwake
            DisposableEffect(keepAwake) {
                if (keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                onDispose { if (keepAwake) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
            CompositionLocalProvider(
                LocalViewfinderFocus provides model.preview.pointFocus,
                LocalViewfinderZoom provides model.preview.zoom,
            ) {
                WithPhotoDecoder(controller.photos) {
                    AssistantApp(view, ::activate) { modifier ->
                        val id = view.session?.bindGeneration
                        if (id != null) key(id) {
                            AndroidView(
                                factory = { context ->
                                    model.preview.createPreviewView(context, this@AssistantActivity) { ok ->
                                        controller.send(Action.CameraState(id, if (ok) Feed.READY else Feed.FAILED))
                                    }
                                },
                                modifier = modifier,
                                onRelease = model.preview::detach,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun activate(action: Action) {
        if (!controller.state.value.permitsInput(action)) return
        input.activate(action, SystemClock.uptimeMillis(), controller::send)
    }

    // Standard Activity callbacks run only after the focused view has declined the key.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        handleKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        handleKey(event) || super.onKeyUp(keyCode, event)

    private fun handleKey(event: KeyEvent): Boolean {
        val available = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && hasWindowFocus() &&
            !touching && accessibility?.isTouchExplorationEnabled != true
        return input.key(event, available, { controller.state.value }, controller::send)
    }

    // Never interpret a touch as an app command here. Leave pinch, exploration and click to Compose.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { touching = true; input.cancelPress() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) {
            touching = false
            input.reset()
        }
        super.onWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        touching = false
        input.reset()
        super.onPause()
    }

    private fun applyRequest(request: SystemRequest) {
        when (request) {
            SystemRequest.Exit -> finish()
            is SystemRequest.SavePhoto -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    model.writePhoto(request, GalleryDestination(contentResolver))
                } else if (model.startPhotoPicker(request)) {
                    try {
                        choosePhoto.launch(galleryName())
                    } catch (_: ActivityNotFoundException) {
                        model.finishPhotoPicker(null, failed = true)
                    } catch (_: SecurityException) {
                        model.finishPhotoPicker(null, failed = true)
                    }
                }
            }
            SystemRequest.AppSettings -> {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                } catch (_: ActivityNotFoundException) {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (_: ActivityNotFoundException) {
                        controller.settingsUnavailable()
                    } catch (_: SecurityException) {
                        controller.settingsUnavailable()
                    }
                } catch (_: SecurityException) {
                    controller.settingsUnavailable()
                }
            }
            is SystemRequest.Request -> {
                val key = if (request.sensor == Sensor.MIC) Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA
                pendingPermission = key to shouldShowRequestPermissionRationale(key)
                askPermission.launch(key)
            }
        }
    }

    private fun deviceAccess(): DeviceAccess {
        fun access(feature: String, permission: String) = when {
            !packageManager.hasSystemFeature(feature) -> Access.UNAVAILABLE
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED -> Access.GRANTED
            asked.getBoolean(permission, false) && !shouldShowRequestPermissionRationale(permission) -> Access.BLOCKED
            else -> Access.REQUEST
        }
        return DeviceAccess(
            camera = access(PackageManager.FEATURE_CAMERA, Manifest.permission.CAMERA),
            mic = access(PackageManager.FEATURE_MICROPHONE, Manifest.permission.RECORD_AUDIO),
            touchExploration = accessibility?.isTouchExplorationEnabled == true,
        )
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        accessibility?.addTouchExplorationStateChangeListener(listener)
    }

    override fun onResume() {
        super.onResume()
        controller.foreground(deviceAccess())
    }

    override fun onStop() {
        accessibility?.removeTouchExplorationStateChangeListener(listener)
        runCatching { unregisterReceiver(screenOff) }
        controller.background(isChangingConfigurations, documentPicker = model.pickingPhoto)
        super.onStop()
    }
}
