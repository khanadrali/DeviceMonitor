package com.abbaskhan.devicemonitor.core.device

import com.abbaskhan.devicemonitor.core.protocol.DeviceEvent
import com.abbaskhan.devicemonitor.core.protocol.Hello
import com.abbaskhan.devicemonitor.core.protocol.DeviceStatusCodes
import com.abbaskhan.devicemonitor.core.protocol.StatusEvent

/** Why events are missing for good. */
enum class MissingReason {
    RESEND_UNAVAILABLE,
    BUFFER_OVERFLOW,
    RETRIES_EXHAUSTED,
    DEVICE_RESTART,
    SESSION_ENDED,
}

/**
 * A range of events that are missing and will not come back.
 * @property toSeq last missing sequence number, or null when the size is unknown
 *   (events lost in a device restart: the device does not say how many).
 */
data class MissingRange(val boot: String, val fromSeq: Long, val toSeq: Long?, val reason: MissingReason)

/** What the caller must do after giving the tracker an input. */
sealed interface TrackerAction

/** Actions that must be written to storage. Call [SequenceTracker.onResolveTickets] with the ticket once written. */
sealed interface PersistAction : TrackerAction {
    val ticket: Long
}

data class Store(val boot: String, val event: DeviceEvent, override val ticket: Long) : PersistAction
data class RecordMissing(val range: MissingRange, override val ticket: Long) : PersistAction
data class RecordRestart(val oldBoot: String, val newBoot: String, override val ticket: Long) : PersistAction

/** Send `RESEND;from;to` to the device. */
data class SendResend(val from: Long, val to: Long) : TrackerAction

/** The event cannot be right (for example a sequence number far beyond anything possible). Count it as a broken line. */
data class Rejected(val reason: String) : TrackerAction

/**
 * Counters kept by the tracker.
 * Invariant: lostEvents == recoveredEvents + missingEvents + events in open gaps.
 */
data class TrackerStats(
    val lostEvents: Long,
    val recoveredEvents: Long,
    val duplicateEvents: Long,
    val missingEvents: Long,
    val restarts: Long,
)

/**
 * Follows the sequence numbers of ONE device during a session and decides what to do with each event.
 * Pure logic: no sockets, no clock (time is passed in), no storage. Not thread-safe: use it from the
 * coroutine of its device only.
 *
 * Rules:
 *  - seq is the next one: accept.
 *  - seq is higher than expected: accept, remember the hole as a gap, ask for a resend.
 *  - seq fills a gap: accept (recovered).
 *  - any other lower seq: duplicate, ignore.
 *  - gap not filled after [Config.maxResendAttempts] requests: record as missing.
 *  - HELLO with a new boot ID: device restarted, start again at the new numbers.
 *  - ACK only up to the highest sequence number where everything below is stored or recorded as missing
 *    AND already written to storage (see [onResolveTickets], [nextAck]).
 */
class SequenceTracker(private val config: Config = Config()) {

    data class Config(val maxResendAttempts: Int = 3, val resendIntervalMs: Long = 2_000)

    private data class Gap(val from: Long, val to: Long, val attempts: Int, val lastRequestMs: Long) {
        val size: Long get() = to - from + 1
    }

    private var boot: String? = null
    private var highestSequence = 0L
    private var bufferSize = Long.MAX_VALUE / 4
    private val gaps = ArrayList<Gap>()

    private var ticketCounter = 0L
    private val pendingTickets = ArrayDeque<Pair<Long, Long>>() // (ticket, resolved-up-to at that time)
    private var lastAckSent = 0L

    /** Highest sequence number that may be confirmed with ACK: resolved AND committed. */
    var ackableSeq = 0L
        private set

    private var lostEvents = 0L
    private var recoveredEvents = 0L
    private var duplicatesEvents = 0L
    private var missingEvents = 0L
    private var restartEvents = 0L

