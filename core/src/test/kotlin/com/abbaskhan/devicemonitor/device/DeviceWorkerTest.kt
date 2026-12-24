package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.protocol.DeviceEndpoint
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

// ---- fakes: a scripted device, a scripted network and a fake storage ----

private class ScriptedConnection : DeviceConnection {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val sent = mutableListOf<String>()
    var failOnSend = false
    var closedByApp = false
        private set

    fun deliver(vararg lines: String) {
        for (l in lines) incoming.trySend(l)
    }

    fun closeFromDevice() {
        incoming.close()
    }

    override suspend fun readLine(timeoutMs: Long): ReadResult {
        val r = withTimeoutOrNull(timeoutMs.milliseconds) { incoming.receiveCatching() } ?: return ReadResult.Timeout
        val text = r.getOrNull() ?: return ReadResult.Closed
        return ReadResult.Line(text)
    }

    override suspend fun send(command: String) {
        if (failOnSend) throw IOException("broken pipe")
        sent += command
    }

    override fun close() {
        closedByApp = true
    }
}

private class ScriptedConnector : DeviceConnector {
    private val queue = ArrayDeque<Result<ScriptedConnection>>()
    var connectCount = 0
        private set

    fun enqueue(c: ScriptedConnection) {
        queue.addLast(Result.success(c))
    }

    fun enqueueFailure() {
        queue.addLast(Result.failure(IOException("connection refused")))
    }

    override suspend fun connect(): DeviceConnection {
        connectCount++
        val next = queue.removeFirstOrNull() ?: throw IOException("connection refused")
        return next.getOrThrow()
    }
}

private class FakeRecorder(private val autoCommit: Boolean = true) : SessionRecordSink {
    val items = mutableListOf<RecordItem>()
    var failOnce = false
    private val waiting = mutableListOf<() -> Unit>()

    override suspend fun record(item: RecordItem, onCommitted: () -> Unit) {
        if (failOnce) {
            failOnce = false
            throw IllegalStateException("disk full")
        }
        items += item
        if (autoCommit) onCommitted() else waiting += onCommitted
    }

