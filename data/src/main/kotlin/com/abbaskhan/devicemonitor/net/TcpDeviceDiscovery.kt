package com.abbaskhan.devicemonitor.net

import com.abbaskhan.devicemonitor.device.DiscoveryResult
import com.abbaskhan.devicemonitor.device.ReadResult
import com.abbaskhan.devicemonitor.protocol.Broken
import com.abbaskhan.devicemonitor.protocol.Discovery
import com.abbaskhan.devicemonitor.protocol.LineParser
import com.abbaskhan.devicemonitor.device.DeviceDiscovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Asks the discovery service (brief, section 1): connect to port 7000, read one line `DEVICES;...`, and the service
 * closes the connection. Never throws for network problems: they become [DiscoveryResult.Failed] with a reason for
 * the screen. [timeoutMs] limits both the connect and the wait for the answer.
 */
class TcpDeviceDiscovery(
    private val host: String = "localhost",
    private val port: Int = 7_000,
    private val timeoutMs: Int = 2_000,
) : DeviceDiscovery {

    override suspend fun discover(): DiscoveryResult = withContext(Dispatchers.IO) {
        try {
                Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                when (val read = LineReader(socket).read(timeoutMs.toLong())) {
                    is ReadResult.Line -> when (val parsed = LineParser.parseDiscovery(read.text)) {
                        is Discovery -> DiscoveryResult.Found(parsed.devices)
                        is Broken -> DiscoveryResult.Failed("unusable answer from the discovery service: ${parsed.reason}")
                        else -> DiscoveryResult.Failed("unexpected answer from the discovery service")
                    }
                    ReadResult.Timeout -> DiscoveryResult.Failed("no answer from the discovery service within $timeoutMs ms")
                    ReadResult.Closed -> DiscoveryResult.Failed("the discovery service closed the connection without an answer")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiscoveryResult.Failed("cannot reach the discovery service at $host:$port: ${e.message ?: e::class.java.simpleName}")
        }
    }
}
