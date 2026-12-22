package com.visionassistant.infrastructure.android.inference

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryThermalGuardTest {
    @Test
    fun thermalLevelWireLevelsMatchNativeJniContract() {
        assertEquals(0, MemoryThermalGuard.ThermalLevel.NORMAL.wireLevel)
        assertEquals(1, MemoryThermalGuard.ThermalLevel.THROTTLING.wireLevel)
        assertEquals(2, MemoryThermalGuard.ThermalLevel.SEVERE.wireLevel)
        assertEquals(3, MemoryThermalGuard.ThermalLevel.entries.size)
    }
}
