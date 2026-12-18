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
}
