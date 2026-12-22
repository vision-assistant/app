package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.domain.speech.VietnameseClauseSplitter
import com.visionassistant.domain.speech.VietnameseNormalizer
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Speech text has one owner. Final results and incremental answers enter the same queue. */
internal class SpeechPipeline(
    private val engine: SpeechEngine,
    private val compute: CoroutineContext,
    private val clauseLimit: Int,
    private val lookahead: Int,
    private val speed: () -> Float,
    private val onUnavailable: () -> Unit,
) {
    private data class Item(val text: String, val speed: Float, val pcm: ShortArray?) {
        fun clear() = pcm?.fill(0)
    }

    suspend fun play(text: Flow<String>, segmented: Boolean, current: () -> Boolean): Boolean = coroutineScope {
        var alerted = false
        val alerts = launch(start = CoroutineStart.UNDISPATCHED) {
            engine.audioAlerts.collect { alerted = true }
        }
        // Synthesize one clause ahead. Cancellation wipes both queued and in-flight PCM.
        val queue = Channel<Item>(capacity = 1, onUndeliveredElement = { it.clear() })
        val producer = launch {
            try {
                prepare(text, segmented, current, queue)
            } finally {
                queue.close()
            }
        }
        var played = false
        try {
            for (item in queue) {
                try {
                    if (!current()) break
                    played = playItem(item, current)
                    if (!played) {
                        // Let an audio-route warning from this call arrive before the generic one.
                        if (!alerted) yield()
                        if (!alerted && current()) onUnavailable()
                        break
                    }
                } finally {
                    item.clear()
                }
            }
        } finally {
            alerts.cancel()
            producer.cancel()
            queue.cancel()
        }
        played && current()
    }

    private suspend fun prepare(
        text: Flow<String>,
        segmented: Boolean,
        current: () -> Boolean,
        queue: Channel<Item>,
    ) {
        val splitter = if (segmented) null else VietnameseClauseSplitter(clauseLimit, lookahead, minClauseChars = 1)

        suspend fun enqueue(raw: String) {
            if (!current()) return
            val clauses = withContext(compute) { VietnameseNormalizer.prepareSpeech(raw, clauseLimit) }
            for (clause in clauses) {
                if (!current()) return
                val rate = speed()
                val pcm = engine.synthesizeClausePcm(clause.piperInput, rate, current)
                if (current()) queue.send(Item(clause.text, rate, pcm)) else pcm?.fill(0)
            }
        }

        text.collect { chunk ->
            if (!current()) return@collect
            if (splitter == null) enqueue(chunk) else for (complete in splitter.append(chunk)) enqueue(complete)
        }
        if (splitter != null && current()) for (tail in splitter.finish()) enqueue(tail)
    }

    private suspend fun playItem(item: Item, current: () -> Boolean): Boolean = when {
        // Piper has already adjusted the signal duration. Playing it faster a second time loses syllables.
        item.pcm != null -> engine.playPreparedPcm(
            item.pcm, if (engine.supportsPreparedSpeech) 1f else item.speed, current,
        )
        engine.supportsPreparedSpeech -> false
        else -> engine.speakClause(item.text, item.speed, current)
    }
}
