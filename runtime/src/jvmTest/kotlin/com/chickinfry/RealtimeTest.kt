package com.chickinfry

import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class RealtimeTest {
    @Test
    fun backoffResetsOnlyAfterAMatchingReady() = runBlocking {
        val arrivals = Collections.synchronizedList(mutableListOf<Long>())
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                arrivals += System.nanoTime()
                val index = arrivals.size - 1
                thread(isDaemon = true) { socket.use { peer(it, index) } }
            }
        }
        val transport = object : Transport {
            override suspend fun <T> invoke(operation: String, input: JsonObject, decode: (JsonObject) -> T): T =
                decode(buildJsonObject {
                    put("ticket", "10000000-0000-4000-8000-000000000001")
                    put("endpoint", "unused")
                })
        }
        val probe = RealtimeProbe(endpoint = { "ws://127.0.0.1:${server.localPort}/realtime" })
        val subscription = withContext(probe) { createRealtimeClient(transport).subscribe("orders") }
        try {
            withTimeout(10_000) { while (arrivals.size < 4) delay(20) }
        } finally {
            subscription.unsubscribe()
            server.close()
        }
        val gaps = arrivals.zipWithNext { earlier, later -> (later - earlier) / 1_000_000 }
        // A provisional ready (no matching confirmation) must keep growing the delay;
        // only the confirmed ready on the third socket brings it back to 500ms (else 2s).
        assertTrue(gaps[1] >= 950 && gaps[2] < 1_500, gaps.toString())
    }

    private fun peer(socket: Socket, index: Int) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val key = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }
            .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
        generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.count()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        output.flush()
        readFrame(input)
        if (index == 3) {
            while (input.read() >= 0) Unit
            return
        }
        val ready = """{"type":"ready","channel":"orders","cursor":""}"""
        writeFrame(output, ready)
        val confirmation = Json.parseToJsonElement(readFrame(input)).jsonObject["confirmation"]!!.jsonPrimitive.content
        if (index != 1) {
            writeFrame(output, ready.dropLast(1) + ""","confirmation":"$confirmation"}""")
            Thread.sleep(50)
        }
    }

    private fun readLine(input: DataInputStream): String {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
        }
    }

    private fun readFrame(input: DataInputStream): String {
        input.readUnsignedByte()
        var length = input.readUnsignedByte() and 0x7f
        if (length == 126) length = input.readUnsignedShort()
        val mask = ByteArray(4).also(input::readFully)
        val payload = ByteArray(length).also(input::readFully)
        return String(ByteArray(length) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() })
    }

    private fun writeFrame(output: OutputStream, text: String) {
        val payload = text.toByteArray()
        check(payload.size < 126)
        output.write(byteArrayOf(0x81.toByte(), payload.size.toByte()) + payload)
        output.flush()
    }
}
