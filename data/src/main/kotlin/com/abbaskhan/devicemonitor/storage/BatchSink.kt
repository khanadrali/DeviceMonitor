package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.device.RecordItem

/**
 * Where the writer puts a batch of items. [DeviceMonitorDatabase] is the real one; tests use a fake.
 * Must write ALL items or NONE (one transaction) and throw if it cannot.
 */
fun interface BatchSink {
    fun write(sessionId: Long, items: List<RecordItem>)
}
