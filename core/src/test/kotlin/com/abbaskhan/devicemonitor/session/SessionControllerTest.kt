package com.abbaskhan.devicemonitor.session

import com.abbaskhan.devicemonitor.device.ConnectionStateMachine
import com.abbaskhan.devicemonitor.device.DeviceConnection
import com.abbaskhan.devicemonitor.device.DeviceConnectionState
import com.abbaskhan.devicemonitor.device.DeviceConnector
import com.abbaskhan.devicemonitor.device.DeviceDiscovery
import com.abbaskhan.devicemonitor.device.DeviceWorker
import com.abbaskhan.devicemonitor.device.DiscoveryResult
import com.abbaskhan.devicemonitor.device.EventItem
import com.abbaskhan.devicemonitor.device.ReadResult
import com.abbaskhan.devicemonitor.device.RecordItem
import com.abbaskhan.devicemonitor.device.SessionRecordSink
import com.abbaskhan.devicemonitor.protocol.DeviceEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

// ---- fakes ----
private class FakeDiscovery(var result: DiscoveryResult) : DeviceDiscovery {
    var calls = 0
    override suspend fun discover(): DiscoveryResult {
        calls++
        return result
    }
}

private class Conn : DeviceConnection {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    var closedByApp = false
        private set

    fun deliver(vararg lines: String) {
        for (l in lines) incoming.trySend(l)
    }

    override suspend fun readLine(timeoutMs: Long): ReadResult {
        val r = withTimeoutOrNull(timeoutMs.milliseconds) { incoming.receiveCatching() } ?: return ReadResult.Timeout
        return r.getOrNull()?.let { ReadResult.Line(it) } ?: ReadResult.Closed
    }

    override suspend fun send(command: String) {}

    override fun close() {
        closedByApp = true
    }
}

private class Connector(private val conn: Conn?) : DeviceConnector {
    var connectCount = 0
        private set

    override suspend fun connect(): DeviceConnection {
        connectCount++
        return conn ?: throw IOException("connection refused")
    }
}

private class FakeSession(override val sessionId: Long, val startMs: Long, private val flushOk: () -> Boolean) :
    ActiveSession {
    val items = mutableListOf<RecordItem>()
    var endedAt: Long? = null
    override val storageError = MutableStateFlow<String?>(null)
    override val recorder = object : SessionRecordSink {
        override suspend fun record(item: RecordItem, onCommitted: () -> Unit) {
            items += item
            onCommitted()
        }
    }

    override suspend fun end(endMs: Long): Boolean {
        endedAt = endMs
        return flushOk()
    }
}

private class FakeStore : SessionStore {
    var recovered = 0
    var failBegin = false
    var flushOk = true
    val sessions = mutableListOf<FakeSession>()

    override suspend fun recoverIncompleteSessions(): Int = recovered

