package com.abbaskhan.devicemonitor.core.protocol

/**
 * Importance of a status message. The protocol knows exactly these three levels.
 * Each level has its own counter on the device detail screen.
 */
enum class StatusLevel {
    /** Normal information, for example a finished self test. */
    INFO,

    /** Something needs attention, for example a sensor that needs calibration. */
    WARN,

    /** Something went wrong, for example a sensor fault or discarded events. */
    ERROR,
}

/**
 * Result of parsing one line. Parsing never throws; bad input becomes [Broken].
 * The type is sealed, so a `when` over it must handle every case and no result can be forgotten.
 */
sealed interface ParsedLine

/**
 * An event sent by a device. Data events and status events share one sequence,
 * so the sequence tracker can treat both kinds in the same way.
 */
sealed interface DeviceEvent : ParsedLine {
    /**
     * Sequence number of the event: 1, 2, 3, ... one per event, shared by data and status lines.
     * It starts again at 1 after a device restart. Gaps show lost events, repeats show duplicates.
     */
    val seq: Long

    /**
     * Time of the event in milliseconds since 1970 (Unix epoch), as measured by the device's own clock.
     * It can differ from the clock of this computer.
     */
    val timestampMs: Long
}

/**
 * One measurement. Protocol line: `D;seq;timestamp;value`.
 *
 * @property seq sequence number of this event (see [DeviceEvent.seq]).
 * @property timestampMs time of the measurement in milliseconds since 1970, device clock.
 * @property value the measured value in the unit given by [Hello.unit], for example 51.7 (kPa).
 *   The device always sends exactly one decimal.
 */
data class DataEvent(
    override val seq: Long,
    override val timestampMs: Long,
    val value: Double,
) : DeviceEvent

/**
 * A status message from the device. Protocol line: `S;seq;timestamp;level;code;message`.
 *
 * @property seq sequence number of this event (see [DeviceEvent.seq]).
 * @property timestampMs time of the message in milliseconds since 1970, device clock.
 * @property level importance of the message: [StatusLevel.INFO], [StatusLevel.WARN] or [StatusLevel.ERROR].
 * @property code short upper-case name of what happened, for example `SENSOR_DRIFT` or `BUFFER_OVERFLOW`.
 *   It is a string and not an enum, because the protocol list of codes is open: an unknown code
 *   must still be accepted and counted.
 * @property message readable text for people, for example "Sensor needs calibration".
 *   It may contain semicolons.
 */
data class StatusEvent(
    override val seq: Long,
    override val timestampMs: Long,
    val level: StatusLevel,
    val code: String,
    val message: String,
) : DeviceEvent

/**
 * The first line of every connection, which describes the device.
 * Protocol line: `HELLO;id=...;type=...;unit=...;rate=...;min=...;max=...;boot=...;next=...;buffer=...`.
 * It is not a [DeviceEvent], because it has no sequence number.
 *
 * @property id name of the device, for example `DEV-01`.
 * @property type what the device measures, for example `PRESSURE`.
 * @property unit unit of the measured values, for example `kPa`.
 * @property rate how many values per second the device sends, for example 50.
 * @property min lower limit of the normal range. A value below it counts as outside the range.
 * @property max upper limit of the normal range. A value above it counts as outside the range.
 * @property boot ID of the current run of the device. It is text, not a number. A different
 *   boot ID than before means that the device restarted.
 * @property next sequence number of the first event the device sends on this connection.
 *   After a reconnect it is the first event that was not confirmed yet.
 * @property bufferSize how many unconfirmed events the device can keep. When it is full,
 *   the device discards the oldest events. In the protocol line this field is called `buffer`.
 */
data class Hello(
    val id: String,
    val type: String,
    val unit: String,
    val rate: Int,
    val min: Double,
    val max: Double,
    val boot: String,
    val next: Long,
    val bufferSize: Int,
) : ParsedLine

/**
 * Where one device can be reached. Taken from one entry like `DEV-01:7001` in the discovery answer.
 *
 * @property id name of the device, for example `DEV-01`.
 * @property port TCP port of the device on this computer, for example 7001.
 */
data class DeviceEndpoint(val id: String, val port: Int)

/**
 * Answer of the discovery service on port 7000. Protocol line: `DEVICES;DEV-01:7001;DEV-02:7002;...`.
 *
 * @property devices all devices found. An empty list is valid and means
 *   "discovery worked, but there are no devices". It is not an error.
 */
data class Discovery(val devices: List<DeviceEndpoint>) : ParsedLine

/**
 * A line that does not match the protocol exactly. It is a normal value and not an exception,
 * so the read loop continues and the broken line can be counted.
 *
 * @property raw the line as received, shortened to at most 200 characters to keep memory bounded.
 * @property reason short explanation of why the line was rejected, for logs and tests.
 */
data class Broken(val raw: String, val reason: String) : ParsedLine