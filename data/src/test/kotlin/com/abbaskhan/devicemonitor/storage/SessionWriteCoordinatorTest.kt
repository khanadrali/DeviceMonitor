package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.device.EventItem
import com.abbaskhan.devicemonitor.device.RecordItem
import com.abbaskhan.devicemonitor.protocol.DataEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private class FakeSink : BatchSink {
    val batches = CopyOnWriteArrayList<List<RecordItem>>()
    @Volatile var failing = false
    @Volatile var gate: CountDownLatch? = null

    override fun write(sessionId: Long, items: List<RecordItem>) {
        gate?.await()
        if (failing) throw IllegalStateException("disk full")
        batches += items.toList()
    }

    fun writtenSeqs(): List<Long> = batches.flatten().map { (it as EventItem).event.seq }
}

class SessionWriteCoordinatorTest {

    private val fast = SessionWriteCoordinator.Config(flushIntervalMs = 20.milliseconds, maxBatch = 500, queueCapacity = 10_000, retryDelayMs = 10.milliseconds)

    private fun item(seq: Long) = EventItem("DEV-01", "A", DataEvent(seq, seq, 50.0))

    @Test
    fun `the commit callback runs only after the batch was written`() = runBlocking {
        val sink = FakeSink()
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, fast)
        val writtenWhenCalled = CompletableDeferred<Int>()

        recorder.record(item(1)) { writtenWhenCalled.complete(sink.batches.sumOf { it.size }) }

        assertEquals(1, withTimeout(2_000.milliseconds) { writtenWhenCalled.await() })
        recorder.finish()
        scope.cancel()
    }

    @Test
    fun `items are written in order and in batches of at most the maximum`() = runBlocking {
        val sink = FakeSink()
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, fast)
        val last = CompletableDeferred<Unit>()

        for (s in 1L..1_200L) {
            recorder.record(item(s)) { if (s == 1_200L) last.complete(Unit) }
        }
        withTimeout(5_000.milliseconds) { last.await() }

        assertEquals((1L..1_200L).toList(), sink.writtenSeqs())
        assertTrue(sink.batches.all { it.size <= 500 }, "batch sizes: ${sink.batches.map { it.size }}")
        assertTrue(sink.batches.size >= 3)
        recorder.finish()
        scope.cancel()
    }

    @Test
    fun `a failing write is retried and nothing is confirmed until it works`() = runBlocking {
        val sink = FakeSink().apply { failing = true }
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, fast)
        val confirmed = CompletableDeferred<Unit>()

        recorder.record(item(1)) { confirmed.complete(Unit) }
        withTimeout(2_000.milliseconds) { while (recorder.storageError.value == null) delay(5.milliseconds) }
        assertEquals("disk full", recorder.storageError.value)
        assertFalse(confirmed.isCompleted, "confirmed although nothing was written")

        sink.failing = false
        withTimeout(2_000.milliseconds) { confirmed.await() }
        assertNull(recorder.storageError.value)
        assertEquals(listOf(1L), sink.writtenSeqs())
        recorder.finish()
        scope.cancel()
    }

    @Test
    fun `a slow disk stops the senders instead of losing data`() = runBlocking {
        val sink = FakeSink()
        val gate = CountDownLatch(1)
        sink.gate = gate
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, SessionWriteCoordinator.Config(flushIntervalMs = 10.milliseconds, maxBatch = 1, queueCapacity = 2, retryDelayMs = 10.milliseconds))
        val sent = AtomicInteger()

        val sender = launch(Dispatchers.Default) {
            for (s in 1L..10L) {
                recorder.record(item(s))
                sent.incrementAndGet()
            }
        }
        delay(300.milliseconds)
        assertTrue(sent.get() in 1..4, "the sender should be held back, but sent ${sent.get()}")

        gate.countDown()
        withTimeout(3_000.milliseconds) { sender.join() }
        assertTrue(recorder.finish())
        assertEquals((1L..10L).toList(), sink.writtenSeqs())
        scope.cancel()
    }

    @Test
    fun `finish writes everything that is still queued`() = runBlocking {
        val sink = FakeSink()
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, fast)

        for (s in 1L..50L) recorder.record(item(s))

        assertTrue(recorder.finish())
        assertEquals((1L..50L).toList(), sink.writtenSeqs())
        scope.cancel()
    }

    @Test
    fun `finish gives up when the storage does not answer`() = runBlocking {
        val sink = FakeSink()
        val gate = CountDownLatch(1)
        sink.gate = gate
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, fast)

        recorder.record(item(1))
        delay(100.milliseconds)

        assertFalse(recorder.finish(timeoutMs = 200.milliseconds))
        gate.countDown()
        scope.cancel()
    }

    @Test
    fun `nothing can be recorded after finish`() = runBlocking {
        val sink = FakeSink()
        val scope = CoroutineScope(Job())
        val recorder = SessionWriteCoordinator(sink, 1, scope, fast)
        recorder.finish()

        assertFailsWith<IllegalStateException> { recorder.record(item(1)) }
        scope.cancel()
    }
}
