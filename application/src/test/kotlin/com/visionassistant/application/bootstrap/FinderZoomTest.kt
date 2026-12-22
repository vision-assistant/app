package com.visionassistant.application.bootstrap

import com.visionassistant.application.api.Action
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.RectNorm
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FinderZoomTest {
    @Test fun aNewFieldOfViewClearsPositionsInFlightAndReacquiresWithoutTheOldWindow() = runTest {
        with(Scenario(this)) {
            open(FeatureMode.OBJECT_FINDER)
            ask("cốc")
            repeat(3) { camera.frames.emit(camera.sample()); pass(10) }
            assertEquals(SpatialZone.CENTER, session.search.guidance?.zone)
            assertTrue(session.output.contains("giữa"))
            detectors.detectDelayMs = 200L
            val prior = camera.sample()
            camera.frames.emit(prior)
            pass(20)
            camera.framingRevision.value++
            clock.runCurrent()
            assertTrue(session.following)
            assertNull(session.search.guidance)
            assertFalse(session.output.contains("giữa"))
            pass(210)
            assertTrue(prior.isWiped)
            assertNull(session.search.guidance)
            detectors.detectDelayMs = 0L
            detectors.objects = listOf(detectors.objects.single().copy(boxNorm = RectNorm(.02f, .1f, .14f, .4f)))
            repeat(3) { camera.frames.emit(camera.sample()); pass(10) }
            assertEquals(SpatialZone.LEFT, session.search.guidance?.zone)
            send(Action.Back)
            assertEquals(0, camera.framingRevision.subscriptionCount.value)
        }
    }

    @Test fun aLateSonarAnswerCannotDescribeThePreviousCropAfterZoom() = runTest {
        val timing = SessionTimingPolicy(sonarStillHoldMs = 100, sonarPollMs = 50, sonarNormalCooldownMs = 500)
        with(Scenario(this, timing = timing)) {
            open(FeatureMode.OBJECT_FINDER)
            vlm.delayMs = 300
            vlm.nonCooperative = true
            vlm.reply = "Trước khi phóng to."
            ask("bình tưới")
            pass(200)
            assertEquals(1, vlm.full.size)
            camera.framingRevision.value++
            pass(335)
            assertTrue(camera.delivered.first().isWiped)
            assertFalse(session.output.contains(vlm.reply))
            assertTrue(session.following)
            vlm.reply = "Sau khi phóng to."
            vlm.delayMs = 0
            pass(1100)
            assertTrue(vlm.full.size >= 2)
            assertEquals(vlm.reply, session.output)
            send(Action.Back)
            assertEquals(0, camera.framingRevision.subscriptionCount.value)
        }
    }
}
