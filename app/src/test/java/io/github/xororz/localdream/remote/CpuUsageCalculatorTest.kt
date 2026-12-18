package io.github.xororz.localdream.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
class CpuUsageCalculatorTest {
    private val first = CpuUsageCalculator.parseProcStat(
        "cpu  100 0 100 700 100 0 0 0 0 0",
    )!!

    @Test
    fun parsesTotalAndIdleIncludingIoWait() {
        assertEquals(1000L, first.total)
        assertEquals(800L, first.idle)
    }

    @Test
    fun firstSampleHasNoUsage() {
        assertNull(CpuUsageCalculator.usagePercent(null, first))
    }

    @Test
    fun computesBusyDelta() {
        val second = CpuTimes(total = 1100L, idle = 850L)
        assertEquals(50f, CpuUsageCalculator.usagePercent(first, second)!!, 0.001f)
    }

    @Test
    fun idleAndResetCountersAreHandled() {
        assertEquals(
            0f,
            CpuUsageCalculator.usagePercent(
                first,
                first.copy(total = first.total + 100, idle = first.idle + 100),
            )!!,
            0.001f,
        )
        assertNull(CpuUsageCalculator.usagePercent(first, CpuTimes(50L, 40L)))
    }

    @Test
    fun parsesToyboxTopCounters() {
        val output = "800%cpu 12%user 0%nice 13%sys 775%idle 0%iow 0%irq 0%sirq 0%host"
        assertEquals(3.125f, CpuUsageCalculator.parseToyboxTop(output)!!, 0.001f)
        assertNull(CpuUsageCalculator.parseToyboxTop("not a top result"))
    }

    @Test
    fun malformedInputIsRejected() {
        assertNull(CpuUsageCalculator.parseProcStat("not cpu data"))
        assertNull(CpuUsageCalculator.parseProcStat("cpu 1 2 nope 4"))
    }

    @Test
    fun restrictedToyboxTopIsUnavailableInsteadOfZero() {
        val hiddenProcesses = "800%cpu 0%user 0%nice 0%sys 800%idle 0%iow 0%irq 0%sirq 0%host"
        assertNull(CpuUsageCalculator.parseToyboxTop(hiddenProcesses))
    }

    @Test
    fun hardwareTripThresholdsAreNotCpuTemperatures() {
        assertEquals(true, isCpuTemperatureSensor("cpu-0-0-1"))
        assertEquals(true, isCpuTemperatureSensor("cpullc-0-0"))
        assertEquals(false, isCpuTemperatureSensor("cpu-hw-trip-0"))
        assertEquals(false, isCpuTemperatureSensor("cpu-step-0"))
        assertEquals(false, isCpuTemperatureSensor("battery"))
    }

    @Test
    fun npuSensorsIncludeUsrAndNspButExcludeThresholds() {
        assertEquals(true, isNpuTemperatureSensor("npu-usr"))
        assertEquals(true, isNpuTemperatureSensor("nsphmx-0"))
        assertEquals(true, isNpuTemperatureSensor("nsphvx-1"))
        assertEquals(false, isNpuTemperatureSensor("npu-step"))
        assertEquals(false, isNpuTemperatureSensor("npu-trip"))
        assertEquals(false, isNpuTemperatureSensor("cpu-0-0"))
        assertEquals(false, isNpuTemperatureSensor("battery"))
    }

    @Test
    fun gpuSensorsAndThermalStatesAreMapped() {
        assertEquals(true, isGpuTemperatureSensor("gpuss-0"))
        assertEquals(true, isGpuTemperatureSensor("gpu-usr"))
        assertEquals(false, isGpuTemperatureSensor("gpu-step"))
        assertEquals(false, isGpuTemperatureSensor("npu-usr"))
        assertEquals("none", thermalStatusName(0))
        assertEquals("moderate", thermalStatusName(2))
        assertEquals("shutdown", thermalStatusName(6))
        assertNull(thermalStatusName(99))
    }
}
