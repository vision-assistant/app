package com.visionassistant.measurement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.visionassistant.VisionAssistantApplication
import com.visionassistant.application.port.delivery.BatchModelSmoke
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies all Tier-1 HTP v79 bundles (`va-runtime-arm64`, `va-core-specialists`, `qwen3vl-4b`)
 * AND warms up `SilentSmoke` (`6/6 PASS`) on a `Snapdragon 8 Elite` ARM64 device
 * so `Master28ShowcaseTest` launches straight to `HomeScreen` in `< 1.5s`!
 */
@RunWith(AndroidJUnit4::class)
class S25BundleWarmupTest {
    @Test
    fun verifyAndWarmUpAll6Tier1Models() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit S25 bundle verification run", args.getString("vaVerifyS25") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as VisionAssistantApplication
        val data = app.services

        runBlocking {
            val profile = data.modelProvisioner.probeDeviceProfile()
            val bundleStatuses = BundleId.entries.associateWith { data.modelStore.isBundleVerified(it) }
            val allVerified = data.modelProvisioner.areAllRequiredBundlesVerified()
            check(allVerified) {
                "modelProvisioner.areAllRequiredBundlesVerified() returned false! profile=$profile, bundleStatuses=$bundleStatuses"
            }

            for (bid in BundleId.entries) {
                check(data.modelStore.isBundleVerified(bid)) { "Bundle not verified: ${bid.wireId}" }
            }

            for (role in ModelRole.entries) {
                val desc = data.modelStore.getDescriptor(role)
                check(desc.installedTier != null && desc.artifactRootPath.isNotBlank()) {
                    "Unbound descriptor for ${role.wireId}: $desc"
                }
            }

            val smoke = data.modelSmoke
            val results = linkedMapOf<ModelRole, SmokeResult>()
            if (smoke is BatchModelSmoke) {
                smoke.checkAll(retryInterrupted = true) { role, res ->
                    results[role] = res
                }
            } else {
                for (role in ModelRole.entries) {
                    results[role] = smoke.check(role, retryInterrupted = true)
                }
            }
            check(results.size == ModelRole.entries.size && results.values.all { it == SmokeResult.PASS }) {
                "SilentSmoke did not pass 6/6 models: $results"
            }
        }
    }
}
