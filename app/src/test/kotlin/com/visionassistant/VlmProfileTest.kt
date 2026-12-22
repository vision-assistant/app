package com.visionassistant

import com.visionassistant.domain.task.ModelRole
import com.visionassistant.infrastructure.android.inference.StageRecord
import com.visionassistant.measurement.VlmProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VlmProfileTest {
    private fun stage(id: Long, name: String, model: ModelRole = ModelRole.VISION_LANGUAGE) =
        StageRecord(id, id, 1, id * 100, model, name, "qairt", "pinned", "ok", 80)

    private fun sample(start: Long, end: Long, value: Long) = VlmProfile.Sample(start, end, value, null)

    @Test
    fun onlyReadsEntirelyWithinTheMatchingVlmOperationContribute() {
        val stages = listOf(stage(1, "load"), stage(2, "image+decode"), stage(3, "continuation"),
            stage(4, "load", ModelRole.TEXT_TO_SPEECH))
        val samples = listOf(sample(0, 10, 9999), sample(20, 100, 1000), sample(115, 122, 8000),
            sample(130, 135, 2000), sample(175, 200, 2070), sample(199, 205, 9000), sample(355, 366, 9998))
        val windows = VlmProfile.windows(stages, samples)
        assertEquals(listOf(1L, 2L, 3L), windows.map { it.stage.sequence })
        assertEquals(listOf(1000L, 2070L, null), windows.map { w -> w.samples.maxOfOrNull { it.pssKiB } })
        assertTrue(windows.last().samples.isEmpty())
    }
}
