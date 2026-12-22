package com.visionassistant.infrastructure.android.camera

import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.IqaReport
import com.visionassistant.domain.vision.VisionGatePolicy
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull

/** A lease lasts for one capture burst or tracking request. No cached frame can be re-sequenced. */
internal class FrameDelivery {
    internal class Request(val minimumIntervalMs: () -> Long) {
        // Receiving can be dispatched later, even after the element has left the conflated channel.
        class Sample(val frame: FrameBuffer, val framing: Long)
        val incoming = Channel<Sample>(Channel.CONFLATED, onUndeliveredElement = { it.frame.closeZeroFill() })
        private var lastAttempt = -1L
        @Volatile var framing = 0L
            private set
        fun discardFraming() {
            val pending = synchronized(this) {
                framing++
                lastAttempt = -1L
                incoming.tryReceive().getOrNull()
            }
            pending?.frame?.closeZeroFill()
        }

        @Synchronized fun claim(at: Long): Boolean {
            if (lastAttempt >= 0L && at - lastAttempt < minimumIntervalMs()) return false
            lastAttempt = at
            return true
        }
    }

    private val current = AtomicReference<Request?>(null)

    internal fun begin(interval: () -> Long): Request {
        val request = Request(interval)
        current.getAndSet(request)?.incoming?.cancel()
        return request
    }

    internal fun finish(request: Request) {
        current.compareAndSet(request, null)
        request.incoming.cancel()
    }

    fun close() = current.getAndSet(null)?.incoming?.cancel()

    fun discardFraming() = current.get()?.discardFraming()

    fun onFrame(at: Long, convert: () -> FrameBuffer?) {
        val request = current.get() ?: return
        val framing = request.framing
        if (!request.claim(at)) return
        val frame = convert() ?: return
        val sent = synchronized(request) {
            request === current.get() && framing == request.framing && frame.isUsable &&
                request.incoming.trySend(Request.Sample(frame, framing)).isSuccess
        }
        if (!sent) frame.closeZeroFill()
    }

    suspend fun capture(policy: VisionGatePolicy, report: (FrameBuffer) -> IqaReport): FrameBuffer? {
        val request = begin { 0L }
        var best: FrameBuffer? = null
        var bestQuality: IqaReport? = null
        var bestScore = Float.NEGATIVE_INFINITY
        try {
            withTimeoutOrNull(policy.burstCaptureDeadlineMs.coerceAtLeast(1L)) {
                repeat(policy.burstCount.coerceAtLeast(1)) {
                    val sample = request.incoming.receive()
                    val next = sample.frame
                    if (sample.framing != request.framing) {
                        next.closeZeroFill()
                        return@repeat
                    }
                    try {
                        val quality = report(next)
                        val speed = next.gyroRmsAtCaptureRadSec.takeIf { it.isFinite() && it >= 0f } ?: 0f
                        // A missing measurement must never mask a real exposure warning.
                        val score = if (quality.guidanceReason == IqaIssue.MEASUREMENT_UNAVAILABLE)
                            Float.NEGATIVE_INFINITY else quality.laplacianP90 / (1f + speed)
                        val previous = bestQuality
                        // Being usable always dominates sharpness, even when glare raises the edge score.
                        if (previous == null || quality.passed && !previous.passed ||
                            quality.passed == previous.passed && score > bestScore) {
                            best?.closeZeroFill()
                            best = next
                            bestQuality = quality
                            bestScore = score
                        }
                    } finally {
                        if (best !== next) next.closeZeroFill()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            return best.also { best = null }
        } finally {
            best?.closeZeroFill()
            finish(request)
        }
    }

    fun stream(interval: () -> Long): Flow<FrameBuffer> = flow {
        val request = begin(interval)
        try {
            for (sample in request.incoming) {
                try {
                    if (sample.framing == request.framing) emit(sample.frame)
                } finally {
                    sample.frame.closeZeroFill()
                }
            }
        } finally {
            finish(request)
        }
    }
}
