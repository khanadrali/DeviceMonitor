package com.abbaskhan.devicemonitor.protocol

import com.abbaskhan.devicemonitor.core.protocol.Broken
import com.abbaskhan.devicemonitor.core.protocol.Commands
import com.abbaskhan.devicemonitor.core.protocol.DataEvent
import com.abbaskhan.devicemonitor.core.protocol.DeviceEndpoint
import com.abbaskhan.devicemonitor.core.protocol.Discovery
import com.abbaskhan.devicemonitor.core.protocol.Hello
import com.abbaskhan.devicemonitor.core.protocol.LineParser
import com.abbaskhan.devicemonitor.core.protocol.StatusEvent
import com.abbaskhan.devicemonitor.core.protocol.StatusLevel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class LineParserTest {

    private fun assertBrokenEvent(line: String) {
        assertIs<Broken>(LineParser.parseEvent(line), "should be broken: <$line>")
    }

    // ---- data lines ----

    @Test
    fun `valid data line`() {
        val e = assertIs<DataEvent>(LineParser.parseEvent("D;1042;1765890000123;51.7"))
        assertEquals(1042L, e.seq)
        assertEquals(1765890000123L, e.timestampMs)
        assertEquals(51.7, e.value)
    }

    @Test
    fun `negative value is valid`() {
        assertEquals(-3.2, assertIs<DataEvent>(LineParser.parseEvent("D;1;2;-3.2")).value)
    }

    @Test
    fun `trailing carriage return is tolerated`() {
        assertIs<DataEvent>(LineParser.parseEvent("D;1;2;51.7\r"))
    }

    @Test
    fun `data line with wrong field count is broken`() {
        assertBrokenEvent("D;1;2")
        assertBrokenEvent("D;1;2;51.7;9")
        assertBrokenEvent("D")
        assertBrokenEvent("D;")
    }

    @Test
    fun `value must have exactly one decimal`() {
        assertBrokenEvent("D;1;2;51.77")
        assertBrokenEvent("D;1;2;51")
        assertBrokenEvent("D;1;2;51.")
        assertBrokenEvent("D;1;2;.5")
        assertBrokenEvent("D;1;2;51,7")
        assertBrokenEvent("D;1;2;abc")
        assertBrokenEvent("D;1;2;NaN")
        assertBrokenEvent("D;1;2;1e3")
    }

    @Test
    fun `sequence number must be a positive plain number`() {
        assertBrokenEvent("D;0;2;51.7")
        assertBrokenEvent("D;-1;2;51.7")
        assertBrokenEvent("D;+5;2;51.7")
        assertBrokenEvent("D; 5;2;51.7")
        assertBrokenEvent("D;5.0;2;51.7")
        assertBrokenEvent("D;;2;51.7")
        assertBrokenEvent("D;99999999999999999999;2;51.7") // does not fit in a Long
    }

    @Test
    fun `timestamp must be a plain number`() {
        assertBrokenEvent("D;1;-5;51.7")
        assertBrokenEvent("D;1;abc;51.7")
        assertBrokenEvent("D;1;;51.7")
    }

    @Test
    fun `digits of other scripts are rejected`() {
        assertBrokenEvent("D;١٢٣;2;51.7")
        assertBrokenEvent("D;1;2;٥١.٧")
    }

    @Test
    fun `truncated line is broken`() {
        assertBrokenEvent("D;1042;17658900")
        assertBrokenEvent("D;1042;1765890000123;5")
    }

    // ---- status lines ----

    @Test
    fun `valid status line`() {
        val e = assertIs<StatusEvent>(
            LineParser.parseEvent("S;1043;1765890000140;WARN;SENSOR_DRIFT;Sensor needs calibration"),
        )
        assertEquals(1043L, e.seq)
        assertEquals(StatusLevel.WARN, e.level)
        assertEquals("SENSOR_DRIFT", e.code)
        assertEquals("Sensor needs calibration", e.message)
    }

    @Test
    fun `semicolon inside the message is kept`() {
        val e = assertIs<StatusEvent>(LineParser.parseEvent("S;5;6;INFO;SELF_TEST_OK;a;b;c"))
        assertEquals("a;b;c", e.message)
    }

    @Test
    fun `unicode in the message is accepted`() {
        val e = assertIs<StatusEvent>(LineParser.parseEvent("S;5;6;ERROR;TEMP_HIGH;Sensor überhitzt 🔥"))
        assertEquals("Sensor überhitzt 🔥", e.message)
    }

    @Test
    fun `bad status lines are broken`() {
        assertBrokenEvent("S;5;6;FATAL;SENSOR_FAULT;x")        // unknown level
        assertBrokenEvent("S;5;6;info;SENSOR_FAULT;x")         // level is case-sensitive
        assertBrokenEvent("S;5;6;INFO;sensor_fault;x")         // code must be upper case
        assertBrokenEvent("S;5;6;INFO;;x")                     // empty code
        assertBrokenEvent("S;5;6;INFO;SENSOR_FAULT;")          // empty message
        assertBrokenEvent("S;5;6;INFO;SENSOR_FAULT;   ")       // blank message
        assertBrokenEvent("S;5;6;INFO;SENSOR_FAULT")           // missing message
        assertBrokenEvent("S;0;6;INFO;SENSOR_FAULT;x")         // seq 0
    }

    // ---- general bad input ----

    @Test
    fun `empty and whitespace lines are broken`() {
        assertBrokenEvent("")
        assertBrokenEvent("\r")
        assertBrokenEvent("   ")
    }

    @Test
    fun `unknown or lower case line types are broken`() {
        assertBrokenEvent("X;1;2;3")
        assertBrokenEvent("d;1;2;51.7")
        assertBrokenEvent("HELLO;id=DEV-01")
        assertBrokenEvent("garbage")
    }

    @Test
    fun `too long line is broken`() {
        assertBrokenEvent("D;1;2;" + "9".repeat(2_000))
    }

    @Test
    fun `control characters and binary data are broken`() {
        assertBrokenEvent("D;1;2;51.7\u0000")
        assertBrokenEvent("D;1;2\t;51.7")
        assertBrokenEvent("D;1;2;5\r1.7")
        assertBrokenEvent("\u0001\u0002\u0003")
    }

    @Test
    fun `broken keeps only a short copy of the raw line`() {
        val b = assertIs<Broken>(LineParser.parseEvent("X" + "y".repeat(900)))
        assertEquals(200, b.raw.length)
    }

    @Test
    fun `random input never throws`() {
        val random = Random(42)
        val alphabet = "DSHELO;=:.-+0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_ \r\t\u0000äöü٣🔥"
        repeat(20_000) {
            val line = String(CharArray(random.nextInt(0, 60)) { alphabet[random.nextInt(alphabet.length)] })
            LineParser.parseEvent(line)
            LineParser.parseHello(line)
            LineParser.parseDiscovery(line)
        }
    }

    @Test
    fun `mutated valid lines never throw`() {
        val random = Random(7)
        val valid = listOf(
            "D;1042;1765890000123;51.7",
            "S;1043;1765890000140;WARN;SENSOR_DRIFT;Sensor needs calibration",
            "HELLO;id=DEV-01;type=PRESSURE;unit=kPa;rate=50;min=40;max=60;boot=7F3A;next=1;buffer=3000",
            "DEVICES;DEV-01:7001;DEV-02:7002",
        )
        repeat(20_000) {
            val base = valid[random.nextInt(valid.size)]
            val cut = random.nextInt(0, base.length + 1)
            val mutated = when (random.nextInt(3)) {
                0 -> base.substring(0, cut)                                   // truncated
                1 -> base.removeRange(cut.coerceAtMost(base.length - 1), base.length.coerceAtMost(cut + 1)) // char removed
                else -> base.substring(0, cut) + "#" + base.substring(cut)    // char inserted
            }
            LineParser.parseEvent(mutated)
            LineParser.parseHello(mutated)
            LineParser.parseDiscovery(mutated)
        }
    }

    // ---- HELLO ----

    private val validHello =
        "HELLO;id=DEV-01;type=PRESSURE;unit=kPa;rate=50;min=40;max=60;boot=7F3A;next=1;buffer=3000"

    @Test
    fun `valid hello`() {
        val h = assertIs<Hello>(LineParser.parseHello(validHello))
        assertEquals("DEV-01", h.id)
        assertEquals("PRESSURE", h.type)
        assertEquals("kPa", h.unit)
        assertEquals(50, h.rate)
        assertEquals(40.0, h.min)
        assertEquals(60.0, h.max)
        assertEquals("7F3A", h.boot)
        assertEquals(1L, h.next)
        assertEquals(3000, h.bufferSize)
    }

    @Test
    fun `hello with unknown extra field is accepted`() {
        assertIs<Hello>(LineParser.parseHello("$validHello;firmware=2.1"))
    }

    @Test
    fun `hello with missing duplicate or bad fields is broken`() {
        val bad = listOf(
            validHello.replace(";boot=7F3A", ""),                // missing boot
            "$validHello;id=DEV-02",                             // duplicate id
            validHello.replace("min=40;max=60", "min=60;max=40"),// min > max
            validHello.replace("rate=50", "rate=0"),
            validHello.replace("rate=50", "rate=fast"),
            validHello.replace("next=1", "next=0"),
            validHello.replace("buffer=3000", "buffer=-1"),
            validHello.replace("id=DEV-01", "id="),
            validHello.replace("id=DEV-01", "id=DEV 01"),
            validHello.replace(";unit=kPa", ";unit"),             // field without '='
            "HELLO",
            "HELO;id=DEV-01",
            "",
        )
        for (line in bad) assertIs<Broken>(LineParser.parseHello(line), "should be broken: <$line>")
    }

    // ---- DEVICES ----

    @Test
    fun `valid discovery`() {
        val d = assertIs<Discovery>(LineParser.parseDiscovery("DEVICES;DEV-01:7001;DEV-02:7002;DEV-03:7003"))
        assertEquals(
            listOf(DeviceEndpoint("DEV-01", 7001), DeviceEndpoint("DEV-02", 7002), DeviceEndpoint("DEV-03", 7003)),
            d.devices,
        )
    }

    @Test
    fun `discovery without devices is valid but empty`() {
        assertEquals(emptyList(), assertIs<Discovery>(LineParser.parseDiscovery("DEVICES")).devices)
    }

    @Test
    fun `bad discovery lines are broken`() {
        val bad = listOf(
            "DEVICES;DEV-01",             // no port
            "DEVICES;DEV-01:",            // empty port
            "DEVICES;:7001",              // empty id
            "DEVICES;DEV-01:0",
            "DEVICES;DEV-01:70000",
            "DEVICES;DEV-01:abc",
            "DEVICES;DEV-01:7001;DEV-01:7002", // duplicate id
            "DEVICES;",                   // trailing separator
            "DEVICE;DEV-01:7001",
            "",
        )
        for (line in bad) assertIs<Broken>(LineParser.parseDiscovery(line), "should be broken: <$line>")
    }

    // ---- commands ----

    @Test
    fun `commands end with a newline`() {
        assertEquals("ACK;42\n", Commands.ack(42))
        assertEquals("RESEND;3;7\n", Commands.resend(3, 7))
        assertEquals("RESEND;3;3\n", Commands.resend(3, 3))
    }

    @Test
    fun `invalid commands are rejected before they are sent`() {
        assertFailsWith<IllegalArgumentException> { Commands.ack(0) }
        assertFailsWith<IllegalArgumentException> { Commands.resend(5, 3) }
        assertFailsWith<IllegalArgumentException> { Commands.resend(0, 3) }
    }
}