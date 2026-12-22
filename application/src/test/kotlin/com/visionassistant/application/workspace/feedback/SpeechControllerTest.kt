package com.visionassistant.application.workspace.feedback

import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.workspace.input.FieldSnapshotToken
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.speech.VietnameseNormalizer
import com.visionassistant.domain.task.AppPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechControllerTest {
    @Test
    fun emitsTtsUnavailableEventAndReadsLivePreferencesWithoutSharedMutation() = runTest {
        var currentPrefs = AppPreferences(autoReadResult = true, speechSpeedScale = 1.4f)
        var recordedSpeed = 0f
        var ttsReady = false
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady get() = ttsReady
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                recordedSpeed = speedScale
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean): SttResult {
                delay(50L)
                return SttResult(SttStatus.SUCCESS, "tìm cái cốc")
            }
        }

        val ctrl = SpeechController(engine, preferencesProvider = { currentPrefs })
        var missingEventFired = false
        val listenerJob = launch(start = CoroutineStart.UNDISPATCHED) {
            ctrl.ttsUnavailableEvents.firstOrNull()?.let { missingEventFired = true }
        }
        ctrl.speakSingle(this, "Xin chào").join()
        assertTrue(missingEventFired)
        listenerJob.cancel()

        ttsReady = true
        currentPrefs = currentPrefs.copy(speechSpeedScale = 1.8f)
        ctrl.speakSingle(this, "Kết quả mới.").join()
        assertEquals(1.8f, recordedSpeed, 0.01f)
    }

    @Test
    fun manualReplayUsesPiperOnlyWhenTheReaderIsInactive() = runTest {
        var spokenCount = 0
        var talkBackActive = true
        var currentPrefs = AppPreferences(autoReadResult = false)
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                spokenCount++
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) = SttResult(SttStatus.EMPTY_SPEECH)
        }

        val ctrl = SpeechController(
            speechEngine = engine,
            preferencesProvider = { currentPrefs },
            isTalkBackActiveProvider = { talkBackActive },
        )

        ctrl.speakSingle(this, "Thông báo tự động", manualReplay = false).join()
        assertEquals(0, spokenCount)
        assertTrue(ctrl.shouldYieldToTalkBack())

        ctrl.speakSingle(this, "Kết quả hiện hành", manualReplay = true).join()
        assertEquals(0, spokenCount)
        currentPrefs = AppPreferences(autoReadResult = true)
        assertTrue(ctrl.shouldYieldToTalkBack())
        ctrl.speakSingle(this, "Kết quả tự động").join()
        assertEquals(0, spokenCount)

        talkBackActive = false
        currentPrefs = AppPreferences(autoReadResult = false)
        assertFalse(ctrl.shouldYieldToTalkBack())
        ctrl.speakSingle(this, "Kết quả hiện hành", manualReplay = true).join()
        assertTrue(spokenCount >= 1)
    }

    @Test
    fun fieldSnapshotTokenBlocksSttCommitWhenDraftChangedMidCapture() = runTest {
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.SUCCESS, "cốc nước")
        }
        val ctrl = SpeechController(engine)
        var committed: String? = null
        var conflictNotified = false
        val token = FieldSnapshotToken("q1", epochAtStart = 5L, initialTextSnapshot = "")

        ctrl.startVoiceInput(
            scope = this,
            token = token,
            epochProvider = { 5L },
            currentFieldTextProvider = { "người dùng đã sửa tay" },
            onTranscriptCommitted = { committed = it },
            onCaptureFailed = {},
            onConflictKeptUserEdit = { conflictNotified = true },
        ).join()

        assertNull(committed)
        assertTrue(conflictNotified)
        assertFalse(token.canCommitTranscript(6L, ""))
    }

    @Test
    fun normalizesVietnameseCurrencyAndSpeedAndSplitsLongClauses() {
        val expanded = VietnameseNormalizer.expandNumbersAndCurrencyVi("Tổng 50.000 đồng, giới hạn 40 km/h và 80%")
        assertTrue(expanded.contains("năm mươi nghìn đồng"))
        assertTrue(expanded.contains("ki lô mét trên giờ"))
        assertTrue(expanded.contains("tám mươi phần trăm"))

        val clauses = VietnameseNormalizer.splitIntoClauses(
            "Đây là đoạn văn bản thứ nhất rất dài để kiểm tra cách ngắt câu, gồm nhiều mệnh đề nối tiếp nhau. Đây là câu thứ hai.",
            maxClauseChars = 50,
        )
        assertTrue(clauses.size >= 2)
    }

    @Test
    fun pipelinedStreamSynthesizesAheadWhilePlayingAndPreservesOrder() = runTest {
        val events = mutableListOf<String>()
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override suspend fun synthesizeClausePcm(
                clauseVi: String,
                shouldContinue: () -> Boolean,
            ): ShortArray? {
                events.add("synth:$clauseVi")
                return shortArrayOf(clauseVi.length.toShort())
            }
            override suspend fun playPreparedPcm(
                pcmSamples: ShortArray,
                speedScale: Float,
                shouldContinue: () -> Boolean,
            ): Boolean {
                assertEquals(1.5f, speedScale, 0f)
                events.add("play:${pcmSamples.first()}")
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }

        val ctrl = SpeechController(engine, preferencesProvider = { AppPreferences(speechSpeedScale = 1.5f) })
        ctrl.speakStream(this, kotlinx.coroutines.flow.flowOf("Câu một. ", "Câu hai dài hơn.")).join()
        assertEquals(2, events.count { it.startsWith("synth:") })
        assertEquals(2, events.count { it.startsWith("play:") })
        assertTrue(events.indexOfFirst { it.startsWith("synth:") } < events.indexOfFirst { it.startsWith("play:") })
    }

    @Test
    fun r1_speakStreamStartsClauseOneBeforeClauseTwoFinishesAndCancelsAtomically() = runTest {
        val allowClause2 = CompletableDeferred<Unit>()
        val clause1Played = CompletableDeferred<Unit>()
        val playedClauses = mutableListOf<String>()
        var stopAudioCalls = 0
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override suspend fun synthesizeClausePcm(clauseVi: String, shouldContinue: () -> Boolean): ShortArray? =
                shortArrayOf(clauseVi.length.toShort())
            override suspend fun playPreparedPcm(pcmSamples: ShortArray, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                playedClauses.add("len=${pcmSamples.first()}")
                if (playedClauses.size == 1) clause1Played.complete(Unit)
                return true
            }
            override fun stopAudio() { stopAudioCalls++ }
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }

        val ctrl = SpeechController(engine, preferencesProvider = { AppPreferences(autoReadResult = true) })
        val streamJob = ctrl.speakStream(
            this,
            flow {
                emit("Câu thứ nhất.")
                emit(" Câu thứ")
                allowClause2.await()
                emit(" hai kết thúc.")
            },
        )
        // Clause 1 MUST reach TTS and play BEFORE clause 2 finishes arriving!
        clause1Played.await()
        assertEquals(1, playedClauses.size)

        // Atomic cancel stops active stream and prevents clause 2 from playing
        val stopBefore = stopAudioCalls
        ctrl.stopAudioImmediately()
        allowClause2.complete(Unit)
        streamJob.join()
        assertEquals(1, playedClauses.size)
        assertTrue(stopAudioCalls > stopBefore)
        assertFalse(ctrl.isSpeaking.value)
    }

    @Test
    fun finishVoiceInputSignalsEngineAndCommitsSingleTranscript() = runTest {
        val gate = CompletableDeferred<SttResult>()
        var finishCalls = 0
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean): SttResult =
                gate.await()
            override fun finishInput() {
                finishCalls++
                val res = SttResult(SttStatus.SUCCESS, "tìm cái ghế")
                gate.complete(res)
            }
        }
        val ctrl = SpeechController(engine)
        val committed = mutableListOf<String>()
        val token = FieldSnapshotToken("q_fin", epochAtStart = 1L, initialTextSnapshot = "")
        val listenJob = ctrl.startVoiceInput(
            scope = this,
            token = token,
            epochProvider = { 1L },
            currentFieldTextProvider = { "" },
            onTranscriptCommitted = { committed.add(it) },
            onCaptureFailed = {},
        )
        kotlinx.coroutines.yield()
        assertTrue(ctrl.isListening.value)

        ctrl.finishVoiceInput()
        listenJob.join()
        assertEquals(1, finishCalls)
        assertEquals(listOf("tìm cái ghế"), committed)
        assertFalse(ctrl.isListening.value)
    }

    @Test
    fun preparedSpeechPassesSpeedStopToSynthesizeAndPlaysTrackAtNativeOneX() = runTest {
        val synthSpeeds = mutableListOf<Float>()
        val playSpeeds = mutableListOf<Float>()
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override val supportsPreparedSpeech = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override suspend fun synthesizeClausePcm(
                clauseVi: String,
                speedScale: Float,
                shouldContinue: () -> Boolean,
            ): ShortArray? {
                synthSpeeds += speedScale
                return shortArrayOf(42)
            }
            override suspend fun playPreparedPcm(
                pcmSamples: ShortArray,
                speedScale: Float,
                shouldContinue: () -> Boolean,
            ): Boolean {
                playSpeeds += speedScale
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }

        val ctrl = SpeechController(engine, preferencesProvider = { AppPreferences(speechSpeedScale = 1.5f) })
        ctrl.speakSingle(this, "Xin chào bạn.").join()
        assertEquals(listOf(1.5f), synthSpeeds)
        assertEquals(listOf(1.0f), playSpeeds)
    }

    @Test
    fun audio1_speakStreamWithPreSplitClausesDispatchesFirstClauseImmediatelyWithoutLookaheadHold() = runTest {
        val clause2Gate = CompletableDeferred<Unit>()
        val clause1Played = CompletableDeferred<Unit>()
        val played = mutableListOf<String>()
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override suspend fun synthesizeClausePcm(clauseVi: String, shouldContinue: () -> Boolean): ShortArray? =
                shortArrayOf(clauseVi.length.toShort())
            override suspend fun playPreparedPcm(pcmSamples: ShortArray, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                played += "len=${pcmSamples.first()}"
                if (played.size == 1) clause1Played.complete(Unit)
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }
        val ctrl = SpeechController(engine, preferencesProvider = { AppPreferences(autoReadResult = true) })
        val job = ctrl.speakStream(
            scope = this,
            clauseFlow = flow {
                emit("Trước mặt có bàn.")
                clause2Gate.await()
            },
            preSplitClauses = true,
        )
        clause1Played.await()
        assertEquals(1, played.size)
        clause2Gate.complete(Unit)
        job.join()
    }

    @Test
    fun audio4AndDeep7_vqaUsesLongerHangoverAndForwardsOnSpeechCapturedBeforeRecognize() = runTest {
        val capturedHangovers = mutableListOf<Int>()
        var events = mutableListOf<String>()
        val recognizeGate = CompletableDeferred<Unit>()
        val engine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean) = true
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
            override suspend fun transcribeUtterance(
                maxDurationMs: Long,
                shouldContinue: () -> Boolean,
                hangoverMs: Int,
                onSpeechCaptured: () -> Unit,
            ): SttResult {
                capturedHangovers += hangoverMs
                events += "captured"
                onSpeechCaptured()
                if (hangoverMs == 1_400) recognizeGate.await()
                return SttResult(SttStatus.SUCCESS, "ok")
            }
        }
        val ctrl = SpeechController(engine)
        val vqaJob = ctrl.startVoiceInput(
            scope = this,
            token = FieldSnapshotToken("vqa", 1L, ""),
            epochProvider = { 1L },
            currentFieldTextProvider = { "" },
            onTranscriptCommitted = { events += "commit:$it" },
            onCaptureFailed = {},
            onSpeechCaptured = { events += "ui-finishing" },
        )
        kotlinx.coroutines.yield()
        assertEquals(listOf("captured", "ui-finishing"), events)
        recognizeGate.complete(Unit)
        vqaJob.join()
        assertEquals(listOf("captured", "ui-finishing", "commit:ok"), events)

        ctrl.startVoiceInput(
            scope = this,
            token = FieldSnapshotToken("object_finder", 2L, ""),
            epochProvider = { 2L },
            currentFieldTextProvider = { "" },
            onTranscriptCommitted = {},
            onCaptureFailed = {},
        ).join()
        assertEquals(listOf(1_400, 900), capturedHangovers)
    }
}
