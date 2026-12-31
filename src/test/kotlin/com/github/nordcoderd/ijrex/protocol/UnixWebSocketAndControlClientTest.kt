package com.github.nordcoderd.ijrex.protocol

import com.github.nordcoderd.ijrex.idea.RexSessionSyncEngine
import com.github.nordcoderd.ijrex.idea.RexTabHost
import com.github.nordcoderd.ijrex.idea.RexTabTitleResolver
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class UnixWebSocketAndControlClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `performs control handshake, RPC roundtrips, ping pong, and error handling over Unix socket`() {
        val sockPath = tempFolder.root.toPath().resolve("rex-test.sock")
        val executor = Executors.newSingleThreadExecutor()
        val idlePong = CountDownLatch(1)

        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(sockPath))

            val serverFuture = executor.submit {
                server.accept().use { ch ->
                    performServerUpgrade(ch, "rex.control.v1")

                    // Expect hello under 512 bytes
                    val helloBytes = readServerFrame(ch).second
                    assertTrue("hello must be < 512 bytes", helloBytes.size < 512)
                    val hello = JsonParser.parseString(String(helloBytes, StandardCharsets.UTF_8)).asJsonObject
                    assertEquals("hello", hello["type"].asString)
                    assertEquals(31, hello["api_revision"].asInt)

                    sendServerFrame(
                        ch, 0x1,
                        """{"type":"welcome","protocol":"rex.control.v1","limits":{"max_message_bytes":1048576},"client":{"id":"client:test-1","reconnect_token":"tok123"},"api_revision":31}"""
                            .toByteArray(StandardCharsets.UTF_8)
                    )

                    // Send a Ping before handling next RPC to verify automatic Pong
                    sendServerFrame(ch, 0x9, "ping-payload".toByteArray(StandardCharsets.UTF_8))

                    // Loop handling RPC requests until client closes
                    while (true) {
                        val (op, data) = readServerFrame(ch)
                        if (op == 0x8) break
                        if (op == 0xA) {
                            if (data.decodeToString() == "idle") {
                                idlePong.countDown()
                                continue
                            }
                            assertEquals("ping-payload", String(data, StandardCharsets.UTF_8))
                            continue
                        }
                        val req = JsonParser.parseString(String(data, StandardCharsets.UTF_8)).asJsonObject
                        val id = req["id"].asString
                        val method = req["method"].asString
                        val payload = req["payload"]?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()

                        // Emit an unsolicited event before response
                        sendServerFrame(
                            ch, 0x1,
                            """{"type":"event","seq":1,"payload":{"type":"session_created","payload":{"session":{"session_id":"session:s1","label":"idea:ij-rex"}}}}"""
                                .toByteArray(StandardCharsets.UTF_8)
                        )

                        val reply = when (method) {
                            "session.list" ->
                                """{"type":"response","id":"$id","seq":1,"payload":{"sessions":[{"session_id":"session:s1","label":"idea:ij-rex"}]}}"""
                            "session.create" -> {
                                val firstLayout = payload.getAsJsonArray("initial_windows")[0].asJsonObject["layout"].asJsonObject
                                val opts = firstLayout["block"].asJsonObject["options"].asJsonObject
                                assertEquals("/bin/bash", opts.stringOrNull("shell"))
                                assertEquals("1", opts["env"].asJsonObject["CUSTOM_VAR"].asString)
                                """{"type":"response","id":"$id","seq":1,"payload":{"session_id":"session:s2","initial_windows":[{"window_id":"window:w1","block_ids":["block:b1"],"revision":1}]}}"""
                            }
                            "com.superlogical.terminal.title" -> {
                                assertEquals("session:s1", payload["session_id"].asString)
                                assertEquals("block:b1", payload["block_id"].asString)
                                assertEquals(JsonObject(), payload["args"])
                                """{"type":"response","id":"$id","payload":{"title":"⠇ Review sample project | demo","owner":{"pid":1234,"name":"codex"}}}"""
                            }
                            "session.attach" ->
                                """{"type":"response","id":"$id","seq":1,"payload":{"client_id":"client:test-1","view":{"revision":1,"session_id":"${payload["session_id"].asString}","label":"idea:ij-rex","active_window_id":"window:12345678-1234-4321-8000-0000abcdef12","windows":[{"window_id":"window:12345678-1234-4321-8000-0000abcdef12","label":"Window abcdef12","focused_block_id":"block:b1","layers":[{"layer_id":"layer:l1","kind":"tiled","blocks":[{"block_id":"block:b1","label":"shell","creator_name":"com.superlogical.terminal","flavor":"com.superlogical.terminal.shell"}]}]}]}}}"""
                            "data.connect" ->
                                """{"type":"response","id":"$id","seq":1,"payload":{"ticket":"AAECAwQFBgcICQoLDA0ODw","expires_in_ms":60000}}"""
                            "com.superlogical.terminal.write" -> {
                                val text = payload["args"].asJsonObject["data"].asString
                                """{"type":"response","id":"$id","seq":1,"payload":{"bytes_written":${text.toByteArray().size}}}"""
                            }
                            "com.superlogical.terminal.format" ->
                                """{"type":"response","id":"$id","seq":1,"payload":{"content":"\u001b[32mhello\u001b[0m"}}"""
                            "com.superlogical.terminal.resize" ->
                                """{"type":"response","id":"$id","seq":1,"payload":{}}"""
                            "session.set_label" -> {
                                assertEquals("session:s2", payload["session_id"].asString)
                                assertEquals("fix-auth", payload["label"].asString)
                                """{"type":"response","id":"$id","seq":1,"payload":{"revision":2}}"""
                            }
                            "session.set_window_label" -> {
                                assertEquals("session:s2", payload["session_id"].asString)
                                assertEquals("window:w1", payload["window_id"].asString)
                                assertEquals("Logs", payload["label"].asString)
                                """{"type":"response","id":"$id","seq":1,"payload":{"revision":2}}"""
                            }
                            "session.focus_window" -> {
                                assertEquals("session:s2", payload["session_id"].asString)
                                assertEquals("window:w1", payload["window_id"].asString)
                                """{"type":"response","id":"$id","seq":1,"payload":{"revision":3}}"""
                            }
                            "session.move_window" -> {
                                assertEquals("session:s2", payload["session_id"].asString)
                                assertEquals("window:w1", payload["window_id"].asString)
                                val before = payload.stringOrNull("before_window_id")
                                assertTrue(before == "window:w2" || before == null)
                                """{"type":"response","id":"$id","seq":1,"payload":{"revision":4}}"""
                            }
                            "session.close_window" -> {
                                assertEquals("session:s2", payload["session_id"].asString)
                                assertEquals("window:w1", payload["window_id"].asString)
                                """{"type":"response","id":"$id","seq":1,"payload":{"revision":2}}"""
                            }
                            "session.destroy" ->
                                """{"type":"response","id":"$id","seq":1,"error":{"code":"session_not_found","message":"no such session","status":404}}"""
                            else ->
                                """{"type":"response","id":"$id","seq":1,"error":{"code":"method_not_found","message":"unknown $method","status":404}}"""
                        }
                        sendServerFrame(ch, 0x1, reply.toByteArray(StandardCharsets.UTF_8))
                        if (method == "data.connect") {
                            sendServerFrame(ch, 0x9, "idle".toByteArray())
                        }
                    }
                }
            }

            try {
                RexControlClient.connectBridge(sockPath).use { client ->
                    assertEquals("client:test-1", client.welcome.clientId)
                    assertEquals(1_048_576, client.welcome.maxMessageBytes)

                    val sessions = client.listSessions()
                    assertEquals(listOf(RexSessionSummary("session:s1", "idea:ij-rex")), sessions)

                    val created = client.createSession(
                        label = "idea:ij-rex",
                        cwd = "/tmp",
                        cols = 100,
                        rows = 30,
                        shell = "/bin/bash",
                        env = mapOf("CUSTOM_VAR" to "1")
                    )
                    assertEquals("session:s2", created.sessionId)
                    assertEquals("block:b1", created.firstBlockId)

                    val view = client.attachSession("session:s2")
                    assertEquals("session:s2", view.sessionId)
                    assertEquals(1, view.windows.size)
                    assertEquals("block:b1", view.windows[0].blocks[0].blockId)

                    val host = object : RexTabHost {
                        override fun openAttachedTab(sessionId: String, windowId: String, blockId: String, title: String, focus: Boolean) = error("already claimed")
                        override fun closeTab(windowId: String) = error("unexpected close")
                        override fun renameTab(windowId: String, newTitle: String) = error("unexpected rename")
                    }
                    val engine = RexSessionSyncEngine("sample-session", "session:s1", host)
                    val binding = engine.claimOrCreateWindowForIdeaTab(client, null, "Rex")
                    val title = RexTabTitleResolver.resolveTitleFromLaunch(
                        emptyList(), mapOf("IJ_REX_BRIDGE" to "1", "IJ_REX_TAB_TITLE" to binding.label),
                        listOf("shell", "shell #2")
                    )
                    assertEquals("⠇ Review sample project | demo", title)

                    val ticket = client.connectData("session:s2", "block:b1")
                    assertEquals("AAECAwQFBgcICQoLDA0ODw", ticket.ticketBase64Url)
                    assertEquals(60_000L, ticket.expiresInMs)
                    assertTrue("No pong before next terminal input", idlePong.await(3, TimeUnit.SECONDS))

                    val written = client.terminalWrite("session:s2", "block:b1", "echo hi\n")
                    assertEquals(8, written)

                    client.terminalResize("session:s2", "block:b1", 120, 40)

                    val vt = client.terminalFormatVt("session:s2", "block:b1")
                    assertEquals("\u001b[32mhello\u001b[0m", vt)

                    client.setSessionLabel("session:s2", "  fix-auth\n")
                    client.setWindowLabel("session:s2", "window:w1", "  Logs\n")
                    client.focusWindow("session:s2", "window:w1")
                    client.moveWindow("session:s2", "window:w1", "window:w2")
                    client.moveWindow("session:s2", "window:w1", null)

                    client.closeWindow("session:s2", "window:w1")

                    val err = runCatching { client.destroySession("session:missing") }.exceptionOrNull()
                    assertTrue(err is RexRpcException)
                    val rpcErr = err as RexRpcException
                    assertEquals("session_not_found", rpcErr.code)
                    assertEquals(404, rpcErr.status)
                }
                serverFuture.get()
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private fun performServerUpgrade(ch: SocketChannel, subprotocol: String) {
        val raw = ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(1024)
        while (!raw.toString(StandardCharsets.ISO_8859_1).contains("\r\n\r\n")) {
            buf.clear()
            val n = ch.read(buf)
            if (n <= 0) error("EOF during upgrade")
            raw.write(buf.array(), 0, n)
        }
        val headers = raw.toString(StandardCharsets.ISO_8859_1)
        val keyLine = headers.lines().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
        val key = keyLine.substringAfter(":").trim()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(StandardCharsets.ISO_8859_1))
        )
        val resp = (
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n" +
                "Sec-WebSocket-Protocol: $subprotocol\r\n\r\n"
            ).toByteArray(StandardCharsets.ISO_8859_1)
        writeFully(ch, resp)
    }

    private fun readServerFrame(ch: SocketChannel): Pair<Int, ByteArray> {
        val h = readExact(ch, 2)
        val op = h[0].toInt() and 0x0F
        val masked = (h[1].toInt() and 0x80) != 0
        var len = (h[1].toInt() and 0x7F).toLong()
        if (len == 126L) {
            val ext = readExact(ch, 2)
            len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            len = ByteBuffer.wrap(readExact(ch, 8)).long
        }
        val mask = if (masked) readExact(ch, 4) else null
        val payload = readExact(ch, len.toInt())
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return op to payload
    }

    private fun sendServerFrame(ch: SocketChannel, opcode: Int, payload: ByteArray) {
        val out = ByteArrayOutputStream()
        out.write(0x80 or opcode)
        when {
            payload.size < 126 -> out.write(payload.size)
            payload.size < 65536 -> {
                out.write(126)
                out.write((payload.size ushr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(127)
                out.write(ByteBuffer.allocate(8).putLong(payload.size.toLong()).array())
            }
        }
        out.write(payload)
        writeFully(ch, out.toByteArray())
    }

    private fun readExact(ch: SocketChannel, n: Int): ByteArray {
        val buf = ByteBuffer.allocate(n)
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) error("Unexpected EOF")
        }
        return buf.array()
    }

    private fun writeFully(ch: SocketChannel, bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            ch.write(buf)
        }
    }
}
