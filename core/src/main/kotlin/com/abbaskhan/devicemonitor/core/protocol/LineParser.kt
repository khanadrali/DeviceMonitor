package com.abbaskhan.devicemonitor.core.protocol

/**
 * Strict parser for the device protocol. Pure functions, no I/O, never throws.
 * Anything that does not match the format exactly becomes [Broken].
 */
object LineParser {
    const val MAX_LINE_LENGTH = 1_000
    private const val MAX_RAW_KEPT = 200

    private val VALUE = Regex("-?[0-9]{1,9}\\.[0-9]") // 32.4, -232.1
    private val NUMBER = Regex("-?[0-9]{1,9}(\\.[0-9]{1,6})?")  // -90.323232, 899 , formate for min or mix values
    private val CODE = Regex("[A-Z][A-Z0-9_]{0,63}")   // OVERPRESSURE, SENSOR_FAULT, UNSUAL_VALUE_01
    private val DEVICE_ID = Regex("[A-Za-z0-9_-]{1,32}") //  DEV-01, DEV_434
    private val TYPE = Regex("[A-Za-z0-9_]{1,32}") //  PRESSURE, TEMPERATURE_01
    private val UNIT = Regex("\\S{1,16}") //  kPa, °C, m/s
    private val BOOT = Regex("[0-9A-Za-z]{1,16}") // 7F3A, af32d

    /** Parses a line received after HELLO: a data line (D) or a status line (S). */
    fun parseEvent(line: String): ParsedLine {
        val s = line.removeSuffix("\r")
        brokenLineCheck(line, s)?.let { return it }
        return when {
            s.startsWith("D;") -> parseData(line, s)
            s.startsWith("S;") -> parseStatus(line, s)
            else -> broken(line, "unknown line type")
        }
    }

    /** Parses the first line of a device connection. */
    fun parseHello(line: String): ParsedLine {
        val s = line.removeSuffix("\r")
        brokenLineCheck(line, s)?.let { return it }
        val parts = s.split(';')
        if (parts[0] != "HELLO") return broken(line, "not a HELLO line")

        val fields = HashMap<String, String>()
        for (part in parts.drop(1)) {
            val i = part.indexOf('=')
            if (i <= 0) return broken(line, "malformed field")
            if (fields.put(part.substring(0, i), part.substring(i + 1)) != null) {
                return broken(line, "duplicate field ${part.substring(0, i)}")
            }
        }

        val id = fields["id"]?.takeIf { DEVICE_ID.matches(it) } ?: return broken(line, "bad id")
        val type = fields["type"]?.takeIf { TYPE.matches(it) } ?: return broken(line, "bad type")
        val unit = fields["unit"]?.takeIf { UNIT.matches(it) } ?: return broken(line, "bad unit")
        val rate = parseDigits(fields["rate"])?.takeIf { it in 1L..1_000_000L }?.toInt()
            ?: return broken(line, "bad rate")
        val min = fields["min"]?.takeIf { NUMBER.matches(it) }?.toDouble() ?: return broken(
            line,
            "bad min"
        )
        val max = fields["max"]?.takeIf { NUMBER.matches(it) }?.toDouble() ?: return broken(
            line,
            "bad max"
        )
        if (min > max) return broken(line, "min is greater than max")
        val boot = fields["boot"]?.takeIf { BOOT.matches(it) } ?: return broken(line, "bad boot")
        val next =
            parseDigits(fields["next"])?.takeIf { it >= 1 } ?: return broken(line, "bad next")
        val buffer = parseDigits(fields["buffer"])?.takeIf { it in 1L..10_000_000L }?.toInt()
            ?: return broken(line, "bad buffer")

        return Hello(id, type, unit, rate, min, max, boot, next, buffer)
    }

    /** Parses the answer of the discovery service on port 7000. */
    fun parseDiscovery(line: String): ParsedLine {
        val s = line.removeSuffix("\r") // remove the \r in case it has any in the end
        brokenLineCheck(line, s)?.let { return it }
        val parts = s.split(';')
        if (parts[0] != "DEVICES") return broken(line, "not a DEVICES line")

        val devices = ArrayList<DeviceEndpoint>()
        for (entry in parts.drop(1)) {
            val i = entry.lastIndexOf(':')
            if (i <= 0) return broken(line, "bad device entry")
            val id = entry.substring(0, i)
            if (!DEVICE_ID.matches(id)) return broken(line, "bad device id")
            val port = parseDigits(entry.substring(i + 1))?.takeIf { it in 1L..65_535L }?.toInt()
                ?: return broken(line, "bad port")
            if (devices.any { it.id == id }) return broken(line, "duplicate device id $id")
            devices += DeviceEndpoint(id, port)
        }
        return Discovery(devices)
    }

    private fun parseData(line: String, s: String): ParsedLine {
        val f = s.split(';')
        if (f.size != 4) return broken(line, "data line needs 4 fields, got ${f.size}")
        val seq =
            parseDigits(f[1])?.takeIf { it >= 1 } ?: return broken(line, "bad sequence number")
        val ts = parseDigits(f[2]) ?: return broken(line, "bad timestamp")
        if (!VALUE.matches(f[3])) return broken(line, "bad value")
        return DataEvent(seq, ts, f[3].toDouble())
    }

    private fun parseStatus(line: String, s: String): ParsedLine {
        // limit = 6: a semicolon inside the message text does not break the line.
        val f = s.split(';', limit = 6)
        if (f.size != 6) return broken(line, "status line needs 6 fields, got ${f.size}")
        val seq =
            parseDigits(f[1])?.takeIf { it >= 1 } ?: return broken(line, "bad sequence number")
        val ts = parseDigits(f[2]) ?: return broken(line, "bad timestamp")
        val level =
            StatusLevel.entries.firstOrNull { it.name == f[3] } ?: return broken(line, "bad level")
        if (!CODE.matches(f[4])) return broken(line, "bad code")
        if (f[5].isBlank()) return broken(line, "empty message")
        return StatusEvent(seq, ts, level, f[4], f[5])
    }

    /** Checks that apply to every line type. Returns Broken if the line must be rejected. */
    private fun brokenLineCheck(line: String, s: String): Broken? = when {
        s.isEmpty() -> broken(line, "empty line")
        s.length > MAX_LINE_LENGTH -> broken(line, "line too long")
        s.any { it.isISOControl() } -> broken(line, "control character")
        else -> null
    }

    /** ASCII digits only: no sign, no spaces, no other scripts, at most 18 digits (fits in Long). */
    private fun parseDigits(s: String?): Long? =
        if (!s.isNullOrEmpty() && s.length <= 18 && s.all { it in '0'..'9' }) s.toLong() else null

    private fun broken(raw: String, reason: String) = Broken(raw.take(MAX_RAW_KEPT), reason)
}
