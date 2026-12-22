package com.github.nordcoderd.ijrex.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class RexDataStreamFilterTest {

    @Test
    fun `encodes 17-byte HELLO frame from base64url ticket`() {
        // 16 bytes: 0x00..0x0f -> base64url without padding: AAECAwQFBgcICQoLDA0ODw
        val frame = RexDataProtocol.encodeHelloFromBase64Url("AAECAwQFBgcICQoLDA0ODw")
        assertEquals(17, frame.size)
        assertEquals(0x01.toByte(), frame[0])
        for (i in 0 until 16) {
            assertEquals(i.toByte(), frame[i + 1])
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects ticket that does not decode to 16 bytes`() {
        RexDataProtocol.encodeHello(ByteArray(15))
    }

    @Test
    fun `decodes 32-byte WELCOME including unsigned 64-bit nonce`() {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x81.toByte())
        val token = ByteArray(16) { (it + 10).toByte() }
        buf.put(token)
        buf.put(byteArrayOf(0, 0, 0))
        buf.putInt(60_000)
        // High bit set (unsigned > Long.MAX_VALUE)
        val unsignedNonce = java.lang.Long.parseUnsignedLong("18446744073709551610")
        buf.putLong(unsignedNonce)

        val response = RexDataProtocol.decodeHandshake(buf.array())
        assertTrue(response is RexDataHandshake.Welcome)
        val welcome = response as RexDataHandshake.Welcome
        assertArrayEquals(token, welcome.reconnectToken)
        assertEquals(60_000L, welcome.resumeTtlMs)
        assertEquals(unsignedNonce, welcome.channelNonce)
        assertEquals("18446744073709551610", welcome.nonceDecimal)
    }

    @Test
    fun `decodes 2-byte REJECT frame`() {
        val response = RexDataProtocol.decodeHandshake(byteArrayOf(0x82.toByte(), 0x07))
        assertEquals(RexDataHandshake.Reject(0x07), response)
    }

    @Test
    fun `skips initial GHOSTSNP snapshot and strips matching Rex APC messages`() {
        val nonce = 4456565058023659230L
        val events = mutableListOf<RexStreamControlMessage>()
        val decoder = RexTerminalStreamDecoder(nonce) { events.add(it) }

        val snapshot = "GHOSTSNP\u0000\u0001\u0002binary-grid-state".toByteArray(StandardCharsets.ISO_8859_1)
        val resizeApc = "\u001b_rex1;$nonce;{\"type\":\"resize\",\"cols\":120,\"rows\":40,\"cell_width_px\":8,\"cell_height_px\":16,\"owner\":\"client:rex-app\"}\u001b\\"
        val liveText = "hello \u001b[32mworld\u001b[0m\r\n"
        val exitApc = "\u001b_rex1;$nonce;{\"type\":\"child_exited\",\"exit_code\":42}\u001b\\"

        val combined = snapshot +
            resizeApc.toByteArray(StandardCharsets.UTF_8) +
            liveText.toByteArray(StandardCharsets.UTF_8) +
            exitApc.toByteArray(StandardCharsets.UTF_8)

        val out = decoder.feed(combined)
        assertEquals(liveText, String(out, StandardCharsets.UTF_8))
        assertEquals(2, events.size)
        assertEquals(RexStreamControlMessage.Resize(120, 40, "client:rex-app"), events[0])
        assertEquals(RexStreamControlMessage.ChildExited(42), events[1])
    }

    @Test
    fun `handles APC boundaries split one byte at a time`() {
        val nonce = 123456789L
        val events = mutableListOf<RexStreamControlMessage>()
        val decoder = RexTerminalStreamDecoder(nonce) { events.add(it) }

        val payload = (
            "GHOSTSNP_FAKE_SNAPSHOT_BYTES" +
                "\u001b_rex1;$nonce;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                "prompt$ " +
                "\u001b_rex1;$nonce;{\"type\":\"theme\",\"scheme\":\"dark\"}\u001b\\" +
                "ls\r\n" +
                "\u001b_rex1;$nonce;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\"
            ).toByteArray(StandardCharsets.UTF_8)

        val collected = ByteArrayOutputStream()
        for (b in payload) {
            collected.write(decoder.feed(byteArrayOf(b)))
        }

        assertEquals("prompt$ ls\r\n", collected.toString(StandardCharsets.UTF_8))
        assertEquals(
            listOf(
                RexStreamControlMessage.Resize(80, 24),
                RexStreamControlMessage.Theme("dark"),
                RexStreamControlMessage.ChildExited(0)
            ),
            events
        )
    }

    @Test
    fun `preserves spoofed APC sequences with wrong nonce`() {
        val nonce = 777L
        val events = mutableListOf<RexStreamControlMessage>()
        val decoder = RexTerminalStreamDecoder(nonce) { events.add(it) }

        val spoofed = "\u001b_rex1;999;{\"type\":\"child_exited\",\"exit_code\":1}\u001b\\"
        val stream = (
            "GHOSTSNP" +
                "\u001b_rex1;$nonce;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                "before" + spoofed + "after"
            ).toByteArray(StandardCharsets.UTF_8)

        val out = String(decoder.feed(stream), StandardCharsets.UTF_8)
        assertEquals("before${spoofed}after", out)
        assertEquals(listOf(RexStreamControlMessage.Resize(80, 24)), events)
    }
}