    val stats: TrackerStats
        get() = TrackerStats(lostEvents, recoveredEvents, duplicatesEvents, missingEvents, restartEvents)

    /** Number of events in gaps that are still open (not recovered, not yet declared missing). */
    val openGapEvents: Long
        get() = gaps.sumOf { it.size }

    /** Call for every HELLO line, on the first connection and after every reconnect. */
    fun onHello(hello: Hello, nowMs: Long): List<TrackerAction> {
        val out = ArrayList<TrackerAction>()
        val oldBoot = boot
        bufferSize = hello.bufferSize.toLong()

        if (oldBoot == null) {
            // First connection. Events before hello.next were confirmed earlier, they are not lost.
            boot = hello.boot
            highestSequence = hello.next - 1
            ackableSeq = highestSequence
            lastAckSent = highestSequence
        } else if (oldBoot != hello.boot) {
            // The device restarted: its unconfirmed events are gone and numbering starts again.
            restartEvents++
            declareMissing(1, Long.MAX_VALUE, MissingReason.DEVICE_RESTART, out)
            out += RecordMissing(MissingRange(oldBoot, highestSequence + 1, null, MissingReason.DEVICE_RESTART), nextTicket())
            out += RecordRestart(oldBoot, hello.boot, nextTicket())
            pendingTickets.clear()
            boot = hello.boot
            highestSequence = hello.next - 1
            ackableSeq = highestSequence
            lastAckSent = highestSequence
        } else {
            // Reconnect to the same run. The device sends its unconfirmed events again from hello.next. has some missing event after reconnect
            if (hello.next > highestSequence + 1) {
                // The device no longer has events we never received.
                declareMissing(1, hello.next - 1, MissingReason.RESEND_UNAVAILABLE, out)
                val n = hello.next - 1 - highestSequence
                lostEvents += n
                missingEvents += n
                out += RecordMissing(
                    MissingRange(oldBoot, highestSequence + 1, hello.next - 1, MissingReason.RESEND_UNAVAILABLE),
                    nextTicket(),
                )
                highestSequence = hello.next - 1
            }
            lastAckSent = hello.next - 1 // the device only knows our ACKs up to here
            gaps.replaceAll { it.copy(lastRequestMs = nowMs) }
        }
        registerPendingTicket(out)
        return out
    }

    /** Call for every valid data or status line. */
    fun onEvent(event: DeviceEvent, nowMs: Long): List<TrackerAction> {
        val currentBoot = boot ?: return listOf(Rejected("event before HELLO"))
        val seq = event.seq
        // The device cannot hold more than bufferSize unconfirmed events, so a bigger jump means a damaged number.
        if (seq > highestSequence + bufferSize) return listOf(Rejected("sequence number jumps too far ahead"))

        val out = ArrayList<TrackerAction>()
        if (seq > highestSequence) {
            if (seq > highestSequence + 1) {
                val gap = Gap(highestSequence + 1, seq - 1, attempts = 1, lastRequestMs = nowMs)
                gaps += gap
                lostEvents += gap.size
                out += SendResend(gap.from, gap.to)
            }
            highestSequence = seq
        } else if (fillGap(seq)) {
            recoveredEvents++
        } else {
            duplicatesEvents++
            return emptyList()
        }

        out += Store(currentBoot, event, nextTicket())
        if (event is StatusEvent) interpretStatus(event, out)
        registerPendingTicket(out)
        return out
    }

    /** Call regularly (for example every 200 ms) while connected, to retry resends and give up in time. */
    fun onTick(nowMs: Long): List<TrackerAction> {
        val out = ArrayList<TrackerAction>()
        val exhausted = ArrayList<Gap>()
        for (i in gaps.indices) {
            val g = gaps[i]
            if (nowMs - g.lastRequestMs < config.resendIntervalMs) continue
            if (g.attempts >= config.maxResendAttempts) {
                exhausted += g
            } else {
                gaps[i] = g.copy(attempts = g.attempts + 1, lastRequestMs = nowMs)
                out += SendResend(g.from, g.to)
            }
        }
        for ((from, to) in exhausted) declareMissing(from, to, MissingReason.RETRIES_EXHAUSTED, out)
        registerPendingTicket(out)
        return out
    }

