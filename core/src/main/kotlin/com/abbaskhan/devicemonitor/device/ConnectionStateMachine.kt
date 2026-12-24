package com.abbaskhan.devicemonitor.device

import kotlin.random.Random

/** What the overview shows as the status of a device. */
enum class DeviceConnectionState {
    /** No session is running. The device is listed but not connected. */
    IDLE,

    /** Trying to connect for the first time in this session. */
    CONNECTING,

    /** Connected and lines arrive. */
    LIVE,

    /** Connected, but no line has arrived for a while. */
    SILENT,

    /** The connection was lost; trying to connect again. */
    RECONNECTING,
}

/** What the caller must do after [ConnectionStateMachine.onTick]. */
enum class TickAction { NONE, CLOSE_CONNECTION }

/**
 * Connection state of ONE device, with the timing rules. Pure logic: no sockets and no clock
 * (time is passed in), so tests do not need to wait (NFR-07). Not thread-safe: use from the device's coroutine.
 *
 * Transitions:
 *  - IDLE -> CONNECTING                       [start]
 *  - CONNECTING/RECONNECTING -> LIVE          [onConnected, the HELLO line arrived]
 *  - LIVE -> SILENT                           [no line for silentAfterMs, in onTick]
 *  - SILENT -> LIVE                           [a line arrives]
 *  - LIVE/SILENT -> RECONNECTING              [no line for deadAfterMs, in onTick: caller closes the socket]
 *  - any connected or connecting state -> CONNECTING (never connected yet) or RECONNECTING (connected before)
 *                                             [onDisconnected: connection lost or an attempt failed]
 *  - any state -> IDLE                        [stop]
 */
class ConnectionStateMachine(
    private val config: Config = Config(),
    private val random: Random = Random.Default,
) {
    /**
     * @property silentAfterMs no line for this long: SILENT (assumption A-01).
     * @property deadAfterMs no line for this long: the connection is treated as dead (assumption A-01).
     * @property backoffBaseMs delay before the first new attempt. It doubles with each failed attempt.
     * @property backoffMaxMs upper limit of the delay.
     * @property jitter share of the delay that is randomly removed (0.2 = up to 20% shorter), so that many
     *   devices do not all reconnect at the same moment. 0 turns it off.
     */
    data class Config(
        val silentAfterMs: Long = 1_000,
        val deadAfterMs: Long = 5_000,
        val backoffBaseMs: Long = 500,
        val backoffMaxMs: Long = 10_000,
        val jitter: Double = 0.2,
    ) {
        init {
            require(silentAfterMs in 1..<deadAfterMs) { "need 0 < silentAfterMs < deadAfterMs" }
            require(backoffBaseMs in 1..backoffMaxMs) { "need 0 < backoffBaseMs <= backoffMaxMs" }
            require(jitter in 0.0..1.0) { "jitter must be between 0 and 1" }
        }
    }

    var state: DeviceConnectionState = DeviceConnectionState.IDLE
        private set

    private var lastLineAtMs = 0L
    private var failures = 0

    /** A session starts: begin connecting. */
    fun start() {
        state = DeviceConnectionState.CONNECTING
        failures = 0
    }

    /** The session ends. */
    fun stop() {
        state = DeviceConnectionState.IDLE
        failures = 0
    }

    /**
     * The connection is open and the HELLO line arrived. The state becomes LIVE.
     * Returns true if this is a RECONNECT (the device was connected earlier in this session), so the caller
     * can count it.
     */
    fun onConnected(nowMs: Long) {
        if (state == DeviceConnectionState.IDLE) return
        failures = 0
        lastLineAtMs = nowMs
        state = DeviceConnectionState.LIVE
    }

    /** Any line arrived (even a broken one: it proves the device is alive). */
    fun onLine(nowMs: Long) {
        if (state != DeviceConnectionState.LIVE && state != DeviceConnectionState.SILENT) return
        lastLineAtMs = nowMs
        state = DeviceConnectionState.LIVE
    }

    /** Call regularly (for example every 200 ms). Checks the silent and dead thresholds. */
    fun onTick(nowMs: Long): TickAction {
        if (state != DeviceConnectionState.LIVE && state != DeviceConnectionState.SILENT) return TickAction.NONE
        val quietMs = nowMs - lastLineAtMs
        if (quietMs >= config.deadAfterMs) {
            state = DeviceConnectionState.RECONNECTING
            return TickAction.CLOSE_CONNECTION
        }
        if (quietMs >= config.silentAfterMs) state = DeviceConnectionState.SILENT
        return TickAction.NONE
    }

    /**
     * The connection was lost, or a connection attempt failed (refused, timeout, closed by the device).
     * Also call it after closing a dead connection. Returns the delay in milliseconds to wait before the
     * next attempt: it grows with every failure and is capped. Returns 0 when no session is running.
     */
    fun onDisconnected(everConnected: Boolean): Long {
        if (state == DeviceConnectionState.IDLE) return 0
        state = if (everConnected) DeviceConnectionState.RECONNECTING else DeviceConnectionState.CONNECTING
        val raw = minOf(config.backoffMaxMs, config.backoffBaseMs shl minOf(failures, 20))
        failures++
        return (raw * (1.0 - config.jitter * random.nextDouble())).toLong()
    }
}
