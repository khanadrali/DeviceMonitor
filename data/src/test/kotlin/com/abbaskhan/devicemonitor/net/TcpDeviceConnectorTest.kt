package com.abbaskhan.devicemonitor.net

import com.abbaskhan.devicemonitor.device.DeviceConnection
import com.abbaskhan.devicemonitor.device.ReadResult
import com.abbaskhan.devicemonitor.protocol.Broken
import com.abbaskhan.devicemonitor.protocol.DataEvent
import com.abbaskhan.devicemonitor.protocol.LineParser
import com.abbaskhan.devicemonitor.protocol.StatusEvent
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** These tests use a real socket on this computer and a small fake device that follows a script. */
class TcpDeviceConnectorTest {

    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun startServer(script: (Socket) -> Unit): ServerSocket {
        val server = ServerSocket(0, 1, loopback)
        thread(isDaemon = true) {
            try {
                server.accept().use(script)
            } catch (_: Exception) {
                // the test ended and closed the server
            }
        }
        return server
    }

    private fun connect(server: ServerSocket): DeviceConnection = runBlocking {
        TcpDeviceConnector("127.0.0.1", server.localPort).connect()
    }

    private fun Socket.sendText(text: String) {
        getOutputStream().write(text.toByteArray(Charsets.UTF_8))
        getOutputStream().flush()
    }

    // ---- reading lines ----

    @Test
    fun `lines arrive one by one without the newline`() = runBlocking {
        val server = startServer { it.sendText("HELLO;id=DEV-01\nD;1;2;51.7\n") }
        val conn = connect(server)
        assertEquals(ReadResult.Line("HELLO;id=DEV-01"), conn.readLine(2_000))
        assertEquals(ReadResult.Line("D;1;2;51.7"), conn.readLine(2_000))
        conn.close()
        server.close()
    }

    @Test
    fun `a carriage return before the newline is left for the parser`() = runBlocking {
        val server = startServer { it.sendText("D;1;2;51.7\r\n") }
        val conn = connect(server)
        val line = assertIs<ReadResult.Line>(conn.readLine(2_000))
        assertIs<DataEvent>(LineParser.parseEvent(line.text))
        conn.close()
        server.close()
    }

    @Test
    fun `utf-8 text is decoded`() = runBlocking {
        val text = "S;5;6;ERROR;TEMP_HIGH;Sensor überhitzt 🔥"
        val server = startServer { it.sendText("$text\n") }
        val conn = connect(server)
        val line = assertIs<ReadResult.Line>(conn.readLine(2_000))
        assertEquals(text, line.text)
        assertIs<StatusEvent>(LineParser.parseEvent(line.text))
        conn.close()
        server.close()
    }

    @Test
    fun `invalid bytes do not throw and the line is rejected by the parser`() = runBlocking {
        val server = startServer {
            it.getOutputStream().write(byteArrayOf('D'.code.toByte(), ';'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte()))
            it.getOutputStream().flush()
        }
        val conn = connect(server)
        val line = assertIs<ReadResult.Line>(conn.readLine(2_000))
        assertIs<Broken>(LineParser.parseEvent(line.text))
        conn.close()
        server.close()
    }

    @Test
    fun `thousands of lines in one burst arrive complete and in order`() = runBlocking {
        val text = buildString { for (i in 1..5_000) append("D;$i;${i * 20};51.7\n") }
        val server = startServer { it.sendText(text) }
        val conn = connect(server)
        for (i in 1..5_000) {
            assertEquals(ReadResult.Line("D;$i;${i * 20};51.7"), conn.readLine(5_000), "line $i")
        }
        conn.close()
        server.close()
    }

    // ---- time limits ----

    @Test
    fun `no data gives a timeout and the connection stays usable`() = runBlocking {
        val release = CountDownLatch(1)
        val server = startServer {
            release.await(5, TimeUnit.SECONDS)
            it.sendText("D;1;2;51.7\n")
        }
        val conn = connect(server)
        val start = System.nanoTime()
        assertEquals(ReadResult.Timeout, conn.readLine(200))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(elapsedMs in 150..1_000, "timeout after $elapsedMs ms")

        release.countDown()
        assertEquals(ReadResult.Line("D;1;2;51.7"), conn.readLine(2_000))
        conn.close()
        server.close()
    }

    @Test
    fun `a partial line is kept across a timeout`() = runBlocking {
        val release = CountDownLatch(1)
        val server = startServer {
            it.sendText("D;1;2;5")
            release.await(5, TimeUnit.SECONDS)
            it.sendText("1.7\n")
        }
        val conn = connect(server)
        assertEquals(ReadResult.Timeout, conn.readLine(150))
        release.countDown()
        assertEquals(ReadResult.Line("D;1;2;51.7"), conn.readLine(2_000))
        conn.close()
        server.close()
    }

    @Test
    fun `a device that trickles bytes without a newline cannot hold the reader longer than the limit`() = runBlocking {
        val server = startServer { socket ->        // was: startServer {
            repeat(60) {
                socket.sendText("x")                // was: it.sendText("x")
                Thread.sleep(30)
            }
        }
        val conn = connect(server)
        val start = System.nanoTime()
        assertEquals(ReadResult.Timeout, conn.readLine(200))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(elapsedMs < 800, "the reader waited $elapsedMs ms")
        conn.close()
        server.close()
    }

    // ---- bad input ----

    @Test
    fun `an endless line is cut, reported as broken and reading continues`() = runBlocking {
        val server = startServer {
            it.sendText("x".repeat(200_000) + "\n")
            it.sendText("D;1;2;51.7\n")
        }
        val conn = connect(server)
        val first = assertIs<ReadResult.Line>(conn.readLine(5_000))
        assertTrue(first.text.length < 10_000, "the reader kept ${first.text.length} characters")
        assertIs<Broken>(LineParser.parseEvent(first.text))
        assertEquals(ReadResult.Line("D;1;2;51.7"), conn.readLine(5_000))
        conn.close()
        server.close()
    }

    // ---- closing and failing ----

    @Test
    fun `a device that closes the connection gives closed`() = runBlocking {
        val server = startServer { it.sendText("D;1;2;51.7\n") }
        val conn = connect(server)
        assertEquals(ReadResult.Line("D;1;2;51.7"), conn.readLine(2_000))
        assertEquals(ReadResult.Closed, conn.readLine(2_000))
        conn.close()
        server.close()
    }

    @Test
    fun `a half received line at the end is dropped`() = runBlocking {
        val server = startServer { it.sendText("D;1;2;5") }
        val conn = connect(server)
        assertEquals(ReadResult.Closed, conn.readLine(2_000))
        conn.close()
        server.close()
    }

    @Test
    fun `a refused connection is an IOException`() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort } // free port with nobody listening
        runBlocking {
            assertFailsWith<IOException> { TcpDeviceConnector("127.0.0.1", port).connect() }
        }
    }

    // ---- sending ----

    @Test
    fun `commands reach the device as lines`() = runBlocking {
        val received = CompletableFuture<List<String>>()
        val server = startServer { socket ->
            val reader = socket.getInputStream().bufferedReader()
            received.complete(listOf(reader.readLine(), reader.readLine()))
        }
        val conn = connect(server)
        conn.send("ACK;4\n")
        conn.send("RESEND;3;3\n")
        assertEquals(listOf("ACK;4", "RESEND;3;3"), received.get(5, TimeUnit.SECONDS))
        conn.close()
        server.close()
    }
}
