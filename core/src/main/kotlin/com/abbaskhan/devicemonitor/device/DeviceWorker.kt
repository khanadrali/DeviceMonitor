package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.protocol.Commands
import com.abbaskhan.devicemonitor.protocol.DataEvent
import com.abbaskhan.devicemonitor.protocol.DeviceEndpoint
import com.abbaskhan.devicemonitor.protocol.DeviceEvent
import com.abbaskhan.devicemonitor.protocol.Hello
import com.abbaskhan.devicemonitor.protocol.LineParser
import com.abbaskhan.devicemonitor.protocol.StatusEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

/**
 * Runs ONE device for the length of a session: connects, reads lines, and ties the other parts together.
 *
 * line -> LineParser -> SequenceTracker -> (counters, 30 s window, storage) -> [state]
 *
 * Create one worker per device and per session and run it in its own coroutine ([run]); cancelling that coroutine
 * is "Stop". One worker never touches another, so a failing device cannot disturb the others (NFR-02).
 * All its state is used from the coroutine of [run] only; the only thing written from another thread is the
 * channel of commit tickets.
 */
class DeviceWorker(
    endpoint: DeviceEndpoint,
    private val deviceConnector: DeviceConnector,
    private val recorder: SessionRecordSink,
    private val clock: Clock,
    private val config: Config = Config(),
    random: Random = Random.Default,
) {
    /**
     * @property tickMs how often the timers are checked, ACKs are sent and the state is published.
     *   It is also the longest wait for one line.
     * @property helloTimeoutMs how long to wait for the HELLO line after connecting.
     */
    data class Config(
        val tickMs: Long = 200,
        val helloTimeoutMs: Long = 3_000,
        val tracker: SequenceTracker.Config = SequenceTracker.Config(),
        val connection: ConnectionStateMachine.Config = ConnectionStateMachine.Config(),
    )

    private class ConnectionProblem(message: String) : Exception(message)

    private val deviceId = endpoint.id
    private val machine = ConnectionStateMachine(config.connection, random)
    private val tracker = SequenceTracker(config.tracker)
    private val window = RollingWindow()

    /** Tickets of items the storage has written. Filled from the writer thread, read by this worker. */
    private val resolvedTicket = Channel<Long>(Channel.UNLIMITED)

    private var deviceInformation: Hello? = null
    private var isConnectionEstablished = false
    private var counters = DeviceCounters()
    private var currentValue: Double? = null
    private var lastProblem: String? = null // device issue
    private val log = java.util.logging.Logger.getLogger("DeviceWorker")

    /** The current snapshot for the screens. Changes at most about every [Config.tickMs]. */
    private val _state =
        MutableStateFlow(DeviceState(id = deviceId, connection = DeviceConnectionState.IDLE))
    val state: StateFlow<DeviceState> = _state

    /** Runs until the coroutine is canceled. Connection problems never end it: it reconnects with backoff. */
    suspend fun run() {
        machine.start()
        publish(clock.nowMs())
        try {
            while (true) {
                val cause: String = try {
                    connectAndRun()
                    "connection ended"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ConnectionProblem) {
                    e.message ?: "connection problem"
                } catch (e: Exception) {
                    // Anything unexpected (a socket error, a storage failure, a bug) ends only this connection.
                    "${e::class.simpleName}: ${e.message}"
                }
                val now = clock.nowMs()
                currentValue = null
                lastProblem = cause
                if (isConnectionEstablished) {  // record disconnect if connection was established
                    isConnectionEstablished = false
                    safeRecord(DisconnectItem(deviceId, now, cause))
                }
                val waitMs = machine.onDisconnected(deviceInformation!=null)
                publish(now)
                delay(waitMs.milliseconds)
            }
        } finally {
            machine.stop()
            recordOpenGaps()
            publish(clock.nowMs())
        }
    }

    /**
     * The worker is ending (Stop). Gaps that are still open are written as missing ranges, so that the stored
     * data never has an unexplained hole. NonCancellable: this must finish although the coroutine is canceled;
     * the timeout keeps Stop from hanging if the storage is stuck.
     */
    private suspend fun recordOpenGaps() {
        withContext(NonCancellable) {
            withTimeoutOrNull(OPEN_GAPS_TIMEOUT_MS.milliseconds) {
                val now = clock.nowMs()
                for (a in tracker.closeOpenGaps()) {
                    if (a is RecordMissing) safeRecord(MissingItem(deviceId, a.range, now))
                }
            }
            counters = counters.withTrackerStats(tracker.stats)
        }
    }

    private suspend fun connectAndRun() {
        val connection = deviceConnector.connect()
        try {
            val first = connection.readLine(config.helloTimeoutMs)
            if (first !is ReadResult.Line) throw ConnectionProblem("no HELLO received")
            val hello = LineParser.parseHello(first.text) as? Hello
            if (hello == null) {
                counters = counters.onBrokenLine()
                throw ConnectionProblem("invalid HELLO line")
            }
            onHello(connection, hello)

            var lastTickMs = clock.nowMs()
            while (true) {
                when (val read = connection.readLine(config.tickMs)) {
                    is ReadResult.Line -> handleLine(connection, read.text)
                    ReadResult.Timeout -> {}
                    ReadResult.Closed -> throw ConnectionProblem("connection closed by the device")
                }
                val now = clock.nowMs()
                if (now - lastTickMs >= config.tickMs) {
                    lastTickMs = now
                    tick(connection, now)
                }
            }
        } finally {
            connection.close()
        }
    }

    private suspend fun onHello(connection: DeviceConnection, hello: Hello) {
        val now = clock.nowMs()
        val isReconnect = deviceInformation != null
        machine.onConnected(now)

        isConnectionEstablished = true
        lastProblem = null
        deviceInformation = hello
        if (isReconnect) counters = counters.onReconnect() else
        { // write only once per session per device
            recorder.record(DeviceInfoItem(deviceId, hello.type, hello.unit, hello.min, hello.max))
        }
        execute(connection, tracker.onHello(hello, now), now)
        counters = counters.withTrackerStats(tracker.stats)
        publish(now)
    }

    private suspend fun handleLine(connection: DeviceConnection, text: String) {
        val now = clock.nowMs()
        when (val parsed = LineParser.parseEvent(text)) {
            is DeviceEvent -> execute(connection, tracker.onEvent(parsed, now), now)
            // A broken line, or a HELLO/DEVICES line where an event was expected.
            else -> {
                counters = counters.onBrokenLine()
            }
        }
        counters = counters.withTrackerStats(tracker.stats)
        // Any line proves the device is alive. Stamped again after the work, so a slow disk
        // cannot make a healthy device look dead.
        machine.onLine(clock.nowMs())
    }

    private suspend fun tick(connection: DeviceConnection, now: Long) {
        if (machine.onTick(now) == TickAction.CLOSE_CONNECTION) {
            throw ConnectionProblem("no data for ${config.connection.deadAfterMs} ms")
        }
        execute(connection, tracker.onTick(now), now)
        counters = counters.withTrackerStats(tracker.stats)
        resolveTickets()
        // ACKs are sent here, in batches, and only for what the storage has confirmed (FR-14, decision DR-1).
        tracker.nextAck()?.let { connection.send(Commands.ack(it)) }
        publish(now)
    }

    /** Carries out what the tracker decided. */
    private suspend fun execute(
        connection: DeviceConnection,
        actions: List<TrackerAction>,
        now: Long
    ) {
        // Record first, send last: the tracker already counts these events as handled, so if sending fails
        // they would be ignored as duplicates after the reconnect and never stored (NFR-01).
        for (a in actions.sortedBy { it is SendResend }) {
            when (a) {
                is Store -> {
                    when (val e = a.event) {
                        is DataEvent -> {
                            val h = deviceInformation
                            if (h != null) counters = counters.onData(e.value, h.min, h.max)
                            window.add(e.value, now)
                            currentValue = e.value
                        }

                        is StatusEvent -> counters = counters.onStatus(e.level)
                    }
                    recorder.record(
                        EventItem(
                            deviceId,
                            a.boot,
                            a.event
                        )
                    ) { resolvedTicket.trySend(a.ticket) }
                }

                is RecordMissing ->
                    recorder.record(
                        MissingItem(
                            deviceId,
                            a.range,
                            now
                        )
                    ) { resolvedTicket.trySend(a.ticket) }

                is RecordRestart ->
                    recorder.record(
                        RestartItem(
                            deviceId,
                            a.oldBoot,
                            a.newBoot,
                            now
                        )
                    ) { resolvedTicket.trySend(a.ticket) }

                is SendResend -> connection.send(Commands.resend(a.from, a.to))
                is Rejected -> counters = counters.onBrokenLine()
            }
        }
    }

    private fun resolveTickets() {
        while (true) {
            val r = resolvedTicket.tryReceive()
            if (!r.isSuccess) break
            tracker.onResolveTickets(r.getOrThrow())
        }
    }

    /** Writing the disconnect note must not end the worker if storage is also failing. */
    private suspend fun safeRecord(item: RecordItem) {
        try {
            recorder.record(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastProblem = "storage: ${e.message}"
        }
    }

    private fun publish(now: Long) {
        val h = deviceInformation
        _state.value = DeviceState(
            id = deviceId,
            connection = machine.state,
            type = h?.type,
            unit = h?.unit,
            min = h?.min,
            max = h?.max,
            currentValue = currentValue,
            windowStats = window.stats(now),
            counters = counters,
            connectionError = lastProblem,
        )
    }

    private companion object {
        /** Longest wait for writing the open gaps at Stop. */
        const val OPEN_GAPS_TIMEOUT_MS = 2_000L
    }
}