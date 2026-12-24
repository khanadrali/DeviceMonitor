package com.abbaskhan.devicemonitor.device

import kotlin.math.roundToLong

/** Min, max and average of the values inside the window. */
data class WindowStats(val min: Double, val max: Double, val avg: Double, val count: Int)

/**
 * Min, max and average of the values received in the last [windowMs] milliseconds (default 30 s).
 *
 * Incremental: every value is added once and removed once, so the cost per value is small and constant
 * (NFR-03). Memory is bounded to the values of the window, about 1,500 at 50 values/s (NFR-05).
 *
 * Time is the RECEIVE time passed in by the caller (assumption A-13), not the device timestamp, and it must
 * not go backwards. The caller passes the time so tests do not need to wait (NFR-07).
 *
 * Values are kept as tenths in a Long, because the protocol sends exactly one decimal. The sum is then exact
 * and does not drift over hours. Not thread-safe: use from one coroutine.
 */
class RollingWindow(private val windowMs: Long = 30_000) {

    private class Sample(val timeMs: Long, val tenths: Long)

    private val samples = ArrayDeque<Sample>()
    private val minCandidates = ArrayDeque<Sample>() // tenths increasing: first() is the minimum
    private val maxCandidates = ArrayDeque<Sample>() // tenths decreasing: first() is the maximum
    private var sum = 0L

    /** Number of values currently inside the window. */
    val size: Int get() = samples.size

    fun add(value: Double, nowMs: Long) {
        expire(nowMs)
        val s = Sample(nowMs, (value * 10).roundToLong())
        samples.addLast(s)
        sum += s.tenths
        while (minCandidates.isNotEmpty() && minCandidates.last().tenths >= s.tenths) minCandidates.removeLast()
        minCandidates.addLast(s)
        while (maxCandidates.isNotEmpty() && maxCandidates.last().tenths <= s.tenths) maxCandidates.removeLast()
        maxCandidates.addLast(s)
    }

    /** Statistics of the window at time [nowMs], or null if there is no value in it (shown as "--"). */
    fun stats(nowMs: Long): WindowStats? {
        expire(nowMs)
        if (samples.isEmpty()) return null
        return WindowStats(
            min = minCandidates.first().tenths / 10.0,
            max = maxCandidates.first().tenths / 10.0,
            avg = sum.toDouble() / (10.0 * samples.size),
            count = samples.size,
        )
    }

    /** Forgets everything, for example at the start of a new session. */
    fun clear() {
        samples.clear()
        minCandidates.clear()
        maxCandidates.clear()
        sum = 0
    }

    /** Removes values that are older than the window. A value exactly [windowMs] old is already outside. */
    private fun expire(nowMs: Long) {
        while (samples.isNotEmpty() && samples.first().timeMs <= nowMs - windowMs) {
            val old = samples.removeFirst()
            sum -= old.tenths
            if (minCandidates.first() === old) minCandidates.removeFirst()
            if (maxCandidates.first() === old) maxCandidates.removeFirst()
        }
    }
}
