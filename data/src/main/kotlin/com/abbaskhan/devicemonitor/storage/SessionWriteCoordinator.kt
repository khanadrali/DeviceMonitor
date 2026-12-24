package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.device.RecordItem
import com.abbaskhan.devicemonitor.device.SessionRecordSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The single writer of one session (DESIGN.md sections 3 and 4). All device workers hand their items to it.
 *
 *  - One writer thread, so there is no write contention.
 *  - Items are collected and written in ONE transaction every [Config.flushIntervalMs] or [Config.maxBatch] items
 *    (NFR-03). Only after the transaction is committed is each item's `onCommitted` called: that is the signal
 *    for the worker that it may ACK the event (FR-14, decision DR-1).
 *  - The queue is bounded. When it is full, [record] suspends, so a worker stops reading instead of losing data
 *    (backpressure). The device keeps unconfirmed events in its buffer meanwhile.
 *  - If a write fails (disk full, file locked), the SAME batch is retried every [Config.retryDelayMs],
 *    [storageError] shows the reason, and nothing is confirmed (A-18). Known limit: a batch that can never be written
 *    blocks the writer until [finish] gives up; this is why the data is validated before it gets here.
 */
class SessionWriteCoordinator(
    private val sink: BatchSink,
    private val sessionId: Long,
    scope: CoroutineScope,
    private val config: Config = Config(),
) : SessionRecordSink {

    data class Config(
        val flushIntervalMs: Duration = 200.milliseconds,
        val maxBatch: Int = 500,
        val queueCapacity: Int = 10_000,
        val retryDelayMs: Duration = 1_000.milliseconds,
    )

    private class Pending(val item: RecordItem, val onCommitted: () -> Unit)


    private val queue = Channel<Pending>(config.queueCapacity)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "session-writer-$sessionId").apply { isDaemon = true }
    }

    private val dispatcher = executor.asCoroutineDispatcher()
    private val writer: Job = scope.launch(dispatcher) { writeLoop() }

    /** Null while storage works. Otherwise, the reason of the last failed write, for a red banner on screen. */
    private val _storageError = MutableStateFlow<String?>(null)
    val storageError: StateFlow<String?> = _storageError

    override suspend fun record(item: RecordItem, onCommitted: () -> Unit) {
        try {
            queue.send(Pending(item, onCommitted))
        } catch (_: ClosedSendChannelException) {
            throw IllegalStateException("the session recorder is closed")
        }
    }

    /**
     * Stops accepting items, writes everything that is queued and stops the writer.
     * Returns true if everything was written. After [timeoutMs] it gives up and returns false
     * (the caller then marks the session INCOMPLETE).
     */
    suspend fun finish(timeoutMs: Duration = 5_000.milliseconds): Boolean {
        queue.close()
        val joined = withTimeoutOrNull(timeoutMs) { writer.join() } != null
        val flushed = joined && !writer.isCancelled
        if (flushed) {
            dispatcher.close()
        } else {
            writer.cancel()
            executor.shutdownNow()
        }
        return flushed
    }

    private suspend fun writeLoop() {
        val batch = ArrayList<Pending>(config.maxBatch)
        while (true) {
            val first = queue.receiveCatching().getOrNull() ?: return // closed and empty: done
            batch += first
            fillBatch(batch)
            if (batch.size < config.maxBatch) {
                delay(config.flushIntervalMs) // let more items gather: fewer, larger transactions
                fillBatch(batch)
            }
            commit(batch)
            batch.clear()
        }
    }

    // it will add more item to the batch from the queue if the batch size is less than the max batch size
    private fun fillBatch(batch: MutableList<Pending>) {
        while (batch.size < config.maxBatch) {
            val next = queue.tryReceive().getOrNull() ?: return
            batch += next
        }
    }

    private suspend fun commit(batch: List<Pending>) {
        val items = batch.map { it.item }
        while (true) {
            try {
                sink.write(sessionId, items)
                _storageError.value = null
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _storageError.value = e.message ?: e::class.java.simpleName
                delay(config.retryDelayMs)
            }
        }
        // Written. Only now may the workers confirm these events.
        for (ack in batch) runCatching { ack.onCommitted() }
    }
}
