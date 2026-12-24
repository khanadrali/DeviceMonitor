package com.abbaskhan.devicemonitor.net

import com.abbaskhan.devicemonitor.device.DeviceConnection
import com.abbaskhan.devicemonitor.device.DeviceConnector
import com.abbaskhan.devicemonitor.device.ReadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Opens TCP connections to ONE device. A refused connection (the device is down, see the brief, section 5) or a
 * timeout is thrown as an IOException; the worker turns it into "connecting / reconnecting" with backoff.
 */
class TcpDeviceConnector(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = 2_000,
) : DeviceConnector {

    override suspend fun connect(): DeviceConnection = withContext(Dispatchers.IO) {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true // commands are tiny; do not wait to bundle them
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            TcpDeviceConnection(socket)
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
    }
}

/**
 * One open connection. Blocking socket calls run on the IO dispatcher.
 * Known limits: a read cannot be cancelled in the middle, so Stop waits at most one read timeout (200 ms while
 * connected, 3 s while waiting for HELLO). A send cannot time out; commands are a few bytes, so this would need a
 * device that stops reading entirely.
 */
internal class TcpDeviceConnection(private val socket: Socket) : DeviceConnection {

    private val reader = LineReader(socket)
    private val output = socket.getOutputStream()

    override suspend fun readLine(timeoutMs: Long): ReadResult = withContext(Dispatchers.IO) {
        reader.read(timeoutMs)
    }

    override suspend fun send(command: String) = withContext(Dispatchers.IO) {
        output.write(command.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    override fun close() {
        runCatching { socket.close() }
    }
}
