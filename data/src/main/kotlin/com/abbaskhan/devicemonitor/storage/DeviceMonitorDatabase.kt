package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.device.DeviceInfoItem
import com.abbaskhan.devicemonitor.device.DisconnectItem
import com.abbaskhan.devicemonitor.device.EventItem
import com.abbaskhan.devicemonitor.device.MissingItem
import com.abbaskhan.devicemonitor.device.RecordItem
import com.abbaskhan.devicemonitor.device.RestartItem
import com.abbaskhan.devicemonitor.protocol.DataEvent
import com.abbaskhan.devicemonitor.protocol.StatusEvent
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types


enum class SessionStatus { RUNNING, COMPLETE, INCOMPLETE }

/**
 * The local session storage (SQLite). One connection, used by one writer at a time (all methods lock).
 *
 * Crash safety (FR-16, NFR-01):
 *  - WAL journal and `synchronous=FULL`: a committed batch is on disk. Only then does the worker send an ACK
 *    (FR-14, decision DR-1), so a confirmed event survives even a power failure.
 *  - A batch is ONE transaction: all of it or nothing.
 *  - A new session is inserted as RUNNING without an end time. At the next start,
 *    [markRunningSessionsIncomplete] turns every session that never got an end into INCOMPLETE and keeps its data.
 *  - Events have the primary key (session, device, boot, seq) and are inserted with INSERT OR IGNORE,
 *    so a repeated event cannot be stored twice, even if the logic above had a bug (FR-13).
 *
 * The queries that only the tests use (session list, row counts, integrity check) are in the test source set,
 * in DatabaseTestQueries.kt. They reach the connection through [read].
 */
class DeviceMonitorDatabase private constructor(private val conn: Connection) : BatchSink, AutoCloseable {

    private val lock = Any()

    init {
        createSchema()
    }

    private val insertDevice = conn.prepareStatement(
        "INSERT OR REPLACE INTO devices(session_id, device_id, type, unit, min_value, max_value) VALUES (?,?,?,?,?,?)",
    )
    private val insertData = conn.prepareStatement(
        "INSERT OR IGNORE INTO data_events(session_id, device_id, boot, seq, ts_ms, value) VALUES (?,?,?,?,?,?)",
    )
    private val insertStatus = conn.prepareStatement(
        "INSERT OR IGNORE INTO status_events(session_id, device_id, boot, seq, ts_ms, level, code, message) VALUES (?,?,?,?,?,?,?,?)",
    )
    private val insertDisconnect = conn.prepareStatement(
        "INSERT INTO disconnects(session_id, device_id, at_ms, cause) VALUES (?,?,?,?)",
    )
    private val insertRestart = conn.prepareStatement(
        "INSERT INTO restarts(session_id, device_id, at_ms, old_boot, new_boot) VALUES (?,?,?,?,?)",
    )
    private val insertMissing = conn.prepareStatement(
        "INSERT INTO missing_ranges(session_id, device_id, boot, from_seq, to_seq, reason, at_ms) VALUES (?,?,?,?,?,?,?)",
    )

    // ---- session lifecycle ----