    override suspend fun begin(startMs: Long, scope: CoroutineScope): ActiveSession {
        if (failBegin) throw IOException("disk full")
        return FakeSession(sessions.size + 1L, startMs) { flushOk }.also { sessions += it }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionControllerTest {

    private fun ep(n: Int) = DeviceEndpoint("DEV-0$n", 7000 + n)

    private fun hello(id: String) =
        "HELLO;id=$id;type=PRESSURE;unit=kPa;rate=50;min=40;max=60;boot=A;next=1;buffer=3000"

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.controller(
        store: FakeStore,
        discovery: DeviceDiscovery,
        transports: Map<String, DeviceConnector> = emptyMap(),
    ) = SessionController(
        discovery = discovery,
        deviceConnector = { endpoint -> transports.getValue(endpoint.id) },
        store = store,
        clock = { testScheduler.currentTime },
        scope = backgroundScope,
        config = SessionController.Config(
            worker = DeviceWorker.Config(connection = ConnectionStateMachine.Config(jitter = 0.0)),
        ),
    )

    private val twoDevices = DiscoveryResult.Found(listOf(ep(1), ep(2)))

    // ---- discovery and startup ----

    @Test
    fun `found devices are listed without values and start is possible`() = runTest {
        val c = controller(FakeStore(), FakeDiscovery(twoDevices))
        c.initialize()
        runCurrent()

        val s = c.state.value
        assertEquals(DiscoveryState.Found(listOf(ep(1), ep(2))), s.discovery)
        assertEquals(listOf("DEV-01", "DEV-02"), s.devices.map { it.id })
        assertTrue(s.devices.all { it.connection == DeviceConnectionState.IDLE && it.currentValue == null })
        assertTrue(s.canStart)
        assertFalse(s.canStop)
    }

    @Test
    fun `sessions that were cut short are reported at startup`() = runTest {
        val c = controller(FakeStore().apply { recovered = 2 }, FakeDiscovery(twoDevices))
        c.initialize()
        runCurrent()
        assertTrue(c.state.value.notice!!.contains("2 earlier session"), c.state.value.notice)
    }

    @Test
    fun `a failed discovery can be retried`() = runTest {
        val discovery = FakeDiscovery(DiscoveryResult.Failed("cannot reach the discovery service"))
        val c = controller(FakeStore(), discovery)
        c.initialize()
        runCurrent()
        assertIs<DiscoveryState.Failed>(c.state.value.discovery)
        assertFalse(c.state.value.canStart)

        discovery.result = twoDevices
        c.refreshDiscovery()
        runCurrent()
        assertIs<DiscoveryState.Found>(c.state.value.discovery)
        assertTrue(c.state.value.canStart)
    }

    @Test
    fun `no devices is not an error but start is not possible`() = runTest {
        val c = controller(FakeStore(), FakeDiscovery(DiscoveryResult.Found(emptyList())))
        c.initialize()
        runCurrent()
        assertEquals(DiscoveryState.Found(emptyList()), c.state.value.discovery)
        assertFalse(c.state.value.canStart)
    }

    // ---- start and stop ----

    @Test
    fun `start connects all devices, shows their values, and stop ends the session cleanly`() = runTest {
        val conn1 = Conn().apply { deliver(hello("DEV-01"), "D;1;100;51.7", "D;2;120;52.0") }
        val conn2 = Conn().apply { deliver(hello("DEV-02"), "D;1;100;49.0") }
        val store = FakeStore()
        val c = controller(store, FakeDiscovery(twoDevices), mapOf("DEV-01" to Connector(conn1), "DEV-02" to Connector(conn2)))
        c.initialize()
        advanceTimeBy(1_000.milliseconds)

        c.start()
        runCurrent()
        assertEquals(SessionLifecycle.Recording(1_000), c.state.value.sessionLifecycle)
        assertTrue(c.state.value.canStop)
        assertFalse(c.state.value.canStart)

        advanceTimeBy(500.milliseconds)
        val live = c.state.value
        assertEquals(mapOf(DeviceConnectionState.LIVE to 2), live.connectionCounts)
        assertEquals(52.0, live.devices.first { it.id == "DEV-01" }.currentValue)
        assertEquals(49.0, live.devices.first { it.id == "DEV-02" }.currentValue)
        assertEquals("PRESSURE", live.devices.first().type)
        assertEquals(1, store.sessions.size)

        val stopTime = testScheduler.currentTime
        c.stop()
        runCurrent()
        val s = c.state.value
        assertEquals(SessionLifecycle.Idle, s.sessionLifecycle)
        assertTrue(s.devices.all { it.connection == DeviceConnectionState.IDLE && it.currentValue == null })
        assertTrue(conn1.closedByApp && conn2.closedByApp)
        assertEquals(stopTime, store.sessions.single().endedAt)
        assertNull(s.notice)
        assertTrue(store.sessions.single().items.any { it is EventItem && it.deviceId == "DEV-01" && it.event.seq == 2L })
        assertTrue(c.state.value.canStart) // a new session can follow
    }

    @Test
    fun `a double click on start creates only one session`() = runTest {
        val store = FakeStore()
        val c = controller(
            store, FakeDiscovery(twoDevices),
            mapOf("DEV-01" to Connector(Conn().apply { deliver(hello("DEV-01")) }), "DEV-02" to Connector(Conn().apply { deliver(hello("DEV-02")) })),
        )
        c.initialize()
        runCurrent()
        c.start()
        c.start()
        runCurrent()
        c.start()
        runCurrent()
        assertEquals(1, store.sessions.size)
    }

    @Test
    fun `start is ignored when discovery failed`() = runTest {
        val store = FakeStore()
        val c = controller(store, FakeDiscovery(DiscoveryResult.Failed("down")))
        c.initialize()
        runCurrent()
        c.start()
        runCurrent()
        assertEquals(SessionLifecycle.Idle, c.state.value.sessionLifecycle)
        assertTrue(store.sessions.isEmpty())
    }

    @Test
    fun `the device list cannot be refreshed while a session runs`() = runTest {
        val discovery = FakeDiscovery(twoDevices)
        val c = controller(
            FakeStore(), discovery,
            mapOf("DEV-01" to Connector(Conn().apply { deliver(hello("DEV-01")) }), "DEV-02" to Connector(Conn().apply { deliver(hello("DEV-02")) })),
        )
        c.initialize()
        runCurrent()
        c.start()
        runCurrent()
        c.refreshDiscovery()
        runCurrent()
        assertEquals(1, discovery.calls)
    }

    // ---- failures ----

    @Test
    fun `a session that cannot be created is not started and the user is told`() = runTest {
        val transport = Connector(Conn().apply { deliver(hello("DEV-01")) })
        val c = controller(
            FakeStore().apply { failBegin = true },
            FakeDiscovery(DiscoveryResult.Found(listOf(ep(1)))),
            mapOf("DEV-01" to transport),
        )
        c.initialize()
        runCurrent()
        c.start()
        runCurrent()

        assertEquals(SessionLifecycle.Idle, c.state.value.sessionLifecycle)
        assertTrue(c.state.value.notice!!.contains("could not be started"), c.state.value.notice)
        assertEquals(0, transport.connectCount) // no device was touched
        assertTrue(c.state.value.canStart)
    }

    @Test
    fun `a session whose data could not be fully written is marked incomplete and the user is told`() = runTest {
        val store = FakeStore().apply { flushOk = false }
        val c = controller(
            store, FakeDiscovery(DiscoveryResult.Found(listOf(ep(1)))),
            mapOf("DEV-01" to Connector(Conn().apply { deliver(hello("DEV-01")) })),
        )
        c.initialize()
        runCurrent()
        c.start()
        advanceTimeBy(300.milliseconds)
        c.stop()
        runCurrent()

        assertNotNull(c.state.value.notice)
        assertEquals(SessionLifecycle.Idle, c.state.value.sessionLifecycle)
    }

    @Test
    fun `a storage error is shown while it lasts`() = runTest {
        val store = FakeStore()
        val c = controller(
            store, FakeDiscovery(DiscoveryResult.Found(listOf(ep(1)))),
            mapOf("DEV-01" to Connector(Conn().apply { deliver(hello("DEV-01")) })),
        )
        c.initialize()
        runCurrent()
        c.start()
        advanceTimeBy(300.milliseconds)
        assertNull(c.state.value.storageError)

        store.sessions.single().storageError.value = "disk full"
        advanceTimeBy(300.milliseconds)
        assertEquals("disk full", c.state.value.storageError)

        store.sessions.single().storageError.value = null
        advanceTimeBy(300.milliseconds)
        assertNull(c.state.value.storageError)
    }

    @Test
    fun `one device that is down does not disturb the others`() = runTest {
        val c = controller(
            FakeStore(), FakeDiscovery(twoDevices),
            mapOf(
                "DEV-01" to Connector(Conn().apply { deliver(hello("DEV-01"), "D;1;100;51.7") }),
                "DEV-02" to Connector(null), // always refuses the connection
            ),
        )
        c.initialize()
        runCurrent()
        c.start()
        advanceTimeBy(1_500.milliseconds)

        val byId = c.state.value.devices.associateBy { it.id }
        assertEquals(DeviceConnectionState.SILENT, byId.getValue("DEV-01").connection) // no data for 1 s: silent, not broken
        assertEquals(51.7, byId.getValue("DEV-01").currentValue)
        assertEquals(DeviceConnectionState.CONNECTING, byId.getValue("DEV-02").connection)
        assertNotNull(byId.getValue("DEV-02").connectionError)
    }

    // ---- closing the app ----

    @Test
    fun `shutdown stops a running session and returns when it is written`() = runTest {
        val store = FakeStore()
        val c = controller(
            store, FakeDiscovery(DiscoveryResult.Found(listOf(ep(1)))),
            mapOf("DEV-01" to Connector(Conn().apply { deliver(hello("DEV-01"), "D;1;100;51.7") })),
        )
        c.initialize()
        runCurrent()
        c.start()
        advanceTimeBy(300.milliseconds)

        c.shutdown()

        assertEquals(SessionLifecycle.Idle, c.state.value.sessionLifecycle)
        assertNotNull(store.sessions.single().endedAt)
    }

    @Test
    fun `shutdown without a session returns at once`() = runTest {
        val c = controller(FakeStore(), FakeDiscovery(twoDevices))
        c.initialize()
        runCurrent()
        c.shutdown()
        assertEquals(SessionLifecycle.Idle, c.state.value.sessionLifecycle)
    }
}
