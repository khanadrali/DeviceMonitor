package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.device.DeviceConnectionState.CONNECTING
import com.abbaskhan.devicemonitor.device.DeviceConnectionState.IDLE
import com.abbaskhan.devicemonitor.device.DeviceConnectionState.LIVE
import com.abbaskhan.devicemonitor.device.DeviceConnectionState.RECONNECTING
import com.abbaskhan.devicemonitor.device.DeviceConnectionState.SILENT
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DeviceConnectionStateMachineTest {

    private val noJitter = ConnectionStateMachine.Config(jitter = 0.0)

    private fun liveMachine(config: ConnectionStateMachine.Config = noJitter): ConnectionStateMachine {
        val m = ConnectionStateMachine(config)
        m.start()
        m.onConnected(0)
        return m
    }

    // ---- states ----

    @Test
    fun `starts idle and moves to connecting on start`() {
        val m = ConnectionStateMachine(noJitter)
        assertEquals(IDLE, m.state)
        m.start()
        assertEquals(CONNECTING, m.state)
    }

    @Test
    fun `hello makes the device live`() {
        val m = ConnectionStateMachine(noJitter)
        m.start()
        m.onConnected(0)
        assertEquals(LIVE, m.state)
    }

    @Test
    fun `lines are ignored while not connected`() {
        val m = ConnectionStateMachine(noJitter)
        m.start()
        m.onLine(10)
        assertEquals(CONNECTING, m.state)
    }

    // ---- silent and dead ----

    @Test
    fun `becomes silent after one second without a line`() {
        val m = liveMachine()
        assertEquals(TickAction.NONE, m.onTick(999))
        assertEquals(LIVE, m.state)
        assertEquals(TickAction.NONE, m.onTick(1_000))
        assertEquals(SILENT, m.state)
    }

    @Test
    fun `a line brings a silent device back to live`() {
        val m = liveMachine()
        m.onTick(1_500)
        assertEquals(SILENT, m.state)
        m.onLine(1_600)
        assertEquals(LIVE, m.state)
    }

    @Test
    fun `a line restarts the silent timer`() {
        val m = liveMachine()
        m.onLine(900)
        m.onTick(1_500)
        assertEquals(LIVE, m.state) // only 600 ms since the last line
        m.onTick(1_900)
        assertEquals(SILENT, m.state)
    }

    @Test
    fun `silent device is declared dead after five seconds and the connection must be closed`() {
        val m = liveMachine()
        m.onTick(1_500)
        assertEquals(TickAction.NONE, m.onTick(4_999))
        assertEquals(SILENT, m.state)
        assertEquals(TickAction.CLOSE_CONNECTION, m.onTick(5_000))
        assertEquals(RECONNECTING, m.state)
    }

    @Test
    fun `ticks do nothing while not connected`() {
        val m = ConnectionStateMachine(noJitter)
        m.start()
        assertEquals(TickAction.NONE, m.onTick(100_000))
        assertEquals(CONNECTING, m.state)
    }

    // ---- disconnect, reconnect, backoff ----

    // Whether a loss is a "reconnect" is decided by the caller (the worker) and passed in as a flag.
    // Counting reconnects is tested in DeviceWorkerTest.

    @Test
    fun `lost connection leads to reconnecting and the next hello makes it live again`() {
        val m = liveMachine()
        m.onDisconnected(true)
        assertEquals(RECONNECTING, m.state)
        m.onConnected(100)
        assertEquals(LIVE, m.state)
    }

    @Test
    fun `failed first attempts stay in connecting`() {
        val m = ConnectionStateMachine(noJitter)
        m.start()
        m.onDisconnected(false)
        assertEquals(CONNECTING, m.state)
    }

    @Test
    fun `delay doubles with every failure and is capped`() {
        val m = liveMachine()
        val delays = List(8) { m.onDisconnected(true) }
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 10_000L, 10_000L), delays)
    }

    @Test
    fun `a successful connection resets the delay`() {
        val m = liveMachine()
        m.onDisconnected(true)
        m.onDisconnected(true)
        m.onConnected(100)
        assertEquals(500L, m.onDisconnected(true))
    }

    @Test
    fun `jitter keeps the delay between 80 and 100 percent`() {
        val m = ConnectionStateMachine(ConnectionStateMachine.Config(jitter = 0.2), Random(1))
        repeat(1_000) {
            m.start() // resets the failure count
            val d = m.onDisconnected(false)
            assertTrue(d in 400..500, "delay $d out of range")
        }
    }

    @Test
    fun `jitter never exceeds the cap`() {
        val m = ConnectionStateMachine(ConnectionStateMachine.Config(jitter = 0.2), Random(2))
        m.start()
        repeat(50) { assertTrue(m.onDisconnected(false) <= 10_000) }
    }

    // ---- stop ----

    @Test
    fun `stop returns to idle and later events are ignored`() {
        val m = liveMachine()
        m.stop()
        assertEquals(IDLE, m.state)
        m.onLine(10)
        assertEquals(TickAction.NONE, m.onTick(100_000))
        assertEquals(0L, m.onDisconnected(true))
        m.onConnected(10)
        assertEquals(IDLE, m.state)
    }

    // ---- configuration ----

    @Test
    fun `thresholds must make sense`() {
        assertFailsWith<IllegalArgumentException> { ConnectionStateMachine.Config(silentAfterMs = 5_000, deadAfterMs = 1_000) }
        assertFailsWith<IllegalArgumentException> { ConnectionStateMachine.Config(backoffBaseMs = 0) }
        assertFailsWith<IllegalArgumentException> { ConnectionStateMachine.Config(jitter = 1.5) }
    }

    // ---- a whole story ----

    @Test
    fun `typical life of a device`() {
        val m = ConnectionStateMachine(noJitter)
        m.start()                                        // CONNECTING
        m.onConnected(0)                                 // LIVE
        for (t in 20L..1_000L step 20) m.onLine(t)       // data flows
        m.onTick(1_020)
        assertEquals(LIVE, m.state)
        m.onTick(2_500)                                  // 1.5 s quiet
        assertEquals(SILENT, m.state)
        assertEquals(TickAction.CLOSE_CONNECTION, m.onTick(6_000)) // dead
        assertEquals(500L, m.onDisconnected(true))       // wait, then try again
        assertEquals(1_000L, m.onDisconnected(true))     // device still refuses
        m.onConnected(8_000)                             // back
        assertEquals(LIVE, m.state)
    }
}