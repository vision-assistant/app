package com.visionassistant.application.startup

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.bootstrap.Install
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.domain.task.model.ProvisionStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class DeliveryExperienceTest {
    @Test
    fun initialPreparationRequiresAllSixAndKeepsCameraClosed() = runTest {
        val server = Install().apply { core = false; vision = false; latency = 100 }
        with(Scenario(this, install = server)) {
            assertEquals(Page.SETUP, state.page)
            assertFalse(state.setup.updating)
            pass(100)
            assertEquals(Page.SETUP, state.page)
            assertFalse(state.previewWanted)
            assertFalse(state.setup.ready)
            assertTrue(install.checks.isEmpty())
            FeatureMode.entries.forEach { send(Action.Open(it)) }
            assertNull(state.session)
            assertEquals(Page.SETUP, state.page)
            pass(100)
            assertEquals(Page.HOME, state.page)
            open(FeatureMode.CURRENCY)
            send(Action.Capture)
            val amount = session.output
            assertTrue(amount.contains("đồng"))
            pass(100)
            assertTrue(state.setup.ready)
            assertEquals(amount, session.output)
            assertEquals(FeatureMode.CURRENCY, session.mode)
            assertEquals(listOf("core" to true, "vision" to true), server.calls)
        }
    }

    @Test
    fun wifiExceptionIsNotPersistentAndInterruptedStagingResumesOnce() = runTest {
        val server = Install().apply {
            core = false; vision = false; existed = true; nextCore = ProvisionStatus.WIFI_REQUIRED
        }
        with(Scenario(this, install = server)) {
            assertTrue(state.setup.updating)
            assertTrue(state.setup.failed)
            send(Action.UseMobile)
            assertSame(Prompt.MobileData, state.prompt)
            send(Action.Dismiss)
            assertEquals(1, server.calls.size)
            server.nextCore = ProvisionStatus.READY
            server.latency = 500
            send(Action.UseMobile)
            send(Action.Confirm(state.promptId), Action.RetrySetup)
            assertEquals("core" to false, server.calls.last())
            controller.background()
            pass(600)
            assertFalse(server.core)
            controller.foreground(Scenario.access)
            controller.foreground(Scenario.access)
            pass(1_100)
            assertTrue(state.setup.ready && state.settings.preferences.wifiOnlyModelDownload)
            assertEquals(listOf("core" to true, "core" to false, "core" to true, "vision" to true), server.calls)
        }
    }

    @Test
    fun portableSwitchIsExplicitPreservesDraftAndCanBeRetriedAfterNetworkLoss() = runTest {
        with(Scenario(this)) {
            photo()
            ask("Có gì?")
            val original = requireNotNull(retainedFrame)
            vlm.failing = true
            ask("Vật màu gì?")
            assertEquals(Prompt.PortableVision(2_951_255_968L), state.prompt)
            assertTrue(install.calls.isEmpty())
            send(Action.Dismiss)
            assertTrue(state.setup.ready)
            assertTrue(install.calls.isEmpty())
            send(Action.Submit)
            install.nextVlm = ProvisionStatus.NETWORK_ERROR
            send(Action.Confirm(state.promptId))
            assertTrue(state.waitingForVision && state.setup.failed)
            assertFalse(state.previewWanted)
            assertSame(original, retainedFrame)
            assertTrue(original.isUsable)
            assertEquals(1, session.conversation.transcript.size)
            assertEquals("Vật màu gì?", session.draft)
            val calls = vlm.full.size + vlm.continued.size
            send(Action.Submit, Action.Record)
            assertEquals(calls, vlm.full.size + vlm.continued.size)
            assertFalse(state.recording)
            install.nextVlm = ProvisionStatus.READY
            install.latency = 500
            send(Action.RetrySetup)
            assertTrue(state.waitingForVision)
            assertEquals(41, state.setup.progress.percent)
            pass(500)
            assertTrue(state.setup.ready)
            assertFalse(state.waitingForVision)
            assertSame(original, retainedFrame)
            assertEquals("Vật màu gì?", session.draft)
            assertEquals(listOf("portable" to true, "portable" to true), install.calls)
            assertEquals(PortabilityTier.TIER_3_PORTABLE_ORT_LITERT, install.tier)
            vlm.failing = false
            send(Action.Submit)
            assertEquals(2, session.conversation.transcript.size)
            assertTrue(vlm.full.last().second.contains("Có gì?"))
            vlm.failing = true
            ask("Còn gì nữa?")
            assertNull(state.prompt)
            assertEquals(2, install.calls.size)
        }
    }

    @Test
    fun compatibleDownloadFailureCanReturnToVerifiedInstalledCopy() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.SCENE)
            vlm.canLoad = false
            send(Action.Capture)
            assertTrue(state.prompt is Prompt.PortableVision)
            install.nextVlm = ProvisionStatus.INSUFFICIENT_STORAGE
            send(Action.Confirm(state.promptId))
            assertTrue(state.setup.failed)
            assertTrue(state.setup.switching)
            send(Action.KeepInstalled)
            assertTrue(state.setup.ready)
            assertFalse(state.setup.switching)
            assertTrue(state.previewWanted)
            assertEquals(1, install.calls.size)
            assertEquals(PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN, install.tier)
            vlm.canLoad = true
            feed()
            send(Action.Capture)
            assertTrue(session.canReadResult)
        }
    }

    @Test
    fun changingWifiPreferenceRestartsOnlyTheUnfinishedTransfer() = runTest {
        val server = Install().apply { vision = false; latency = 500 }
        with(Scenario(this, install = server)) {
            send(Action.Settings)
            assertEquals("vision" to true, server.calls.last())
            prefs.updateWifiOnlyDownload(false)
            pass(1)
            assertFalse(state.settings.preferences.wifiOnlyModelDownload)
            assertEquals("vision" to false, server.calls.last())
            prefs.updateWifiOnlyDownload(true)
            pass(1)
            assertTrue(state.settings.preferences.wifiOnlyModelDownload)
            pass(510)
            assertEquals(listOf(true, false, true), server.calls.map { it.second })
            assertTrue(state.setup.ready)
            assertEquals(Page.HOME, state.page)
            send(Action.Settings)
            assertEquals(Page.SETTINGS, state.page)
        }
    }
}
