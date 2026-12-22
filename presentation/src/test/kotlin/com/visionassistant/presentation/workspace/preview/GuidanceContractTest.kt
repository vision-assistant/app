package com.visionassistant.presentation.workspace.preview

import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Workspace
import com.visionassistant.domain.task.FeatureMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceContractTest {
    @Test
    fun allFeaturesUseTheSameStepNumbersForVoiceAndDisplay() {
        for (mode in FeatureMode.entries) {
            val state = Workspace(mode, feed = Feed.READY)
            val guide = Instructions.guide(state)
            assertEquals(if (state.finder) 2 else 3, guide.size)
            val spoken = Instructions.spokenGuide(state)
            for ((i, step) in guide.withIndex()) {
                assertTrue(spoken.contains("Bước ${i + 1}. ${step.speech}"))
                assertTrue(step.line.isNotBlank())
            }
            assertTrue(spoken.contains(if (state.finder) "Tìm" else "Chụp"))
        }
    }

    @Test
    fun keyboardRetainsTwoInputLinesOrATouchTargetOnShortWindows() {
        for (width in listOf(248f, 278f, 436f, 544f, 820f)) {
            for (line in listOf(20f, 24f, 30f, 44f)) {
                val frame = ViewfinderPlan.editorHeight(line)
                val plan = ViewfinderPlan.measure(width, frame, largeText = line >= 30f, keyboard = true)
                val editor = plan.panelHeight - 12f - 5f - 6f
                assertTrue("editor at width $width line $line", editor >= 48f && editor >= 2 * line)
            }
        }
    }

    @Test
    fun narrowLandscapeLeavesBothCameraControlsReachableAndPortraitKeepsAllOfTheWidth() {
        for (width in listOf(408f, 436f, 544f, 820f)) {
            val plan = ViewfinderPlan.measure(width, 198f, largeText = true, keyboard = false)
            val end = plan.glassInset + plan.glassWidth * (width - 2 * plan.glassInset)
            assertEquals(maxOf(300f, .54f * width), end, .01f)
            assertTrue(width - end >= 2 * 48f)
        }
        val portrait = ViewfinderPlan.measure(358f, 650f, largeText = false, keyboard = false)
        assertEquals(14f, portrait.glassInset, 0f)
        assertEquals(1f, portrait.glassWidth, 0f)
        assertEquals(258f, portrait.chatHeight, 0f)
    }

    @Test
    fun overlayHeightLeavesUsablePreviewAndDoesNotChangeTheShutterSlot() {
        for (width in listOf(240f, 280f, 316f, 342f, 490f, 796f)) {
            for (height in listOf(0f, 74f, 140f, 239f, 361f, 432f, 619f, 650f)) {
                for (big in listOf(true, false)) for (keyboard in listOf(true, false)) {
                    val plan = ViewfinderPlan.measure(width, height, big, keyboard)
                    val usable = height - 2 * plan.glassInset
                    assertTrue(plan.panelHeight in 0f..usable)
                    assertTrue(plan.chatHeight in 0f..usable)
                    assertTrue(plan.glassWidth in .50f..1f)
                    if (height >= 315f && plan.glassWidth == 1f && !big && !keyboard) {
                        assertTrue(plan.panelHeight + plan.glassInset < height * .46f)
                    }
                }
            }
        }
    }
}
