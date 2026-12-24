package com.gmch.codexremote

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

class WebSocketTunnelTest {
    private fun frame(op: Int, text: String, fin: Boolean = true): ByteArray {
        val bytes = text.toByteArray()
        return byteArrayOf(((if (fin) 128 else 0) or op).toByte(), bytes.size.toByte()) + bytes
    }
    @Test fun fragmentsAndInterleavedPingAreHandledWithoutDroppingText() {
        val output = ByteArrayOutputStream()
        val client = WebSocketTunnel((frame(1, "hel", false) + frame(9, "ping") + frame(0, "lo")).inputStream(), output)
        assertEquals("hello", client.input.bufferedReader().readLine())
        val pong = output.toByteArray()
        assertEquals(0x8a, pong[0].toInt() and 255)
        assertEquals(0x84, pong[1].toInt() and 255)
        assertEquals("ping", ByteArray(4) { (pong[6 + it].toInt() xor pong[2 + it].toInt()).toByte() }.toString(Charsets.UTF_8))
    }
    @Test fun outgoingFramesAreMaskedAndUseExtendedLengths() {
        val output = ByteArrayOutputStream()
        val client = WebSocketTunnel(byteArrayOf().inputStream(), output)
        val message = "测".repeat(150)
        client.output.write((message + "\n").toByteArray())
        val data = output.toByteArray()
        assertEquals(254, data[1].toInt() and 255)
        val length = ((data[2].toInt() and 255) shl 8) or (data[3].toInt() and 255)
        assertEquals(message.toByteArray().size, length)
        assertEquals(message, ByteArray(length) { (data[8 + it].toInt() xor data[4 + it % 4].toInt()).toByte() }.toString(Charsets.UTF_8))
    }
    @Test(expected = IllegalStateException::class) fun invalidContinuationIsRejected() {
        WebSocketTunnel(frame(0, "bad").inputStream(), ByteArrayOutputStream()).input.read()
    }
    @Test fun handshakeValidatesAcceptHeader() {
        var response: InputStream? = null
        val request = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(b: Int) { request.write(b) }
            override fun flush() {
                val key = request.toString().lineSequence().first { it.startsWith("Sec-WebSocket-Key:") }.substringAfter(':').trim()
                val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                response = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".byteInputStream()
            }
        }
        val input = object : InputStream() { override fun read() = response!!.read() }
        WebSocketTunnel(input, output).handshake()
    }

    @Test fun bulkWriteAndMultiMessageReadRoundTripAcrossScratchBoundary() {
        val output = ByteArrayOutputStream()
        val large = (0 until 70_000).map { ('A' + (it % 26)) }.joinToString("")
        val tunnel = WebSocketTunnel((frame(1, "one") + frame(1, "two")).inputStream(), output)
        tunnel.output.write((large + "\n" + "tail\n").toByteArray())
        val raw = output.toByteArray()
        // First frame uses 64-bit extended length (255 + 8 bytes length + 4 bytes mask = 14-byte header).
        assertEquals(255, raw[1].toInt() and 255)
        val mask1 = raw.copyOfRange(10, 14)
        val unmasked1 = ByteArray(large.length) { i -> (raw[14 + i].toInt() xor mask1[i and 3].toInt()).toByte() }
        assertEquals(large, unmasked1.toString(Charsets.UTF_8))
        // Second frame ("tail") follows immediately at offset 14 + 70_000.
        val pos2 = 14 + large.length
        assertEquals(4, raw[pos2 + 1].toInt() and 127)
        val mask2 = raw.copyOfRange(pos2 + 2, pos2 + 6)
        val unmasked2 = ByteArray(4) { i -> (raw[pos2 + 6 + i].toInt() xor mask2[i and 3].toInt()).toByte() }
        assertEquals("tail", unmasked2.toString(Charsets.UTF_8))
        val reader = tunnel.input.bufferedReader()
        assertEquals("one", reader.readLine())
        assertEquals("two", reader.readLine())
    }
}
