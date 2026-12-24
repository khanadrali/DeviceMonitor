package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.session.ActiveSession
import com.abbaskhan.devicemonitor.device.SessionRecordSink
import com.abbaskhan.devicemonitor.session.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Joins the database and the batching writer behind the [SessionStore] interface of the core module. */
class SqliteSessionStore(
    private val db: DeviceMonitorDatabase,
    private val recorderConfig: SessionWriteCoordinator.Config = SessionWriteCoordinator.Config(),
) : SessionStore {

    override suspend fun recoverIncompleteSessions(): Int =
        withContext(Dispatchers.IO) { db.markRunningSessionsIncomplete() }

    override suspend fun begin(startMs: Long, scope: CoroutineScope): ActiveSession {
        val id = withContext(Dispatchers.IO) { db.startSession(startMs) }
        val recorder = SessionWriteCoordinator(db, id, scope, recorderConfig)
        return object : ActiveSession {
            override val sessionId: Long = id
            override val recorder: SessionRecordSink = recorder
            override val storageError: StateFlow<String?> = recorder.storageError

            override suspend fun end(endMs: Long): Boolean {
                val flushed = recorder.finish()
                withContext(Dispatchers.IO) { db.endSession(id, endMs, complete = flushed) }
                return flushed
            }
        }
    }
}
