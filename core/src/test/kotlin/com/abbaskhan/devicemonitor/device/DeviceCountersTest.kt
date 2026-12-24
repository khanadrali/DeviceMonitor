package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.protocol.StatusLevel
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceCountersTest {

    @Test
    fun `all counters start at zero`() {
        assertEquals(DeviceCounters(0, 0, 0, 0, 0, 0, 0, 0, 0, 0), DeviceCounters())
    }

    @Test
    fun `value inside the range counts as received only`() {
        val c = DeviceCounters().onData(50.0, 40.0, 60.0)
        assertEquals(1L, c.valuesReceived)
        assertEquals(0L, c.outsideRange)
    }

    @Test
    fun `values on the limits are inside the range`() {
        val c = DeviceCounters().onData(40.0, 40.0, 60.0).onData(60.0, 40.0, 60.0)
        assertEquals(2L, c.valuesReceived)
        assertEquals(0L, c.outsideRange)
    }

    @Test
    fun `values below min and above max are outside the range`() {
        val c = DeviceCounters().onData(39.9, 40.0, 60.0).onData(60.1, 40.0, 60.0).onData(-129.9, 40.0, 60.0)
        assertEquals(3L, c.valuesReceived)
        assertEquals(3L, c.outsideRange)
    }

    @Test
    fun `status messages are counted per level`() {
        val c = DeviceCounters()
            .onStatus(StatusLevel.INFO).onStatus(StatusLevel.INFO)
            .onStatus(StatusLevel.WARN)
            .onStatus(StatusLevel.ERROR).onStatus(StatusLevel.ERROR).onStatus(StatusLevel.ERROR)
        assertEquals(2L, c.infoMessages)
        assertEquals(1L, c.warnMessages)
        assertEquals(3L, c.errorMessages)
        assertEquals(0L, c.valuesReceived) // status messages are not values
    }

    @Test
    fun `broken lines and reconnects`() {
        val c = DeviceCounters().onBrokenLine().onBrokenLine().onReconnect()
        assertEquals(2L, c.brokenLines)
        assertEquals(1L, c.reconnects)
    }

    @Test
    fun `lost missing and restarts come from the tracker stats`() {
        val c = DeviceCounters().withTrackerStats(TrackerStats(10, 6, 3, 4, 2))
        assertEquals(10L, c.lostLines)
        assertEquals(4L, c.missingValues)
        assertEquals(2L, c.deviceRestarts)
    }

    @Test
    fun `counters are immutable`() {
        val a = DeviceCounters()
        val b = a.onBrokenLine()
        assertEquals(0L, a.brokenLines)
        assertEquals(1L, b.brokenLines)
    }
}
