package com.abbaskhan.devicemonitor.storage
import com.abbaskhan.devicemonitor.device.MissingReason
import java.sql.ResultSet


// Queries that only the tests use. They live in the test source set (data/src/test/...), in the same package as
// DeviceMonitorDatabase, so the tests call them like members: db.sessions(), db.count(Table.DATA, id), ...
// They reach the connection through DeviceMonitorDatabase.read, which uses the same lock as the production code.

/** @property endMs null while the session runs, and for a session that was cut short by a crash. */
data class SessionRow(val id: Long, val startMs: Long, val endMs: Long?, val status: SessionStatus)

/** The tables whose rows can be counted. */
enum class Table(val sqlName: String) {
    DEVICES("devices"),
    DATA("data_events"),
    STATUS("status_events"),
    DISCONNECTS("disconnects"),
    RESTARTS("restarts"),
    MISSING("missing_ranges"),
}

data class StoredValue(val deviceId: String, val boot: String, val seq: Long, val timestampMs: Long, val value: Double)

data class StoredMissing(
    val deviceId: String,
    val boot: String,
    val fromSeq: Long,
    val toSeq: Long?,
    val reason: MissingReason,
    val atMs: Long,
)

fun DeviceMonitorDatabase.sessions(): List<SessionRow> = read { conn ->
    conn.createStatement().use { st ->
        st.executeQuery("SELECT id, start_ms, end_ms, status FROM sessions ORDER BY id").use { rs ->
            val rows = ArrayList<SessionRow>()
            while (rs.next()) {
                rows += SessionRow(rs.getLong(1), rs.getLong(2), rs.getLongOrNull(3), SessionStatus.valueOf(rs.getString(4)))
            }
            rows
        }
    }
}

fun DeviceMonitorDatabase.count(table: Table, sessionId: Long): Long = read { conn ->
    conn.prepareStatement("SELECT COUNT(*) FROM ${table.sqlName} WHERE session_id = ?").use { ps ->
        ps.setLong(1, sessionId)
        ps.executeQuery().use { rs ->
            rs.next()
            rs.getLong(1)
        }
    }
}

fun DeviceMonitorDatabase.values(sessionId: Long, deviceId: String): List<StoredValue> = read { conn ->
    conn.prepareStatement(
        "SELECT device_id, boot, seq, ts_ms, value FROM data_events WHERE session_id = ? AND device_id = ? ORDER BY boot, seq",
    ).use { ps ->
        ps.setLong(1, sessionId)
        ps.setString(2, deviceId)
        ps.executeQuery().use { rs ->
            val rows = ArrayList<StoredValue>()
            while (rs.next()) {
                rows += StoredValue(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getDouble(5))
            }
            rows
        }
    }
}

fun DeviceMonitorDatabase.missingRanges(sessionId: Long, deviceId: String): List<StoredMissing> = read { conn ->
    conn.prepareStatement(
        "SELECT device_id, boot, from_seq, to_seq, reason, at_ms FROM missing_ranges WHERE session_id = ? AND device_id = ? ORDER BY id",
    ).use { ps ->
        ps.setLong(1, sessionId)
        ps.setString(2, deviceId)
        ps.executeQuery().use { rs ->
            val rows = ArrayList<StoredMissing>()
            while (rs.next()) {
                rows += StoredMissing(
                    rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLongOrNull(4),
                    MissingReason.valueOf(rs.getString(5)), rs.getLong(6),
                )
            }
            rows
        }
    }
}

/**
 * The check for NFR-01 ("no value goes missing without the app knowing"): for every device and every run (boot),
 * each sequence number between the first and the last one must be stored (as data or status) or lie inside a
 * recorded missing range. Returns one text per hole found; an empty list means the session is consistent.
 */
fun DeviceMonitorDatabase.integrityProblems(sessionId: Long): List<String> = read { conn ->
    val problems = ArrayList<String>()
    val runs = ArrayList<Pair<String, String>>()
    conn.prepareStatement(
        "SELECT device_id, boot FROM data_events WHERE session_id = ? " +
                "UNION SELECT device_id, boot FROM status_events WHERE session_id = ? " +
                "UNION SELECT device_id, boot FROM missing_ranges WHERE session_id = ? ORDER BY 1, 2",
    ).use { ps ->
        ps.setLong(1, sessionId)
        ps.setLong(2, sessionId)
        ps.setLong(3, sessionId)
        ps.executeQuery().use { rs -> while (rs.next()) runs += rs.getString(1) to rs.getString(2) }
    }
    for ((device, boot) in runs) {
        val seqs = ArrayList<Long>()
        conn.prepareStatement(
            "SELECT seq FROM data_events WHERE session_id = ? AND device_id = ? AND boot = ? " +
                    "UNION ALL SELECT seq FROM status_events WHERE session_id = ? AND device_id = ? AND boot = ? ORDER BY seq",
        ).use { ps ->
            ps.setLong(1, sessionId); ps.setString(2, device); ps.setString(3, boot)
            ps.setLong(4, sessionId); ps.setString(5, device); ps.setString(6, boot)
            ps.executeQuery().use { rs -> while (rs.next()) seqs += rs.getLong(1) }
        }
        val missing = ArrayList<LongRange>()
        conn.prepareStatement(
            "SELECT from_seq, to_seq FROM missing_ranges WHERE session_id = ? AND device_id = ? AND boot = ? " +
                    "AND to_seq IS NOT NULL ORDER BY from_seq",
        ).use { ps ->
            ps.setLong(1, sessionId); ps.setString(2, device); ps.setString(3, boot)
            ps.executeQuery().use { rs -> while (rs.next()) missing += rs.getLong(1)..rs.getLong(2) }
        }
        for (h in holes(seqs, missing)) {
            problems += "$device (boot $boot): seq ${h.first}-${h.last} is neither stored nor recorded as missing"
        }
    }
    problems
}

/** [seqs] and [missing] are sorted. Returns the ranges that are in neither. */
private fun holes(seqs: List<Long>, missing: List<LongRange>): List<LongRange> {
    if (seqs.isEmpty()) return emptyList()
    var expected = minOf(seqs.first(), missing.firstOrNull()?.first ?: Long.MAX_VALUE)
    var mi = 0

    fun skipMissing() {
        while (true) {
            while (mi < missing.size && missing[mi].last < expected) mi++
            if (mi < missing.size && missing[mi].first <= expected) expected = missing[mi].last + 1 else return
        }
    }

    val out = ArrayList<LongRange>()
    for (s in seqs) {
        while (true) {
            skipMissing()
            if (expected >= s) break
            val nextStart = if (mi < missing.size) missing[mi].first else Long.MAX_VALUE
            val holeEnd = minOf(s - 1, nextStart - 1)
            out += expected..holeEnd
            expected = holeEnd + 1
        }
        if (s >= expected) expected = s + 1
    }
    return out
}

private fun ResultSet.getLongOrNull(column: Int): Long? {
    val v = getLong(column)
    return if (wasNull()) null else v
}