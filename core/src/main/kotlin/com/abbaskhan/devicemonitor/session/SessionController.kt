package com.abbaskhan.devicemonitor.session

import com.abbaskhan.devicemonitor.device.Clock
import com.abbaskhan.devicemonitor.device.DeviceConnectionState
import com.abbaskhan.devicemonitor.device.DeviceDiscovery
import com.abbaskhan.devicemonitor.device.DeviceState
import com.abbaskhan.devicemonitor.device.DeviceWorker
import com.abbaskhan.devicemonitor.device.DiscoveryResult
import com.abbaskhan.devicemonitor.device.DeviceConnectorFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * The logic behind the Start and Stop button and the list of devices (FR-01, FR-02, FR-16).
 * The screens call [initialize], [refreshDiscovery], [start] and [stop], and show [state]. Nothing else.
 *
 * Phases: Idle -> Starting -> Recording -> Stopping -> Idle. A phase is entered with an atomic compare-and-set,
 * so a double click on Start cannot create two sessions.
 *
 * A session = one recorder of the storage + one [DeviceWorker] per device, each in its own coroutine.
 * The state is published on a timer (5 times per second), never once per value.
 *
 * [scope] should use a SupervisorJob, so that one failing coroutine cannot cancel the others.
 * A session is never resumed after a crash (FR-16, A-19): Start always creates a new one.
 */
