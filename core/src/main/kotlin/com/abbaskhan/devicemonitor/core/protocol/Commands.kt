package com.abbaskhan.devicemonitor.core.protocol

/** Builds the command lines the app sends to a device (each ends with a newline). */
object Commands {
    fun ack(seq: Long): String {
        require(seq >= 1) { "seq must be >= 1" }
        return "ACK;$seq\n"
    }

    fun resend(from: Long, to: Long): String {
        require(from in 1..to) { "need 1 <= from <= to" }
        return "RESEND;$from;$to\n"
    }
}
