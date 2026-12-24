package com.abbaskhan.devicemonitor.storage

import com.abbaskhan.devicemonitor.device.DeviceInfoItem
import com.abbaskhan.devicemonitor.device.DisconnectItem
import com.abbaskhan.devicemonitor.device.EventItem
import com.abbaskhan.devicemonitor.device.MissingItem
import com.abbaskhan.devicemonitor.device.MissingRange
import com.abbaskhan.devicemonitor.device.MissingReason
import com.abbaskhan.devicemonitor.device.RestartItem
import com.abbaskhan.devicemonitor.protocol.DataEvent
import com.abbaskhan.devicemonitor.protocol.StatusEvent
import com.abbaskhan.devicemonitor.protocol.StatusLevel
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceMonitorDatabaseTest {

    private fun data(seq: Long, boot: String = "A") =
        EventItem("DEV-01", boot, DataEvent(seq, seq * 20, 50.0 + seq / 10.0))

    private fun status(seq: Long) =
        EventItem("DEV-01", "A", StatusEvent(seq, seq * 20, StatusLevel.WARN, "SENSOR_DRIFT", "needs calibration"))

    private fun missing(from: Long, to: Long?, reason: MissingReason = MissingReason.RETRIES_EXHAUSTED) =
        MissingItem("DEV-01", MissingRange("A", from, to, reason), 99)

    // ---- session lifecycle ----

    @Test
    fun `a session starts as running and ends as complete with its end time`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(1_000)
            assertEquals(SessionRow(id, 1_000, null, SessionStatus.RUNNING), db.sessions().single())
            db.endSession(id, 5_000, complete = true)
            assertEquals(SessionRow(id, 1_000, 5_000, SessionStatus.COMPLETE), db.sessions().single())
        }
    }

    @Test
    fun `a session that could not be fully written ends as incomplete`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(1)
            db.endSession(id, 2, complete = false)
            assertEquals(SessionStatus.INCOMPLETE, db.sessions().single().status)
        }
    }

    // ---- what is stored ----

    @Test
    fun `every kind of item is stored and can be read back`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(0)
            db.write(
                id,
                listOf(
                    DeviceInfoItem("DEV-01", "PRESSURE", "kPa", 40.0, 60.0),
                    data(1),
                    status(2),
                    DisconnectItem("DEV-01", 50, "connection closed by the device"),
                    RestartItem("DEV-01", "A", "B", 60),
                    missing(3, null, MissingReason.DEVICE_RESTART),
                ),
            )
            assertEquals(1L, db.count(Table.DEVICES, id))
            assertEquals(1L, db.count(Table.DATA, id))
            assertEquals(1L, db.count(Table.STATUS, id))
            assertEquals(1L, db.count(Table.DISCONNECTS, id))
            assertEquals(1L, db.count(Table.RESTARTS, id))
            assertEquals(1L, db.count(Table.MISSING, id))

            assertEquals(StoredValue("DEV-01", "A", 1, 20, 50.1), db.values(id, "DEV-01").single())
            val m = db.missingRanges(id, "DEV-01").single()
            assertNull(m.toSeq) // unknown size after a device restart
            assertEquals(MissingReason.DEVICE_RESTART, m.reason)
        }
    }

    @Test
    fun `the same event is stored only once but the same number of another run is a new event`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(0)
            db.write(id, listOf(data(1)))
            db.write(id, listOf(data(1), data(1)))
            assertEquals(1L, db.count(Table.DATA, id))
            db.write(id, listOf(data(1, boot = "B")))
            assertEquals(2L, db.count(Table.DATA, id))
        }
    }

    @Test
    fun `a batch is written completely or not at all`() {
        val dir = Files.createTempDirectory("device-monitor-test")
        try {
            val file = dir.resolve("sessions.db")
            DeviceMonitorDatabase.open(file).use { db ->
                val id = db.startSession(0)
                // Break the restarts table from outside, so the last item of the batch fails.
                DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { other ->
                    other.createStatement().use { it.execute("DROP TABLE restarts") }
                }
                assertFailsWith<Exception> {
                    db.write(id, listOf(data(1), data(2), RestartItem("DEV-01", "A", "B", 1)))
                }
                assertEquals(0L, db.count(Table.DATA, id)) // the two events were rolled back
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---- survives restart, crash recovery ----

    @Test
    fun `stored data is still there after the app is started again`() {
        val dir = Files.createTempDirectory("device-monitor-test")
        try {
            val file = dir.resolve("sessions.db")
            val id = DeviceMonitorDatabase.open(file).use { db ->
                val id = db.startSession(10)
                db.write(id, listOf(data(1), data(2), status(3)))
                db.endSession(id, 20, complete = true)
                id
            }
            DeviceMonitorDatabase.open(file).use { db ->
                assertEquals(SessionRow(id, 10, 20, SessionStatus.COMPLETE), db.sessions().single())
                assertEquals(2L, db.count(Table.DATA, id))
                assertEquals(1L, db.count(Table.STATUS, id))
                assertEquals(0, db.markRunningSessionsIncomplete()) // nothing to repair
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a session without an end is kept and marked incomplete at the next start`() {
        val dir = Files.createTempDirectory("device-monitor-test")
        try {
            val file = dir.resolve("sessions.db")
            val [done, cut] = DeviceMonitorDatabase.open(file).use { db ->
                val done = db.startSession(1)
                db.write(done, listOf(data(1)))
                db.endSession(done, 2, complete = true)
                val cut = db.startSession(3)
                db.write(cut, listOf(data(1), data(2), data(3)))
                // the app is killed here: no endSession
                done to cut
            }
            DeviceMonitorDatabase.open(file).use { db ->
                assertEquals(1, db.markRunningSessionsIncomplete())
                val rows = db.sessions().associateBy { it.id }
                assertEquals(SessionStatus.COMPLETE, rows.getValue(done).status)
                assertEquals(SessionStatus.INCOMPLETE, rows.getValue(cut).status)
                assertNull(rows.getValue(cut).endMs)
                assertEquals(3L, db.count(Table.DATA, cut)) // everything that was committed is still there
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---- the integrity check (NFR-01) ----

    @Test
    fun `no problems when every number is stored or recorded as missing`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(0)
            db.write(id, listOf(data(1), status(2), data(3), data(6)))
            db.write(id, listOf(missing(4, 5)))
            assertEquals(emptyList(), db.integrityProblems(id))
        }
    }

    @Test
    fun `holes are found`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(0)
            db.write(id, listOf(data(1), data(2), data(6), data(9)))
            db.write(id, listOf(missing(4, 4)))
            val problems = db.integrityProblems(id)
            assertEquals(3, problems.size, problems.toString()) // 3-3, 5-5 and 7-8
            assertTrue(problems.any { "seq 3-3" in it })
            assertTrue(problems.any { "seq 5-5" in it })
            assertTrue(problems.any { "seq 7-8" in it })
        }
    }

    @Test
    fun `a missing range in the middle of a gap splits it correctly`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(0)
            db.write(id, listOf(data(1), data(10)))
            db.write(id, listOf(missing(5, 6)))
            val problems = db.integrityProblems(id)
            assertEquals(2, problems.size, problems.toString()) // 2-4 and 7-9
            assertTrue(problems.any { "seq 2-4" in it })
            assertTrue(problems.any { "seq 7-9" in it })
        }
    }

    @Test
    fun `the first connection may start above one and runs are checked separately`() {
        DeviceMonitorDatabase.open(null).use { db ->
            val id = db.startSession(0)
            db.write(id, listOf(data(100), data(101), data(102)))         // run A starts at 100
            db.write(id, listOf(data(1, "B"), data(2, "B"), data(4, "B"))) // run B has a hole at 3
            val problems = db.integrityProblems(id)
            assertEquals(1, problems.size, problems.toString())
            assertTrue("boot B" in problems.single() && "seq 3-3" in problems.single())
        }
    }
}
