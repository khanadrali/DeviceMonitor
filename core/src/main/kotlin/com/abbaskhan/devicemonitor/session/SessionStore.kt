package com.abbaskhan.devicemonitor.session

import com.abbaskhan.devicemonitor.device.SessionRecordSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The storage as the session controller sees it. The SQLite version is in the data module; tests use a fake. */
interface SessionStore {
    /**
     * Call once at every app start. Marks sessions that never ended (the app was cut off/crashed) as INCOMPLETE and keeps
     * their data (FR-16). Returns how many there were.
     */
    suspend fun recoverIncompleteSessions(): Int

    /** Creates a new session. Throws if the storage is not available. [scope] runs the writer of the session. */
    suspend fun begin(startMs: Long, scope: CoroutineScope): ActiveSession
}

/** One session that is being recorded. */
interface ActiveSession {
    val sessionId: Long

    /** All device workers of the session write through this one recorder. */
    val recorder: SessionRecordSink

    /** Null as long as writing works otherwise why the last write failed (A-18). */
    val storageError: StateFlow<String?>

    /**
     * Writes everything that is still queued and stores the end time. Returns true if everything was written;
     * false if the storage did not finish in time (the session is then marked INCOMPLETE).
     * Throws if the end time itself could not be written; the session then stays unfinished and is marked
     * INCOMPLETE at the next app start.
     */
    suspend fun end(endMs: Long): Boolean
}
