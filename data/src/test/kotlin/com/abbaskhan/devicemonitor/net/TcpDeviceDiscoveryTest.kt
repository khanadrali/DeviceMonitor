package com.abbaskhan.devicemonitor.net

import com.abbaskhan.devicemonitor.device.DiscoveryResult
import com.abbaskhan.devicemonitor.protocol.DeviceEndpoint
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TcpDeviceDiscoveryTest {

    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun startServer(script: (Socket) -> Unit): ServerSocket {
        val server = ServerSocket(0, 1, loopback)
        thread(isDaemon = true) {
            try {
                server.accept().use(script)
            } catch (_: Exception) {
            }
        }
        return server
    }

    private fun discover(server: ServerSocket, timeoutMs: Int = 2_000): DiscoveryResult = runBlocking {
        TcpDeviceDiscovery("127.0.0.1", server.localPort, timeoutMs).discover()
    }

    private fun Socket.sendText(text: String) {
        getOutputStream().write(text.toByteArray(Charsets.UTF_8))
        getOutputStream().flush()
    }

    @Test
    fun `devices are found`() {
        val server = startServer { it.sendText("DEVICES;DEV-01:7001;DEV-02:7002;DEV-03:7003\n") }
        val result = assertIs<DiscoveryResult.Found>(discover(server))
        assertEquals(
            listOf(DeviceEndpoint("DEV-01", 7001), DeviceEndpoint("DEV-02", 7002), DeviceEndpoint("DEV-03", 7003)),
            result.devices,
        )
        server.close()
    }

    @Test
    fun `no devices is a valid answer and not an error`() {
        val server = startServer { it.sendText("DEVICES\n") }
        assertEquals(DiscoveryResult.Found(emptyList()), discover(server))
        server.close()
    }

    @Test
    fun `an unusable answer is reported as failed`() {
        val server = startServer { it.sendText("hello there\n") }
        val result = assertIs<DiscoveryResult.Failed>(discover(server))
        assertTrue(result.reason.contains("unusable answer"), result.reason)
        server.close()
    }

    @Test
    fun `a service that closes without answering is reported as failed`() {
        val server = startServer { }
        val result = assertIs<DiscoveryResult.Failed>(discover(server))
        assertTrue(result.reason.contains("without an answer"), result.reason)
        server.close()
    }

    @Test
    fun `a service that never answers is reported as failed after the time limit`() {
        val release = CountDownLatch(1)
        val server = startServer { release.await(5, TimeUnit.SECONDS) }
        val start = System.nanoTime()
        val result = assertIs<DiscoveryResult.Failed>(discover(server, timeoutMs = 300))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(elapsedMs < 2_000, "waited $elapsedMs ms")
        assertTrue(result.reason.contains("no answer"), result.reason)
        release.countDown()
        server.close()
    }

    @Test
    fun `a service that is not running is reported as failed`() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val result = runBlocking { TcpDeviceDiscovery("127.0.0.1", port, 500).discover() }
        val failed = assertIs<DiscoveryResult.Failed>(result)
        assertTrue(failed.reason.contains("cannot reach"), failed.reason)
    }
}
