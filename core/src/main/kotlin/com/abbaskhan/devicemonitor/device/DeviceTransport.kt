package com.abbaskhan.devicemonitor.device

/** Source of the current time in milliseconds. Tests replace it with virtual time (NFR-07). */
fun interface Clock {
    fun nowMs(): Long
}

/** Wall clock. Known limitation: a clock jump on this computer can disturb timing for a moment. */
object SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

/** Result of waiting for one line from a device. */
sealed interface ReadResult {
    data class Line(val text: String) : ReadResult

    /** No line arrived within the time limit. The connection is still open. */
    data object Timeout : ReadResult

    /** The device closed the connection. */
    data object Closed : ReadResult
}

/**
 * One open connection to a device. The network layer implements it (data module); tests use a scripted fake (NFR-07).
 * Implementations throw an IOException when the connection breaks. A line longer than
 * [com.abbaskhan.devicemonitor.protocol.LineParser.MAX_LINE_LENGTH] must not be read into memory without limit.
 */
interface DeviceConnection {
    /** Waits at most [timeoutMs] for the next line (without the newline). */
    suspend fun readLine(timeoutMs: Long): ReadResult

    /** Sends one command, already ending with a newline (see Commands). */
    suspend fun send(command: String)

    fun close()
}

/** Opens connections to ONE device. */
interface DeviceConnector {
    /** Throws an IOException if the device cannot be reached. */
    suspend fun connect(): DeviceConnection
}
