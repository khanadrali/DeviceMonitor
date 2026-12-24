package com.abbaskhan.devicemonitor.net

import com.abbaskhan.devicemonitor.device.ReadResult
import com.abbaskhan.devicemonitor.protocol.LineParser
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Reads text lines from a socket with a hard limit on memory (NFR-02). Blocking: call it from an IO thread.
 *
 *  - A line is everything up to `\n`. A `\r` before it stays in the text; the parser removes it.
 *  - At most [MAX_LINE_BYTES] bytes of a line are kept. A longer line is skipped up to its newline and returned as
 *    [OVERSIZE_LINE], which the parser is guaranteed to reject, so it is counted as a broken line and reading
 *    continues with the next line.
 *  - The time limit is a deadline for the whole call. A device that sends one byte at a time without a newline
 *    cannot keep the caller waiting longer than the limit.
 *  - A partial line is kept between calls. After a [ReadResult.Timeout] the rest of the line is still read correctly.
 *  - Bytes are decoded as UTF-8. Invalid bytes become replacement characters and never throw; the parser then
 *    rejects the line.
 *
 * A socket error (connection reset) is thrown as an IOException. Not thread-safe.
 */
internal class LineReader(private val socket: Socket) {

    private val input = socket.getInputStream()
    private val buffer = ByteArray(8_192)
    private var pos = 0
    private var limit = 0
    private val line = ByteArray(MAX_LINE_BYTES)
    private var lineLength = 0
    private var overflow = false

    // timeoutMs for reading the line depends on the case
    fun read(timeoutMs: Long): ReadResult {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000
        while (true) {
            if (pos == limit) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMs <= 0) return ReadResult.Timeout
                socket.soTimeout = minOf(remainingMs, Int.MAX_VALUE.toLong()).toInt() // socket.soTimeout is in ms
                val n = try {
                    input.read(buffer)
                } catch (_: SocketTimeoutException) {
                    return ReadResult.Timeout
                }
                if (n < 0) return ReadResult.Closed // a half-received line is dropped; the device sends it again
                pos = 0
                limit = n
            }
            val b = buffer[pos++]
            if (b == NEWLINE) {
                val text = if (overflow) OVERSIZE_LINE else String(line, 0, lineLength, Charsets.UTF_8)
                lineLength = 0
                overflow = false
                return ReadResult.Line(text)
            }
            if (lineLength < line.size) line[lineLength++] = b else overflow = true
        }
    }

    companion object {
        /** A valid line has at most [LineParser.MAX_LINE_LENGTH] characters, which is at most 4 bytes each in UTF-8. */
        const val MAX_LINE_BYTES = LineParser.MAX_LINE_LENGTH * 4

        /** Returned for a line that was too long. Longer than the limit, so the parser rejects it. */
        val OVERSIZE_LINE: String = "?".repeat(LineParser.MAX_LINE_LENGTH + 1)

        private const val NEWLINE = '\n'.code.toByte()
    }
}
