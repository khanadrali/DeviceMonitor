package com.abbaskhan.devicemonitor.device

import com.abbaskhan.devicemonitor.core.device.MissingRange
import com.abbaskhan.devicemonitor.core.device.MissingReason
import com.abbaskhan.devicemonitor.core.device.PersistAction
import com.abbaskhan.devicemonitor.core.device.RecordMissing
import com.abbaskhan.devicemonitor.core.device.RecordRestart
import com.abbaskhan.devicemonitor.core.device.Rejected
import com.abbaskhan.devicemonitor.core.device.SendResend
import com.abbaskhan.devicemonitor.core.device.SequenceTracker
import com.abbaskhan.devicemonitor.core.device.Store
import com.abbaskhan.devicemonitor.core.device.TrackerAction
import com.abbaskhan.devicemonitor.core.device.TrackerStats
import com.abbaskhan.devicemonitor.core.protocol.DataEvent
import com.abbaskhan.devicemonitor.core.protocol.Hello
import com.abbaskhan.devicemonitor.core.protocol.StatusEvent
import com.abbaskhan.devicemonitor.core.protocol.StatusLevel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SequenceTrackerTest {

    private fun hello(boot: String = "A", next: Long = 1, buffer: Int = 3000) =
        Hello("DEV-01", "PRESSURE", "kPa", 50, 40.0, 60.0, boot, next, buffer)

    private fun data(seq: Long) = DataEvent(seq, seq * 20, 50.0)

    private fun status(seq: Long, code: String, message: String) =
        StatusEvent(seq, seq * 20, StatusLevel.INFO, code, message)

    private fun newTracker(h: Hello = hello()): SequenceTracker {
        val t = SequenceTracker()
        t.onHello(h, 0)
        return t
    }

    private fun List<TrackerAction>.stored() = filterIsInstance<Store>().map { it.event.seq }
    private fun List<TrackerAction>.resends() = filterIsInstance<SendResend>()
    private fun List<TrackerAction>.missing() = filterIsInstance<RecordMissing>().map { it.range }
    private fun List<TrackerAction>.lastTicket() = filterIsInstance<PersistAction>().last().ticket

    // ---- accept, duplicate, gap ----

    @Test
    fun `events in order are accepted`() {
        val t = newTracker()
        for (s in 1L..3L) {
            val a = t.onEvent(data(s), 0)
            assertEquals(listOf(s), a.stored())
            assertTrue(a.resends().isEmpty())
        }
        assertEquals(TrackerStats(0, 0, 0, 0, 0), t.stats)
    }

    @Test
    fun `duplicate is ignored and counted once`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(2), 0)
        assertTrue(t.onEvent(data(2), 0).isEmpty())
        assertEquals(1L, t.stats.duplicateEvents)
    }

    @Test
    fun `gap is stored beyond the hole and a resend is requested`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(2), 0)
        val a = t.onEvent(data(4), 0)
        assertEquals(listOf(4L), a.stored())
        assertEquals(listOf(SendResend(3, 3)), a.resends())
        assertEquals(1L, t.stats.lostEvents)
        assertEquals(1L, t.openGapEvents)
    }

    @Test
    fun `gap is filled when the event arrives later`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(2), 0)
        t.onEvent(data(4), 0)
        val a = t.onEvent(data(3), 0)
        assertEquals(listOf(3L), a.stored())
        assertEquals(1L, t.stats.recoveredEvents)
        assertEquals(0L, t.openGapEvents)
    }

    @Test
    fun `a gap filled in the middle is split`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        val a = t.onEvent(data(5), 0)
        assertEquals(listOf(SendResend(2, 4)), a.resends())
        assertEquals(3L, t.stats.lostEvents)
        t.onEvent(data(3), 0)
        assertEquals(2L, t.openGapEvents)
        assertEquals(1L, t.stats.recoveredEvents)
    }

    // ---- ACK rules ----

    @Test
    fun `ack only after the events are committed`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        val t2 = t.onEvent(data(2), 0).lastTicket()
        val t3 = t.onEvent(data(3), 0).lastTicket()
        assertNull(t.nextAck())
        t.onResolveTickets(t2)
        assertEquals(2L, t.nextAck())
        assertNull(t.nextAck())
        t.onResolveTickets(t3)
        assertEquals(3L, t.nextAck())
    }

    @Test
    fun `ack does not jump over an open gap`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(2), 0)
        val t4 = t.onEvent(data(4), 0).lastTicket()
        t.onResolveTickets(t4)
        assertEquals(2L, t.nextAck())
        val t3 = t.onEvent(data(3), 0).lastTicket()
        t.onResolveTickets(t3)
        assertEquals(4L, t.nextAck())
    }

    // ---- retries and missing ----

    @Test
    fun `gap is retried and finally recorded as missing`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        val first = t.onEvent(data(3), 0)
        assertEquals(listOf(SendResend(2, 2)), first.resends())
        assertTrue(t.onTick(1_999).isEmpty())
        assertEquals(listOf(SendResend(2, 2)), t.onTick(2_000))
        assertEquals(listOf(SendResend(2, 2)), t.onTick(4_000))
        val last = t.onTick(6_000)
        assertEquals(listOf(MissingRange("A", 2, 2, MissingReason.RETRIES_EXHAUSTED)), last.missing())
        assertEquals(1L, t.stats.missingEvents)
        assertEquals(0L, t.openGapEvents)
        t.onResolveTickets(last.lastTicket())
        assertEquals(3L, t.nextAck())
    }

    @Test
    fun `resend unavailable from the device makes the range missing at once`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(4), 0) // gap 2..3
        val a = t.onEvent(status(5, "RESEND_UNAVAILABLE", "Events 2-3 are no longer available."), 0)
        assertEquals(listOf(MissingRange("A", 2, 3, MissingReason.RESEND_UNAVAILABLE)), a.missing())
        assertEquals(2L, t.stats.missingEvents)
        assertEquals(0L, t.openGapEvents)
        assertEquals(listOf(5L), a.stored()) // the status message itself is also an event
    }

    @Test
    fun `buffer overflow only affects the part of the gap it covers`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(6), 0) // gap 2..5
        val a = t.onEvent(status(7, "BUFFER_OVERFLOW", "Events 1-3 discarded."), 0)
        assertEquals(listOf(MissingRange("A", 2, 3, MissingReason.BUFFER_OVERFLOW)), a.missing())
        assertEquals(2L, t.openGapEvents) // 4..5 still open
    }

    // ---- hello, restart, reconnect ----

    @Test
    fun `restart records the open gaps and an unknown range, then numbering starts again`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(2), 0)
        t.onEvent(data(4), 0) // gap 3
        val a = t.onHello(hello(boot = "B"), 10)
        assertEquals(
            listOf(
                MissingRange("A", 3, 3, MissingReason.DEVICE_RESTART),
                MissingRange("A", 5, null, MissingReason.DEVICE_RESTART),
            ),
            a.missing(),
        )
        assertEquals(1, a.filterIsInstance<RecordRestart>().size)
        assertEquals(1L, t.stats.restarts)
        val e = t.onEvent(data(1), 20) // seq 1 of the new run is not a duplicate
        assertEquals(listOf(1L), e.stored())
        assertEquals(0L, t.stats.duplicateEvents)
        assertNull(t.nextAck())
    }

    @Test
    fun `reconnect to the same run replays old events as duplicates`() {
        val t = newTracker()
        for (s in 1L..3L) t.onEvent(data(s), 0)
        val a = t.onHello(hello(boot = "A", next = 2), 100)
        assertTrue(a.isEmpty())
        assertTrue(t.onEvent(data(2), 100).isEmpty())
        assertTrue(t.onEvent(data(3), 100).isEmpty())
        assertEquals(listOf(4L), t.onEvent(data(4), 100).stored())
        assertEquals(2L, t.stats.duplicateEvents)
        assertEquals(0L, t.stats.restarts)
    }

    @Test
    fun `reconnect where the device lost events we never received`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(2), 0)
        val a = t.onHello(hello(boot = "A", next = 10), 100)
        assertEquals(listOf(MissingRange("A", 3, 9, MissingReason.RESEND_UNAVAILABLE)), a.missing())
        assertEquals(7L, t.stats.lostEvents)
        assertEquals(7L, t.stats.missingEvents)
    }

    @Test
    fun `first connection may start above 1 without counting losses`() {
        val t = newTracker(hello(next = 100))
        val a = t.onEvent(data(100), 0)
        assertEquals(listOf(100L), a.stored())
        assertTrue(a.resends().isEmpty())
        assertEquals(0L, t.stats.lostEvents)
        assertNull(t.nextAck())
        t.onResolveTickets(a.lastTicket())
        assertEquals(100L, t.nextAck())
    }

    // ---- protection against damaged numbers ----

    @Test
    fun `a sequence number far beyond the device buffer is rejected`() {
        val t = newTracker(hello(buffer = 100))
        t.onEvent(data(1), 0)
        val a = t.onEvent(data(5_000), 0)
        assertIs<Rejected>(a.single())
        val b = t.onEvent(data(2), 0)
        assertEquals(listOf(2L), b.stored())
        assertTrue(b.resends().isEmpty())
    }

    @Test
    fun `event before hello is rejected`() {
        assertIs<Rejected>(SequenceTracker().onEvent(data(1), 0).single())
    }

    // ---- the main invariant (NFR-01) ----

    @Test
    fun `every sequence number is stored or recorded as missing`() {
        val random = Random(1)
        val t = newTracker()
        val stored = HashSet<Long>()
        val covered = HashSet<Long>()

        fun collect(actions: List<TrackerAction>) {
            for (a in actions) {
                when (a) {
                    is Store -> assertTrue(stored.add(a.event.seq), "stored twice: ${a.event.seq}")
                    is RecordMissing -> {
                        val end = a.range.toSeq
                        if (end != null) {
                            for (s in a.range.fromSeq..end) assertTrue(covered.add(s), "missing twice: $s")
                        }
                    }
                    else -> {}
                }
            }
        }

        var maxSeen = 0L
        for (seq in 1L..2_000L) {
            if (random.nextInt(100) < 15) continue // this line is lost
            val copies = if (random.nextInt(100) < 10) 2 else 1 // some arrive twice
            repeat(copies) { collect(t.onEvent(data(seq), seq * 20)) }
            maxSeen = seq
        }
        var now = 2_000L * 20
        repeat(6) {
            now += 2_000
            collect(t.onTick(now))
        }

        assertEquals(0L, t.openGapEvents)
        for (s in 1L..maxSeen) assertTrue(s in stored || s in covered, "hole at $s")
        assertTrue(stored.intersect(covered).isEmpty())
        val st = t.stats
        assertEquals(st.lostEvents, st.recoveredEvents + st.missingEvents + t.openGapEvents)
    }

    // ---- session end ----

    @Test
    fun `a gap that is still open at the end of the session is declared missing`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        t.onEvent(data(3), 10) // seq 2 is missing, the resend is not answered yet

        val a = t.closeOpenGaps()

        assertEquals(listOf(MissingRange("A", 2, 2, MissingReason.SESSION_ENDED)), a.missing())
        assertEquals(1L, t.stats.missingEvents)
        assertTrue(t.closeOpenGaps().isEmpty()) // nothing is declared twice
    }

    @Test
    fun `closing without open gaps does nothing`() {
        val t = newTracker()
        t.onEvent(data(1), 0)
        assertTrue(t.closeOpenGaps().isEmpty())
    }
}