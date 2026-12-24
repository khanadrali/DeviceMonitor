package com.abbaskhan.devicemonitor.core.protocol

/**
 * Status codes our logic reacts to. The protocol list of codes is open, so
 * [StatusEvent.code] stays a String; these are only the names we depend on.
 */
object DeviceStatusCodes {
    const val BUFFER_OVERFLOW = "BUFFER_OVERFLOW"
    const val RESEND_UNAVAILABLE = "RESEND_UNAVAILABLE"
    const val PROTOCOL_ERROR = "PROTOCOL_ERROR"
}
