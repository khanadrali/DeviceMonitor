package com.abbaskhan.devicemonitor.device


/**
 * Everything the screens show about one device. Immutable snapshot, published by the worker.
 *
 * @property type unit, min, max from the HELLO line. Null until the device has connected once.
 * @property currentValue the last value, or null while there is none (not connected yet, or reconnecting).
 * @property windowStats min, max and average of the last 30 seconds, or null if no value is inside it.
 * @property connectionError why the last connection ended or failed, shown to the user. Null while live.
 */
data class DeviceState(
    val id: String,
    val connection: DeviceConnectionState,
    val type: String? = null,
    val unit: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val currentValue: Double? = null,
    val windowStats: WindowStats? = null,
    val counters: DeviceCounters = DeviceCounters(),
    val connectionError: String? = null,
)