    fun commitAll() {
        waiting.forEach { it() }
        waiting.clear()
    }
}
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceWorkerTest {

    private fun hello(boot: String = "A", next: Long = 1) =
        "HELLO;id=DEV-01;type=PRESSURE;unit=kPa;rate=50;min=40;max=60;boot=$boot;next=$next;buffer=3000"

    private val noJitter = DeviceWorker.Config(connection = ConnectionStateMachine.Config(jitter = 0.0))

    private fun TestScope.newWorker(
        transport: ScriptedConnector,
        recorder: FakeRecorder = FakeRecorder(),
        config: DeviceWorker.Config = noJitter,
    ) = DeviceWorker(DeviceEndpoint("DEV-01", 7001), transport, recorder, { testScheduler.currentTime }, config)

    // ---- the normal path ----

    @Test
    fun `live device shows value counters and the ack`() = runTest {
        val conn = ScriptedConnection()
        conn.deliver(hello(), "D;1;100;51.7", "D;2;120;70.0", "S;3;140;WARN;SENSOR_DRIFT;needs calibration")
        val transport = ScriptedConnector().apply { enqueue(conn) }
        val worker = newWorker(transport)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(250.milliseconds)

        val s = worker.state.value
        assertEquals(DeviceConnectionState.LIVE, s.connection)
        assertEquals("PRESSURE", s.type)
        assertEquals("kPa", s.unit)
        assertEquals(70.0, s.currentValue)
        assertEquals(2L, s.counters.valuesReceived)
        assertEquals(1L, s.counters.outsideRange) // 70.0 is above max 60
        assertEquals(1L, s.counters.warnMessages)
        assertEquals(51.7, s.windowStats!!.min)
        assertEquals(70.0, s.windowStats.max)
        assertEquals(listOf("ACK;3\n"), conn.sent) // everything stored, so it is confirmed
    }

    @Test
    fun `nothing is acknowledged before the storage has written it`() = runTest {
        val conn = ScriptedConnection()
        conn.deliver(hello(), "D;1;100;50.0", "D;2;120;50.1", "D;3;140;50.2")
        val recorder = FakeRecorder(autoCommit = false)
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn) }, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(250.milliseconds)
        assertTrue(conn.sent.isEmpty(), "ACK sent before the write was confirmed: ${conn.sent}")

        recorder.commitAll()
        advanceTimeBy(200.milliseconds)
        assertEquals(listOf("ACK;3\n"), conn.sent)
    }

    // ---- bad input and gaps ----

    @Test
    fun `broken lines are counted and the device keeps working`() = runTest {
        val conn = ScriptedConnection()
        conn.deliver(hello(), "garbage", "D;1;100;51.7x", "D;1;100;51.7")
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn) })
        backgroundScope.launch { worker.run() }

        advanceTimeBy(250.milliseconds)

        val s = worker.state.value
        assertEquals(DeviceConnectionState.LIVE, s.connection)
        assertEquals(2L, s.counters.brokenLines)
        assertEquals(1L, s.counters.valuesReceived)
    }

    @Test
    fun `a gap triggers a resend request`() = runTest {
        val conn = ScriptedConnection()
        conn.deliver(hello(), "D;1;100;50.0", "D;3;140;50.2")
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn) })
        backgroundScope.launch { worker.run() }

        advanceTimeBy(50.milliseconds)

        assertEquals(listOf("RESEND;2;2\n"), conn.sent)
    }

    @Test
    fun `an event is stored even if the connection breaks while requesting the gap before it`() = runTest {
        // Seq 3 arrives while 2 is missing, and the connection breaks while RESEND is being sent.
        val conn1 = ScriptedConnection().apply {
            failOnSend = true
            deliver(hello(), "D;1;100;50.0", "D;3;140;50.2")
        }
        // Nothing was confirmed, so the device sends everything again after the reconnect.
        val conn2 = ScriptedConnection().apply {
            deliver(hello(), "D;1;100;50.0", "D;2;120;50.1", "D;3;140;50.2")
        }
        val recorder = FakeRecorder()
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn1); enqueue(conn2) }, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(1_000.milliseconds)

        val stored = recorder.items.filterIsInstance<EventItem>().map { it.event.seq }
        assertEquals(listOf(1L, 2L, 3L), stored.sorted()) // each exactly once
        assertEquals(listOf("ACK;3\n"), conn2.sent) // the device may delete them only because all are stored
    }

    @Test
    fun `a gap that never closes becomes a missing range after three attempts`() = runTest {
        val relaxed = DeviceWorker.Config(
            connection = ConnectionStateMachine.Config(silentAfterMs = 10_000, deadAfterMs = 20_000, jitter = 0.0),
        )
        val conn = ScriptedConnection()
        conn.deliver(hello(), "D;1;100;50.0", "D;3;140;50.2")
        val recorder = FakeRecorder()
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn) }, recorder, relaxed)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(6_100.milliseconds)

        assertEquals(3, conn.sent.count { it == "RESEND;2;2\n" })
        val missing = recorder.items.filterIsInstance<MissingItem>().single()
        assertEquals(MissingRange("A", 2, 2, MissingReason.RETRIES_EXHAUSTED), missing.range)
        val c = worker.state.value.counters
        assertEquals(1L, c.lostLines)
        assertEquals(1L, c.missingValues)
        assertTrue("ACK;3\n" in conn.sent) // the ACK passes the gap only after it was recorded as missing
    }

    // ---- silent, dead, reconnect ----

    @Test
    fun `silent then dead then reconnected`() = runTest {
        val conn1 = ScriptedConnection().apply { deliver(hello("A", 1), "D;1;100;50.0") }
        val conn2 = ScriptedConnection().apply { deliver(hello("A", 2), "D;2;200;50.1") }
        val transport = ScriptedConnector().apply { enqueue(conn1); enqueue(conn2) }
        val recorder = FakeRecorder()
        val worker = newWorker(transport, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(1_100.milliseconds)
        assertEquals(DeviceConnectionState.SILENT, worker.state.value.connection)
        assertEquals(50.0, worker.state.value.currentValue) // a silent device still shows its last value

        advanceTimeBy(4_100.milliseconds) // now 5.2 s
        val down = worker.state.value
        assertEquals(DeviceConnectionState.RECONNECTING, down.connection)
        assertNull(down.currentValue)
        assertNotNull(down.connectionError)
        assertTrue(conn1.closedByApp)
        assertTrue(recorder.items.filterIsInstance<DisconnectItem>().single().cause.contains("no data"))

        advanceTimeBy(600.milliseconds) // reconnects after 500 ms
        val back = worker.state.value
        assertEquals(DeviceConnectionState.LIVE, back.connection)
        assertEquals(1L, back.counters.reconnects)
        assertNull(back.connectionError)
    }

    @Test
    fun `a device that closes the connection is reconnected`() = runTest {
        val conn1 = ScriptedConnection().apply { deliver(hello("A", 1), "D;1;100;50.0"); closeFromDevice() }
        val conn2 = ScriptedConnection().apply { deliver(hello("A", 2)) }
        val recorder = FakeRecorder()
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn1); enqueue(conn2) }, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(100.milliseconds)
        assertEquals(DeviceConnectionState.RECONNECTING, worker.state.value.connection)
        assertTrue(recorder.items.filterIsInstance<DisconnectItem>().single().cause.contains("closed by the device"))

        advanceTimeBy(600.milliseconds)
        assertEquals(DeviceConnectionState.LIVE, worker.state.value.connection)
        assertEquals(1L, worker.state.value.counters.reconnects)
    }

    @Test
    fun `refused connections stay connecting and are not counted as reconnects`() = runTest {
        val conn = ScriptedConnection().apply { deliver(hello()) }
        val transport = ScriptedConnector().apply { enqueueFailure(); enqueue(conn) }
        val recorder = FakeRecorder()
        val worker = newWorker(transport, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(100.milliseconds)
        assertEquals(DeviceConnectionState.CONNECTING, worker.state.value.connection)
        assertEquals(1, transport.connectCount)
        assertNotNull(worker.state.value.connectionError)

        advanceTimeBy(600.milliseconds)
        assertEquals(DeviceConnectionState.LIVE, worker.state.value.connection)
        assertEquals(0L, worker.state.value.counters.reconnects)
        assertTrue(recorder.items.filterIsInstance<DisconnectItem>().isEmpty())
    }

    @Test
    fun `a garbage HELLO is counted and the worker tries again`() = runTest {
        val bad = ScriptedConnection().apply { deliver("garbage") }
        val good = ScriptedConnection().apply { deliver(hello()) }
        val worker = newWorker(ScriptedConnector().apply { enqueue(bad); enqueue(good) })
        backgroundScope.launch { worker.run() }

        advanceTimeBy(100.milliseconds)
        assertEquals(1L, worker.state.value.counters.brokenLines)
        assertTrue(bad.closedByApp)

        advanceTimeBy(600.milliseconds)
        assertEquals(DeviceConnectionState.LIVE, worker.state.value.connection)
    }

    // ---- device restart ----

    @Test
    fun `a device restart is counted and the new numbering is accepted`() = runTest {
        val conn1 = ScriptedConnection().apply { deliver(hello("A", 1), "D;1;100;50.0", "D;2;120;50.1"); closeFromDevice() }
        val conn2 = ScriptedConnection().apply { deliver(hello("B", 1), "D;1;300;50.2") }
        val recorder = FakeRecorder()
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn1); enqueue(conn2) }, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(800.milliseconds)

        val c = worker.state.value.counters
        assertEquals(1L, c.deviceRestarts)
        assertEquals(3L, c.valuesReceived) // seq 1 of the new run is not a duplicate
        assertTrue(recorder.items.any { it is RestartItem && it.oldBoot == "A" && it.newBoot == "B" })
        assertTrue(recorder.items.any { it is EventItem && it.boot == "B" && it.event.seq == 1L })
        assertTrue(
            recorder.items.filterIsInstance<MissingItem>().any { it.range.reason == MissingReason.DEVICE_RESTART },
        )
    }

    // ---- failures inside the worker, and stop ----

    @Test
    fun `a storage failure ends only the connection and the worker recovers`() = runTest {
        val conn1 = ScriptedConnection().apply { deliver(hello("A", 1), "D;1;100;50.0") }
        val conn2 = ScriptedConnection().apply { deliver(hello("A", 1), "D;1;100;50.0") }
        val transport = ScriptedConnector().apply { enqueue(conn1); enqueue(conn2) }
        val recorder = FakeRecorder().apply { failOnce = true }
        val worker = newWorker(transport, recorder)
        backgroundScope.launch { worker.run() }

        advanceTimeBy(100.milliseconds)
        assertEquals(DeviceConnectionState.RECONNECTING, worker.state.value.connection)

        advanceTimeBy(700.milliseconds)
        assertEquals(DeviceConnectionState.LIVE, worker.state.value.connection)
        assertEquals(2, transport.connectCount)
        assertTrue(recorder.items.any { it is EventItem })
    }

    @Test
    fun `stopping the worker closes the connection and shows idle`() = runTest {
        val conn = ScriptedConnection().apply { deliver(hello(), "D;1;100;50.0") }
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn) })
        val job = backgroundScope.launch { worker.run() }

        advanceTimeBy(300.milliseconds)
        assertEquals(DeviceConnectionState.LIVE, worker.state.value.connection)

        job.cancel()
        runCurrent()

        assertEquals(DeviceConnectionState.IDLE, worker.state.value.connection)
        assertTrue(conn.closedByApp)
    }

    @Test
    fun `stopping with an unanswered gap records it as missing`() = runTest {
        val conn = ScriptedConnection()
        conn.deliver(hello(), "D;1;100;50.0", "D;3;140;50.2") // seq 2 is lost, nobody answers the resend
        val recorder = FakeRecorder()
        val worker = newWorker(ScriptedConnector().apply { enqueue(conn) }, recorder)
        val job = backgroundScope.launch { worker.run() }

        advanceTimeBy(300.milliseconds) // far less than the 2 s of the first retry
        assertTrue(recorder.items.filterIsInstance<MissingItem>().isEmpty())

        job.cancel()
        runCurrent()

        val missing = recorder.items.filterIsInstance<MissingItem>().single()
        assertEquals(MissingRange("A", 2, 2, MissingReason.SESSION_ENDED), missing.range)
        assertEquals(1L, worker.state.value.counters.missingValues)
        assertTrue(conn.closedByApp)
    }
}