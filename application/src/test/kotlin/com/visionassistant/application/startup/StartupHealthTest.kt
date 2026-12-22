package com.visionassistant.application.startup

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.bootstrap.Install
import com.visionassistant.application.bootstrap.Scenario
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class StartupHealthTest {
    @Test fun transferAndFiveChecksAreInsufficientEvenForOfflineSpecialists() = runTest {
        val server = Install().apply { core = false; vision = false; latency = 70; smokeDelay = 40 }
        with(Scenario(this, install = server, freshInstall = true)) {
            pass(139)
            assertTrue(install.checks.isEmpty())
            pass(201)
            assertEquals(5, state.setup.smoke?.passed)
            assertFalse(state.setup.ready)
            assertEquals(Page.SETUP, state.page)
            assertNull(state.currentGuide)
            for (mode in FeatureMode.entries) send(Action.Open(mode))
            send(Action.Settings, Action.OpenIntro, Action.Capture, Action.Record, Action.RetrySetup)
            assertNull(state.session)
            assertFalse(state.previewWanted || state.recording)
            assertEquals(Page.SETUP, state.page)
            pass(40)
            assertEquals(ModelRole.entries.toSet(), install.checks.map { it.first }.toSet())
            assertEquals(6, install.checks.size)
            assertEquals(ModelRole.VISION_LANGUAGE, install.checks.last().first)
            assertTrue(state.setup.ready)
            assertEquals(Page.HOME, state.page)
            assertEquals(FirstUse.Route.WELCOME, state.currentGuide?.address?.route)
        }
    }

    @Test fun anyFailedModelStaysAtStartupAndRetryDoesNotFetchValidPackages() = runTest {
        for (model in ModelRole.entries) {
            val server = Install().apply { outcomes[model] = SmokeResult.INVALID }
            with(Scenario(this, install = server)) {
                assertEquals(6, install.checks.size)
                assertEquals(5, state.setup.smoke?.passed)
                assertEquals(model == ModelRole.VISION_LANGUAGE, state.setup.offerPortable)
                assertTrue(state.setup.failed)
                send(Action.Open(FeatureMode.CURRENCY), Action.Settings, Action.KeepInstalled)
                assertEquals(Page.SETUP, state.page)
                assertFalse(state.setup.ready)
                install.outcomes.clear()
                send(Action.RetrySetup, Action.RetrySetup)
                assertTrue(state.setup.ready)
                assertEquals(6, install.checks.count { it.second })
                assertTrue(install.calls.isEmpty())
            }
        }
    }

    @Test fun memoryPressureNeverTriggersAnAdditionalPortableDownload() = runTest {
        val server = Install().apply { outcomes[ModelRole.VISION_LANGUAGE] = SmokeResult.RESOURCES }
        with(Scenario(this, install = server)) {
            assertFalse(state.setup.offerPortable)
            send(Action.OfferPortable, Action.KeepInstalled, Action.Back)
            assertNull(state.prompt)
            assertEquals(Page.SETUP, state.page)
            assertTrue(install.calls.isEmpty())
        }
    }

    @Test fun failedAcceleratorCanBeReplacedAfterConsentOnlyAndMustPassAgain() = runTest {
        val server = Install().apply { outcomes[ModelRole.VISION_LANGUAGE] = SmokeResult.INTERRUPTED }
        with(Scenario(this, install = server)) {
            assertTrue(state.setup.offerPortable)
            send(Action.OfferPortable)
            assertTrue(state.prompt is Prompt.PortableVision)
            send(Action.Dismiss)
            assertTrue(install.calls.isEmpty())
            send(Action.OfferPortable)
            send(Action.Confirm(state.promptId))
            assertTrue(state.setup.failed)
            assertFalse(state.setup.canRestore || state.setup.offerPortable)
            assertEquals(Page.SETUP, state.page)
            send(Action.KeepInstalled)
            assertEquals(Page.SETUP, state.page)
            install.outcomes.clear()
            send(Action.RetrySetup)
            assertEquals(Page.HOME, state.page)
            assertEquals(listOf("portable" to true), install.calls)
        }
    }

    @Test fun staleJobsAndAnInvalidReceiptCannotOpenAnything() = runTest {
        val server = Install().apply { smokeDelay = 100 }
        with(Scenario(this, install = server)) {
            pass(310)
            assertEquals(3, state.setup.smoke?.passed)
            controller.background()
            pass(800)
            assertEquals(Page.SETUP, state.page)
            install.vision = false
            install.nextVlm = ProvisionStatus.NETWORK_ERROR
            controller.foreground(Scenario.access)
            pass(1)
            assertTrue(state.setup.failed)
            assertNull(state.setup.smoke)
            assertEquals(Page.SETUP, state.page)
            install.nextVlm = ProvisionStatus.READY
            send(Action.RetrySetup)
            pass(620)
            assertTrue(state.setup.ready)
        }
    }

    @Test fun visibleSetupMayStayAwakeButFailureBackgroundConsentAndHomeReleaseTheWindow() = runTest {
        val server = Install().apply { core = false; vision = false; nextCore = ProvisionStatus.WIFI_REQUIRED }
        with(Scenario(this, install = server)) {
            assertFalse(state.keepAwake)
            send(Action.UseMobile)
            assertFalse(state.keepAwake)
            server.nextCore = ProvisionStatus.READY
            server.smokeDelay = 40L
            server.latency = 120L
            send(Action.Confirm(state.promptId))
            assertTrue(state.keepAwake)
            pass(260)
            assertTrue(state.keepAwake)
            controller.background()
            assertFalse(state.keepAwake)
            controller.foreground(Scenario.access)
            pass(5)
            assertTrue(state.keepAwake)
            pass(250)
            assertTrue(state.setup.ready)
            assertFalse(state.keepAwake)
        }
    }

    @Test fun readyFlagNeedsSixDistinctPasses() {
        val progress = ProvisionProgress(ProvisionStatus.READY, 100)
        val all = ModelRole.entries.associateWith { SmokeResult.PASS }
        val setup = StartupState(progress)
        assertFalse(setup.ready)
        assertFalse(setup.copy(smoke = SmokeProgress(all - ModelRole.OBJECT_DETECTOR)).ready)
        assertTrue(setup.copy(smoke = SmokeProgress(all)).ready)
        assertFalse(setup.copy(smoke = SmokeProgress(all), switching = true).ready)
    }

    @Test fun failedPendingOtaCanRestorePriorVerifiedInstallWithoutRedownloading() = runTest {
        val server = Install().apply {
            nextOtaResult = OtaCheckResult(
                status = OtaCheckStatus.UPDATE_AVAILABLE,
                activeVersion = "1.0.1",
                catalogSeq = 2L,
                messageVi = "Đã có bản cập nhật mới.",
            )
            latency = 50
            nextCore = ProvisionStatus.NETWORK_ERROR
        }
        with(Scenario(this, install = server)) {
            assertEquals(Page.HOME, state.page)
            send(Action.Settings, Action.CheckModelUpdates)
            pass(50)
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)
            send(Action.ApplyModelUpdates, Action.Confirm(state.promptId))
            pass(50)
            assertTrue(state.setup.updating)
            assertTrue(state.setup.canRestore)
            assertTrue(state.setup.failed)

            send(Action.KeepInstalled)
            assertTrue(server.clearedPendingUpdateCalls >= 1)
            assertEquals(listOf("core" to true), server.calls)
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)
            assertEquals(2 * ModelRole.entries.size, server.checks.size)
            assertTrue(state.setup.ready)
            assertEquals(Page.HOME, state.page)
        }
    }

    private fun pendingServer() = Install().apply {
        nextOtaResult = OtaCheckResult(OtaCheckStatus.UPDATE_AVAILABLE, activeVersion = "1.0.1", catalogSeq = 2L)
        latency = 50
    }

    private fun Scenario.beginDownload() {
        send(Action.Settings, Action.CheckModelUpdates)
        pass(50)
        assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)
        send(Action.ApplyModelUpdates)
        assertEquals(Page.SETUP, state.page)
        assertTrue(state.setup.updating)
        assertFalse(state.setup.ready)
    }

    @Test fun foregroundResumesTheChosenUpdateInsteadOfSilentlyReopeningTheOldSet() = runTest {
        with(Scenario(this, install = pendingServer())) {
            beginDownload()
            pass(20)
            controller.background()
            pass(200)
            controller.foreground(Scenario.access)
            pass(1)
            assertEquals(Page.SETUP, state.page)
            assertFalse(state.setup.ready)
            assertEquals(OtaCheckStatus.UPDATE_AVAILABLE, state.settings.otaCheck.status)
            pass(110)
            assertEquals(listOf("core" to true, "core" to true, "vision" to true), install.calls)
            assertEquals(Page.HOME, state.page)
            assertEquals(OtaCheckStatus.UP_TO_DATE, state.settings.otaCheck.status)
        }
    }

    @Test fun oneTimeMobileConsentContinuesTheSelectedCatalogAndVerifiesAllSixRoles() = runTest {
        with(Scenario(this, install = pendingServer().apply { nextCore = ProvisionStatus.WIFI_REQUIRED })) {
            beginDownload()
            pass(50)
            assertEquals(ProvisionStatus.WIFI_REQUIRED, state.setup.progress.status)
            send(Action.UseMobile)
            assertEquals(Prompt.MobileData, state.prompt)
            install.nextCore = ProvisionStatus.READY
            install.checks.clear()
            send(Action.Confirm(state.promptId))
            pass(110)
            assertEquals(listOf("core" to true, "core" to false, "vision" to false), install.calls)
            assertEquals(ModelRole.entries.toSet(), install.checks.map { it.first }.toSet())
            assertTrue(state.settings.preferences.wifiOnlyModelDownload)
            assertEquals(Page.HOME, state.page)
            assertEquals(OtaCheckStatus.UP_TO_DATE, state.settings.otaCheck.status)
        }
    }

    @Test fun backgroundDuringHealthCheckDoesNotTransferTheCommittedUpdateTwice() = runTest {
        with(Scenario(this, install = pendingServer())) {
            install.smokeDelay = 50
            beginDownload()
            pass(160)
            assertEquals(1, state.setup.smoke?.passed)
            controller.background()
            pass(200)
            controller.foreground(Scenario.access)
            pass(310)
            assertTrue(state.setup.ready)
            assertEquals(listOf("core" to true, "vision" to true), install.calls)
            assertEquals(OtaCheckStatus.UP_TO_DATE, state.settings.otaCheck.status)
        }
    }
}
