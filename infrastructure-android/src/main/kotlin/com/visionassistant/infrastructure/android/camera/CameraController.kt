package com.visionassistant.infrastructure.android.camera

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.View
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal class CameraController(
    private val context: Context,
    private val postureMonitor: PostureMonitor,
    private val qualityEvaluator: FrameQualityEvaluator = FrameQualityEvaluator(),
    private val timingPolicy: SessionTimingPolicy = SessionTimingPolicy(),
) : FrameSource, CameraPreviewBinder {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = ContextCompat.getMainExecutor(context)
    private val delivery = FrameDelivery()
    private val defaults = VisionGatePolicy()
    override val pointFocus = CameraPointFocus(TimeUnit.SECONDS.toMillis(defaults.focusAutoCancelSec.coerceAtLeast(1L)))
    override val zoom = CameraZoom(timingPolicy.zoomConfirmTimeoutMs) {
        pointFocus.resumeAuto()
        delivery.discardFraming()
    }
    override val framingRevision = zoom.revision
    private val reader = YuvFrameReader(postureMonitor, defaults)
    @Volatile private var active: Binding? = null
    private val torch = CameraTorch(timingPolicy.torchConfirmTimeoutMs)
    private val dim = MutableStateFlow(false)
    override val dimPreview = dim.asStateFlow()

    override val hasRearCamera get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA)
    override val torchState = torch.state

    override fun createPreviewView(
        context: Context, lifecycleOwner: LifecycleOwner, onFrameStatus: (Boolean) -> Unit,
    ): View {
        release()
        val view = PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            // Keep the common sensor field intact. Analysis receives the corresponding ViewPort.FIT crop.
            scaleType = PreviewView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        active = Binding(view, lifecycleOwner, onFrameStatus).also { binding ->
            view.addOnLayoutChangeListener(binding)
            lifecycleOwner.lifecycle.addObserver(binding)
        }
        return view
    }

    override fun detach(view: View) {
        if (view === active?.view) release()
    }

    override fun release() {
        active?.stop()
        active = null
        delivery.close()
    }

    fun shutdown() {
        release()
        executor.shutdown()
    }

    override suspend fun setTorch(enabled: Boolean): Boolean = withContext(Dispatchers.Main.immediate) {
        if (active?.started != true) return@withContext false
        torch.set(enabled)
    }

    override fun turnOffTorch() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) torch.extinguish()
        else torch.scheduleOff(main)
    }

    override suspend fun refocusCenter(): Boolean = active?.triggerCenterFocus(defaults) == true

    override suspend fun captureBestFrame(policy: VisionGatePolicy) = captureWithGate(policy, false)

    override suspend fun captureWithGate(policy: VisionGatePolicy, strictGlare: Boolean): FrameBuffer? {
        val version = zoom.awaitSettled()
        awaitStabilized(policy)
        if (!zoom.acceptsFrame(version)) return null
        val frame = delivery.capture(policy) { evaluateQuality(it, policy, strictGlare) } ?: return null
        if (zoom.acceptsFrame(version)) return frame
        frame.closeZeroFill()
        return null
    }

    private suspend fun awaitStabilized(policy: VisionGatePolicy) {
        val binding = active ?: return
        CameraFocusBurstHelper.awaitStabilized(
            hasBoundCamera = binding.camera != null,
            boundAtMs = binding.boundAtMs,
            latestAfState = { binding.latestAfState },
            latestAeState = { binding.latestAeState },
            triggerCenterFocus = { binding.triggerCenterFocus(policy) },
            isStillActive = { binding === active },
            nowMsProvider = { SystemClock.elapsedRealtime() },
            policy = policy,
        )
    }

    override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> =
        openPacedStream { (1_000f / targetHz.coerceIn(timingPolicy.finderHzMin, timingPolicy.finderHzMax)).toLong() }

    override fun openPacedStream(intervalMs: () -> Long) = delivery.stream(intervalMs)
    override fun finderRotation() = postureMonitor.rotation

    override fun samplePosture(policy: VisionGatePolicy) = postureMonitor.sampleSnapshot(policy)

    override fun evaluateQuality(frame: FrameBuffer, policy: VisionGatePolicy, strictGlare: Boolean): IqaReport =
        qualityEvaluator.evaluate(frame, policy, strictGlare, hasFlashUnit, measuredWith = defaults)

    private inner class Binding(
        val view: PreviewView,
        private val owner: LifecycleOwner,
        private val publish: (Boolean) -> Unit,
    ) : DefaultLifecycleObserver, View.OnLayoutChangeListener {
        private var provider: ProcessCameraProvider? = null
        private var useCases: CameraUseCases? = null
        val started: Boolean get() = owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        var camera: Camera? = null
            private set
        @Volatile var boundAtMs: Long = 0L
            private set
        @Volatile var latestAfState: Int? = null
            private set
        @Volatile var latestAeState: Int? = null
            private set
        private var boundWidth: Int = 0
        private var boundHeight: Int = 0
        @Volatile private var epoch = 0L
        @Volatile private var sensorSharesClock = false
        private val ready = AtomicBoolean(false)
        private val expired = Runnable { if (!ready.get() && this === active) publish(false) }

        override fun onStart(owner: LifecycleOwner) {
            postureMonitor.start()
            camera?.let { zoom.attach(owner.lifecycleScope, CameraXZoom(it, owner, main)) }
        }
        override fun onStop(owner: LifecycleOwner) {
            zoom.detach()
            pointFocus.resumeAuto()
            torch.extinguish()
            postureMonitor.stop()
        }
        override fun onDestroy(owner: LifecycleOwner) {
            detach(view)
        }

        override fun onLayoutChange(
            target: View, left: Int, top: Int, right: Int, bottom: Int,
            oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
        ) {
            val newW = right - left
            val newH = bottom - top
            if (newW <= 0 || newH <= 0 || this !== active) return
            if (newW == oldRight - oldLeft && newH == oldBottom - oldTop) return
            if (camera != null && boundWidth > 0 && boundHeight > 0) {
                val sameOrientation = (newW >= newH) == (boundWidth >= boundHeight)
                val prevAspect = boundWidth.toFloat() / boundHeight.toFloat()
                val nextAspect = newW.toFloat() / newH.toFloat()
                val aspectDelta = kotlin.math.abs(nextAspect - prevAspect) / prevAspect.coerceAtLeast(0.01f)
                if (sameOrientation && aspectDelta <= defaults.rebindAspectRatioTolerance) {
                    return
                }
            }
            zoom.detach()
            pointFocus.detach()
            torch.detach()
            val id = ++epoch
            ready.set(false)
            view.removeCallbacks(expired)
            view.postDelayed(expired, timingPolicy.cameraStartDeadlineMs)
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                if (id != epoch || this !== active) return@addListener
                try {
                    val current = future.get()
                    if (!current.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        publish(false)
                        return@addListener
                    }
                    configure(current, id)
                } catch (_: Exception) {
                    publish(false)
                }
            }, main)
        }

        private fun configure(current: ProcessCameraProvider, id: Long) {
            val viewport = view.viewPort ?: run { publish(false); return }
            unbind()
            provider = current
            boundWidth = view.width
            boundHeight = view.height
            boundAtMs = SystemClock.elapsedRealtime()
            latestAfState = null
            latestAeState = null
            val streams = CameraUseCases(view, viewport, defaults) { focus, exposure ->
                if (this === active && epoch == id) {
                    latestAfState = focus
                    latestAeState = exposure
                }
            }
            useCases = streams
            val selected = current.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, streams.group)
            camera = selected
            if (started) zoom.attach(owner.lifecycleScope, CameraXZoom(selected, owner, main))
            val metering = CameraXMetering(selected, view, main)
            if (metering.supportsTouchFocus()) pointFocus.attach(owner.lifecycleScope, metering)
            if (selected.cameraInfo.hasFlashUnit()) torch.attach(CameraXTorch(selected, owner, main))
            sensorSharesClock = streams.readsRealtimeTimestamp(selected)
            attachAnalyzer(streams.analysis, id)
        }

        private fun attachAnalyzer(read: ImageAnalysis, id: Long) {
            val meter = PreviewLuminance(defaults)
            read.setAnalyzer(executor) { proxy ->
                try {
                    val framing = zoom.revision.value
                    if (epoch != id || !zoom.acceptsFrame(framing)) return@setAnalyzer
                    val time = YuvFrameReader.timestamp(proxy.imageInfo.timestamp,
                        SystemClock.elapsedRealtime(), sensorSharesClock)
                    if (ready.compareAndSet(false, true)) notify(id, NativeRuntime.isLoaded)
                    if (meter.due(time)) {
                        // Missing metering data must not close an otherwise usable preview.
                        val changed = runCatching {
                            val crop = proxy.cropRect
                            val y = proxy.planes.firstOrNull() ?: return@runCatching null
                            meter.sample(time, y.buffer, y.rowStride, y.pixelStride,
                                crop.left, crop.top, crop.width(), crop.height())
                        }.getOrNull()
                        if (changed != null) main.execute {
                            if (this === active && id == epoch && zoom.acceptsFrame(framing)) dim.value = changed
                        }
                    }
                    delivery.onFrame(time) {
                        val frame = reader.read(proxy, time)
                        when {
                            frame == null -> { notify(id, false); null }
                            id != epoch || !zoom.acceptsFrame(framing) -> { frame.closeZeroFill(); null }
                            else -> frame
                        }
                    }
                } catch (_: Exception) {
                    notify(id, false)
                } catch (_: LinkageError) {
                    notify(id, false)
                } finally {
                    proxy.close()
                }
            }
        }

        private fun notify(id: Long, available: Boolean) {
            main.execute {
                if (id == epoch && this === active) {
                    view.removeCallbacks(expired)
                    publish(available)
                }
            }
        }

        suspend fun triggerCenterFocus(policy: VisionGatePolicy): Boolean = withContext(Dispatchers.Main.immediate) {
            val bound = camera ?: return@withContext false
            if (this@Binding !== active || !ready.get() || pointFocus.ownsMetering) return@withContext false
            CameraXMetering.center(bound, policy.focusAutoCancelSec)
        }

        private fun unbind() {
            zoom.detach()
            pointFocus.detach()
            torch.detach()
            if (this === active) dim.value = false
            useCases?.unbind(provider)
            useCases = null
            provider = null
            camera = null
            boundWidth = 0
            boundHeight = 0
        }

        fun stop() {
            epoch++
            view.removeCallbacks(expired)
            view.removeOnLayoutChangeListener(this)
            owner.lifecycle.removeObserver(this)
            postureMonitor.stop()
            unbind()
        }
    }
}
