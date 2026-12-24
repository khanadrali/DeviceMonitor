package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.protocol.StatusLevel

/**
 * The counters of the device detail screen, "since the session started" (FR-07).
 * Immutable: every change returns a new copy, so it can be published safely to the UI.
 *
 * @property valuesReceived data events accepted. A duplicate is not counted again (FR-13). Status events are not values.
 * @property outsideRange accepted values below min or above max (strict: values on the limits are inside). They are still stored.
 * @property infoMessages status messages with level INFO.
 * @property warnMessages status messages with level WARN.
 * @property errorMessages status messages with level ERROR.
 * @property brokenLines lines that did not match the protocol, plus events rejected as impossible.
 * @property lostLines events whose sequence number was missing when a later one arrived (a gap).
 *   Includes events that were recovered later by a resend. From [TrackerStats.lostEvents].
 * @property reconnects how often the connection was opened again after it was lost.
 * @property deviceRestarts how often the device reported a new boot ID. From [TrackerStats.restarts].
 * @property missingValues events that were lost and could not be recovered. From [TrackerStats.missingEvents].
 */
data class DeviceCounters(
    val valuesReceived: Long = 0,
    val outsideRange: Long = 0,
    val infoMessages: Long = 0,
    val warnMessages: Long = 0,
    val errorMessages: Long = 0,
    val brokenLines: Long = 0,
    val lostLines: Long = 0,
    val reconnects: Long = 0,
    val deviceRestarts: Long = 0,
    val missingValues: Long = 0,
) {
    /** An accepted data event. [min] and [max] are the normal range from HELLO. */
    fun onData(value: Double, min: Double, max: Double): DeviceCounters = copy(
        valuesReceived = valuesReceived + 1,
        outsideRange = if (value !in min..max) outsideRange + 1 else outsideRange,
    )

    /** An accepted status event. */
    fun onStatus(level: StatusLevel): DeviceCounters = when (level) {
        StatusLevel.INFO -> copy(infoMessages = infoMessages + 1)
        StatusLevel.WARN -> copy(warnMessages = warnMessages + 1)
        StatusLevel.ERROR -> copy(errorMessages = errorMessages + 1)
    }

    /** A line that was broken or rejected. */
    fun onBrokenLine(): DeviceCounters = copy(brokenLines = brokenLines + 1)

    fun onReconnect(): DeviceCounters = copy(reconnects = reconnects + 1)

    /** Takes lost, missing and restart counts from the sequence tracker, which is their single source. */
    fun withTrackerStats(stats: TrackerStats): DeviceCounters = copy(
        lostLines = stats.lostEvents,
        missingValues = stats.missingEvents,
        deviceRestarts = stats.restarts,
    )
}
