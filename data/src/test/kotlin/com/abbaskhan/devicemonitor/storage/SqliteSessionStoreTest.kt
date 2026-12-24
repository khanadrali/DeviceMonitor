package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.device.EventItem
import com.abbaskhan.devicemonitor.protocol.DataEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SqliteSessionStoreTest {

    private val fast = SessionWriteCoordinator.Config(flushIntervalMs = 20.milliseconds, maxBatch = 500, queueCapacity = 1_000, retryDelayMs = 10.milliseconds)

    @Test
    fun `a recorded session ends complete with its data and end time`() = runBlocking {
        DeviceMonitorDatabase.open(null).use { db ->
            val store = SqliteSessionStore(db, fast)
            val scope = CoroutineScope(Job())

            val session = store.begin(1_000, scope)
            assertEquals(SessionStatus.RUNNING, db.sessions().single().status)

            val committed = CompletableDeferred<Unit>()
            session.recorder.record(EventItem("DEV-01", "A", DataEvent(1, 20, 50.0))) { committed.complete(Unit) }
            withTimeout(2_000.milliseconds) { committed.await() }

            assertTrue(session.end(5_000))
            assertEquals(SessionRow(session.sessionId, 1_000, 5_000, SessionStatus.COMPLETE), db.sessions().single())
            assertEquals(1L, db.count(Table.DATA, session.sessionId))
            scope.cancel()
        }
    }

    @Test
    fun `sessions that never ended are marked incomplete`() = runBlocking {
        DeviceMonitorDatabase.open(null).use { db ->
            val store = SqliteSessionStore(db, fast)
            db.startSession(1)
            db.startSession(2)
            assertEquals(2, store.recoverIncompleteSessions())
            assertTrue(db.sessions().all { it.status == SessionStatus.INCOMPLETE })
            assertEquals(0, store.recoverIncompleteSessions())
        }
    }
}
