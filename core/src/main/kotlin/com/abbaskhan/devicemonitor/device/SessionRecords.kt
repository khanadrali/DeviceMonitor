package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.protocol.DeviceEvent

/** Things that are written to the session storage (FR-12). */
sealed interface RecordItem {
    val deviceId: String
}

/** Description of the device, from its first HELLO. */
data class DeviceInfoItem(override val deviceId: String, val type: String, val unit: String, val min: Double, val max: Double) : RecordItem

/** A data value or status message. [boot] tells which run of the device it belongs to. */
data class EventItem(override val deviceId: String, val boot: String, val event: DeviceEvent) : RecordItem

/** Events that are missing for good, with the reason. */
data class MissingItem(override val deviceId: String, val range: MissingRange, val atMs: Long) : RecordItem

data class RestartItem(override val deviceId: String, val oldBoot: String, val newBoot: String, val atMs: Long) : RecordItem

/** A connection that was open and ended. [cause] is a short text for people. */
data class DisconnectItem(override val deviceId: String, val atMs: Long, val cause: String) : RecordItem

/** The storage as the worker sees it. The SQLite writer implements it (data module). */
interface SessionRecordSink {
    /**
     * Hands an item over for writing. Must SUSPEND while storage is too slow: this is the backpressure that
     * stops the worker from reading more than it can store.
     * [onCommitted] is called, from any thread, once the item is safely written. Only then may the worker ACK it.
     */
    suspend fun record(item: RecordItem, onCommitted: () -> Unit = {})
}