    /** Creates a new session in state RUNNING and returns its id. */
    fun startSession(startMs: Long): Long = synchronized(lock) {
        conn.prepareStatement("INSERT INTO sessions(start_ms, end_ms, status) VALUES (?, NULL, 'RUNNING')").use { ps ->
            ps.setLong(1, startMs)
            ps.executeUpdate()
        }
        conn.createStatement().use { st ->
            st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                check(rs.next()) { "no session id" }
                rs.getLong(1)
            }
        }
    }

    /** Stores the end time. [complete] false means that not everything could be written: status INCOMPLETE. */
    fun endSession(sessionId: Long, endMs: Long, complete: Boolean) = synchronized(lock) {
        conn.prepareStatement("UPDATE sessions SET end_ms = ?, status = ? WHERE id = ?").use { ps ->
            ps.setLong(1, endMs)
            ps.setString(2, (if (complete) SessionStatus.COMPLETE else SessionStatus.INCOMPLETE).name)
            ps.setLong(3, sessionId)
            ps.executeUpdate()
        }
        Unit
    }

    /** Call once at every app start. Returns how many sessions were cut short (FR-16). */
    fun markRunningSessionsIncomplete(): Int = synchronized(lock) {
        conn.createStatement().use { st ->
            st.executeUpdate("UPDATE sessions SET status = 'INCOMPLETE' WHERE status = 'RUNNING'")
        }
    }

    // ---- writing ----

    /** Writes all items in ONE transaction. On any error nothing is written and the exception is thrown. */
    override fun write(sessionId: Long, items: List<RecordItem>) {
        synchronized(lock) {
            conn.autoCommit = false
            try {
                for (item in items) bind(sessionId, item)
                conn.commit()
            } catch (e: Throwable) {
                runCatching { conn.rollback() }
                throw e
            } finally {
                runCatching { conn.autoCommit = true }
            }
        }
    }

    private fun bind(sessionId: Long, item: RecordItem) {
        when (item) {
            is DeviceInfoItem -> insertDevice.run {
                setLong(1, sessionId)
                setString(2, item.deviceId)
                setString(3, item.type)
                setString(4, item.unit)
                setDouble(5, item.min)
                setDouble(6, item.max)
                executeUpdate()
            }
            is EventItem -> when (val e = item.event) {
                is DataEvent -> insertData.run {
                    setLong(1, sessionId)
                    setString(2, item.deviceId)
                    setString(3, item.boot)
                    setLong(4, e.seq)
                    setLong(5, e.timestampMs)
                    setDouble(6, e.value)
                    executeUpdate()
                }
                is StatusEvent -> insertStatus.run {
                    setLong(1, sessionId)
                    setString(2, item.deviceId)
                    setString(3, item.boot)
                    setLong(4, e.seq)
                    setLong(5, e.timestampMs)
                    setString(6, e.level.name)
                    setString(7, e.code)
                    setString(8, e.message)
                    executeUpdate()
                }
            }
            is DisconnectItem -> insertDisconnect.run {
                setLong(1, sessionId)
                setString(2, item.deviceId)
                setLong(3, item.atMs)
                setString(4, item.cause)
                executeUpdate()
            }
            is RestartItem -> insertRestart.run {
                setLong(1, sessionId)
                setString(2, item.deviceId)
                setLong(3, item.atMs)
                setString(4, item.oldBoot)
                setString(5, item.newBoot)
                executeUpdate()
            }
            is MissingItem -> insertMissing.run {
                setLong(1, sessionId)
                setString(2, item.deviceId)
                setString(3, item.range.boot)
                setLong(4, item.range.fromSeq)
                val to = item.range.toSeq
                if (to == null) setNull(5, Types.BIGINT) else setLong(5, to)
                setString(6, item.range.reason.name)
                setLong(7, item.atMs)
                executeUpdate()
            }
        }
    }


    override fun close() {
        synchronized(lock) {
            listOf(insertDevice, insertData, insertStatus, insertDisconnect, insertRestart, insertMissing)
                .forEach { runCatching { it.close() } }
            runCatching { conn.close() }
        }
    }

    private fun createSchema() {
        conn.createStatement().use { st ->
            for (sql in SCHEMA) st.execute(sql)
        }
    }

    /**
     * Runs [block] with the connection, under the same lock as every other method.
     * Only for the test queries (src/test); `internal` keeps it out of reach of other modules.
     */
    internal fun <T> read(block: (Connection) -> T): T = synchronized(lock) { block(conn) }


    companion object {
        /**
         * Opens the database file (created if needed). With null, an in-memory database is used (tests).
         * Throws if the file cannot be opened: the caller must show that on screen.
         */
        fun open(file: Path?): DeviceMonitorDatabase {
            val url = if (file == null) "jdbc:sqlite::memory:" else "jdbc:sqlite:${file.toAbsolutePath()}"
            val conn = DriverManager.getConnection(url)
            try {
                conn.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode=WAL")
                    st.execute("PRAGMA synchronous=FULL")
                    st.execute("PRAGMA busy_timeout=5000")
                }
                return DeviceMonitorDatabase(conn)
            } catch (e: Throwable) {
                runCatching { conn.close() }
                throw e
            }
        }

        private val SCHEMA = listOf(
            """CREATE TABLE IF NOT EXISTS sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                start_ms INTEGER NOT NULL,
                end_ms INTEGER,
                status TEXT NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS devices (
                session_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                type TEXT NOT NULL,
                unit TEXT NOT NULL,
                min_value REAL NOT NULL,
                max_value REAL NOT NULL,
                PRIMARY KEY (session_id, device_id))""",
            """CREATE TABLE IF NOT EXISTS data_events (
                session_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                boot TEXT NOT NULL,
                seq INTEGER NOT NULL,
                ts_ms INTEGER NOT NULL,
                value REAL NOT NULL,
                PRIMARY KEY (session_id, device_id, boot, seq)) WITHOUT ROWID""",
            """CREATE TABLE IF NOT EXISTS status_events (
                session_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                boot TEXT NOT NULL,
                seq INTEGER NOT NULL,
                ts_ms INTEGER NOT NULL,
                level TEXT NOT NULL,
                code TEXT NOT NULL,
                message TEXT NOT NULL,
                PRIMARY KEY (session_id, device_id, boot, seq)) WITHOUT ROWID""",
            """CREATE TABLE IF NOT EXISTS disconnects (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                at_ms INTEGER NOT NULL,
                cause TEXT NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS restarts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                at_ms INTEGER NOT NULL,
                old_boot TEXT NOT NULL,
                new_boot TEXT NOT NULL)""",
            """CREATE TABLE IF NOT EXISTS missing_ranges (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                boot TEXT NOT NULL,
                from_seq INTEGER NOT NULL,
                to_seq INTEGER,
                reason TEXT NOT NULL,
                at_ms INTEGER NOT NULL)""",
            "CREATE INDEX IF NOT EXISTS idx_disconnects ON disconnects(session_id, device_id)",
            "CREATE INDEX IF NOT EXISTS idx_restarts ON restarts(session_id, device_id)",
            "CREATE INDEX IF NOT EXISTS idx_missing ON missing_ranges(session_id, device_id)",
        )
    }
}