class SessionController(
    private val discovery: DeviceDiscovery,
    private val deviceConnector: DeviceConnectorFactory,
    private val store: SessionStore,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val config: Config = Config(),
) {
    data class Config(
        val publishIntervalMs: Long = 200,
        val worker: DeviceWorker.Config = DeviceWorker.Config(),
    )

    private class RunningSession(
        val session: ActiveSession,
        val workers: List<DeviceWorker>,
        val jobs: List<Job>,
        val ticker: Job
    )

    private val _state = MutableStateFlow(OverviewState())
    val state: StateFlow<OverviewState> = _state

    @Volatile
    private var runningSession: RunningSession? = null

    /** Call once when the app starts: reports sessions that were cut short, and looks for the devices. */
    fun initialize() {
        scope.launch {
            try {
                val incompleteSession = store.recoverIncompleteSessions()
                if (incompleteSession > 0) {
                    setNotice("$incompleteSession earlier session(s) were cut short and are marked incomplete. Their data is kept.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setNotice("Earlier sessions could not be checked: ${e.message ?: e::class.java.simpleName}")
            }
        }
        runDiscovery()
    }

    /** The Retry button of the discovery. Ignored while a session runs (the device list is fixed then, A-15). */
    fun refreshDiscovery() {
        val accepted =
            tryChange({ it.sessionLifecycle == SessionLifecycle.Idle && it.discovery !is DiscoveryState.Loading }) {
                it.copy(discovery = DiscoveryState.Loading, devices = emptyList(), notice = null)
            }
        if (accepted) runDiscovery()
    }

    /** The Start button. Ignored unless [OverviewState.canStart]. */
    fun start() {
        val accepted = tryChange({ it.canStart }) {
            it.copy(
                sessionLifecycle = SessionLifecycle.Starting, notice = null
            )
        }
        if (accepted) scope.launch { doStart() }
    }

    /** The Stop button. Ignored unless a session is recording. Returns at once; the phase shows "Stopping". */
    fun stop() {
        if (beginStop()) scope.launch { doStop() }
    }

    /** For closing the app: stops a running session and returns when everything is written. */
    suspend fun shutdown() {
        if (beginStop()) {
            doStop()
        } else {
            state.first { it.sessionLifecycle != SessionLifecycle.Starting && it.sessionLifecycle != SessionLifecycle.Stopping }
        }
    }


    // ---- discovery ----
    private fun runDiscovery() {
        scope.launch {
            val result = try {
                discovery.discover() // return the discovery result devices found/failed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiscoveryResult.Failed("discovery failed: ${e.message ?: e::class.java.simpleName}")
            }
            _state.update { cur ->
                if (cur.sessionLifecycle != SessionLifecycle.Idle) {
                    cur
                } else {
                    when (result) {
                        is DiscoveryResult.Found -> cur.copy(
                            discovery = DiscoveryState.Found(result.devices),
                            devices = result.devices.map {
                                DeviceState(
                                    it.id, DeviceConnectionState.IDLE
                                )
                            },
                        )

                        is DiscoveryResult.Failed -> cur.copy(
                            discovery = DiscoveryState.Failed(result.reason),
                            devices = emptyList(),
                        )
                    }
                }
            }
        }
    }

    // ---- start ----

    private suspend fun doStart() {
        val endpoints = (_state.value.discovery as? DiscoveryState.Found)?.devices.orEmpty()
        val startedAt = clock.nowMs()
        val session = try {
            store.begin(startedAt, scope)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    sessionLifecycle = SessionLifecycle.Idle,
                    notice = "The session could not be started, the storage is not available: ${e.message ?: e::class.java.simpleName}",
                )
            }
            return
        }

        val jobs = ArrayList<Job>()
        try {
            val workers = endpoints.map { ep ->
                DeviceWorker(ep, deviceConnector.create(ep), session.recorder, clock, config.worker)
            }
            for (w in workers) jobs += scope.launch { w.run() }
            val ticker = scope.launch {
                while (true) {
                    publish() // publish record to the screen every 200 milli sec to avoid overwhelming the UI
                    delay(config.publishIntervalMs.milliseconds)
                }
            }
            runningSession = RunningSession(session, workers, jobs.toList(), ticker)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            jobs.forEach { it.cancel() }
            runCatching { session.end(clock.nowMs()) }
            _state.update {
                it.copy(
                    sessionLifecycle = SessionLifecycle.Idle,
                    notice = "The session could not be started: ${e.message ?: e::class.java.simpleName}"
                )
            }
            return
        }
        _state.update { it.copy(sessionLifecycle = SessionLifecycle.Recording(startedAt)) }
        publish()
    }

    // ---- stop ----

    private fun beginStop(): Boolean =
        tryChange({ it.sessionLifecycle is SessionLifecycle.Recording }) { it.copy(sessionLifecycle = SessionLifecycle.Stopping) }

    private suspend fun doStop() {
        runningSession?.let { running ->
            running.ticker.cancelAndJoin()
            running.jobs.forEach { it.cancel() }
            running.jobs.joinAll() // each worker closes its connection while it ends
            val endMs = clock.nowMs()
            val complete: Boolean? = try {
                running.session.end(endMs)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            runningSession = null
            val notice = when (complete) {
                true -> null
                false -> "The session was stored incompletely: the storage did not finish writing in time. It is marked incomplete."
                null -> "The end of the session could not be written. It will be marked incomplete at the next start."
            }
            _state.update {
                it.copy(
                    sessionLifecycle = SessionLifecycle.Idle,
                    devices = idleDevices(it.discovery),
                    storageError = null,
                    notice = notice
                )
            }

        } ?: _state.update { it.copy(sessionLifecycle = SessionLifecycle.Idle) }
    }

    // ---- helpers ----
    /** it updates the all the devices status every 200 milli on the Overview Screen*/
    private fun publish() {
        val r = runningSession ?: return
        val devices = r.workers.map { it.state.value }
        val storageError = r.session.storageError.value
        _state.update {
            if (it.sessionLifecycle is SessionLifecycle.Recording || it.sessionLifecycle == SessionLifecycle.Starting) {
                it.copy(devices = devices, storageError = storageError)
            } else {
                it
            }
        }
    }

    private fun idleDevices(d: DiscoveryState): List<DeviceState> =
        (d as? DiscoveryState.Found)?.devices.orEmpty()
            .map { DeviceState(it.id, DeviceConnectionState.IDLE) }

    private fun setNotice(text: String) {
        _state.update { it.copy(notice = text) }
    }

    /** Atomic: changes the state only if [guard] is true for the state that is really replaced. */
    private fun tryChange(
        guard: (OverviewState) -> Boolean, change: (OverviewState) -> OverviewState
    ): Boolean {
        while (true) {
            val current = _state.value
            if (!guard(current)) return false
            if (_state.compareAndSet(current, change(current))) return true
        }
    }
}