    /**
     * Call when the session ends (Stop, or the app closes). Every gap that is still open is declared missing
     * with [MissingReason.SESSION_ENDED], so that no hole in the stored numbers is left unexplained.
     */
    fun closeOpenGaps(): List<TrackerAction> {
        val out = ArrayList<TrackerAction>()
        if (gaps.isNotEmpty()) declareMissing(0, Long.MAX_VALUE, MissingReason.SESSION_ENDED, out)
        registerPendingTicket(out)
        return out
    }

    /** The storage writer reports that everything up to this ticket is written. */
    fun onResolveTickets(ticket: Long) {
        while (pendingTickets.isNotEmpty() && pendingTickets.first().first <= ticket) {
            ackableSeq = maxOf(ackableSeq, pendingTickets.removeFirst().second)
        }
    }

    /** Returns the sequence number to send with `ACK;seq`, or null if there is nothing new to confirm. */
    fun nextAck(): Long? {
        if (ackableSeq <= lastAckSent) return null
        lastAckSent = ackableSeq
        return ackableSeq
    }

    // ---- internals ----

    private fun nextTicket(): Long = ++ticketCounter

    /** Highest seq where every event up to it is received or declared missing. */
    private fun resolvedUpTo(): Long = if (gaps.isEmpty()) highestSequence else gaps[0].from - 1

    /** Remember what may be confirmed once the last write of this call is committed. */
    private fun registerPendingTicket(out: List<TrackerAction>) {
        val last = out.filterIsInstance<PersistAction>().lastOrNull() ?: return
        pendingTickets.addLast(last.ticket to resolvedUpTo())
    }

    /** Removes seq from the open gaps. Returns false if seq is not inside a gap. */
    private fun fillGap(seq: Long): Boolean {
        val i = gaps.indexOfFirst { seq >= it.from && seq <= it.to }
        if (i < 0) return false
        val g = gaps.removeAt(i)
        var at = i
        if (g.from < seq) gaps.add(at++, g.copy(to = seq - 1))
        if (seq < g.to) gaps.add(at, g.copy(from = seq + 1))
        return true
    }

    /** Turns the part of the open gaps inside [a, b] into missing ranges. */
    private fun declareMissing(a: Long, b: Long, reason: MissingReason, out: MutableList<TrackerAction>) {
        val currentBoot = boot ?: return
        val updated = ArrayList<Gap>()
        for (g in gaps) {
            val lo = maxOf(a, g.from)
            val hi = minOf(b, g.to)
            if (lo > hi) {
                updated += g
                continue
            }
            if (g.from < lo) updated += g.copy(to = lo - 1)
            out += RecordMissing(MissingRange(currentBoot, lo, hi, reason), nextTicket())
            missingEvents += hi - lo + 1
            if (hi < g.to) updated += g.copy(from = hi + 1)
        }
        gaps.clear()
        gaps.addAll(updated)
    }

    /** The device tells us itself which events it discarded or cannot resend. */
    private fun interpretStatus(e: StatusEvent, out: MutableList<TrackerAction>) {
        val reason = when (e.code) {
            DeviceStatusCodes.BUFFER_OVERFLOW -> MissingReason.BUFFER_OVERFLOW
            DeviceStatusCodes.RESEND_UNAVAILABLE -> MissingReason.RESEND_UNAVAILABLE
            else -> return
        }
        val m = RANGE.find(e.message) ?: return
        val a = m.groupValues[1].toLong()
        val b = m.groupValues[2].toLong()
        if (a <= b) declareMissing(a, b, reason, out)
    }

    private companion object {
        val RANGE = Regex("Events ([0-9]{1,18})-([0-9]{1,18})")
    }
}