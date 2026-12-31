package com.github.nordcoderd.ijrex.protocol

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

data class RexControlWelcome(
    val clientId: String?,
    val reconnectToken: String?,
    val maxMessageBytes: Int,
    val apiRevision: Int
)

data class RexSessionSummary(
    val sessionId: String,
    val label: String
)

data class RexCreatedSession(
    val sessionId: String,
    val firstWindowId: String?,
    val firstBlockId: String?
)

data class RexCreatedWindow(
    val windowId: String,
    val blockIds: List<String>
)

data class RexBlockInfo(
    val blockId: String,
    val label: String,
    val creatorName: String,
    val flavor: String
)

data class RexWindowInfo(
    val windowId: String,
    val label: String,
    val focusedBlockId: String?,
    val blocks: List<RexBlockInfo>
)

data class RexSessionView(
    val sessionId: String,
    val label: String,
    val activeWindowId: String?,
    val windows: List<RexWindowInfo>
) {
    fun containsBlock(blockId: String): Boolean =
        windows.any { window -> window.blocks.any { it.blockId == blockId } }
}

data class RexDataTicket(
    val ticketBase64Url: String,
    val expiresInMs: Long
)

class RexRpcException(
    val code: String,
    override val message: String,
    val status: Int
) : IOException("Rex RPC error ($code / $status): $message")

interface RexControlSession : Closeable {
    val welcome: RexControlWelcome
    fun listSessions(): List<RexSessionSummary>
    fun createSession(
        label: String,
        cwd: String? = null,
        cols: Int = 80,
        rows: Int = 24,
        windowLabel: String? = null,
        command: List<String>? = null,
        keepOpen: Boolean = false,
        shell: String? = null,
        env: Map<String, String> = emptyMap()
    ): RexCreatedSession

    fun newWindow(
        sessionId: String,
        windowLabel: String? = null,
        cwd: String? = null,
        cols: Int = 80,
        rows: Int = 24,
        command: List<String>? = null,
        keepOpen: Boolean = false,
        shell: String? = null,
        env: Map<String, String> = emptyMap()
    ): RexCreatedWindow

    fun attachSession(sessionId: String): RexSessionView
    fun attachAll(eventScope: String = "session"): List<RexSessionSummary>
    fun getSessionView(sessionId: String): RexSessionView
    fun ownBlocks(sessionId: String, blockIds: List<String>, mode: String = "take")
    fun connectData(sessionId: String, blockId: String): RexDataTicket
    fun terminalWrite(sessionId: String, blockId: String, data: String): Int
    fun terminalResize(sessionId: String, blockId: String, cols: Int, rows: Int)
    fun terminalTitle(sessionId: String, blockId: String): String? = null
    fun terminalFormatVt(sessionId: String, blockId: String): String
    fun terminalFormatMirrorVt(sessionId: String, blockId: String): String
    fun setSessionLabel(sessionId: String, label: String)
    fun setWindowLabel(sessionId: String, windowId: String, label: String)
    fun focusWindow(sessionId: String, windowId: String)
    fun moveWindow(sessionId: String, windowId: String, beforeWindowId: String?)
    fun closeWindow(sessionId: String, windowId: String)
    fun destroySession(sessionId: String)
}

class RexControlClient private constructor(
    private val ws: UnixWebSocketClient,
    override val welcome: RexControlWelcome,
    private val onEvent: ((JsonObject) -> Unit)? = null
) : RexControlSession {

    private val gson = Gson()
    private val nextId = AtomicLong(1)
    private val rpcLock = Any()
    private var bridgeResponses: LinkedBlockingQueue<Result<JsonObject>>? = null

    // Rex closes idle control sockets unless readMessage keeps answering WebSocket pings.
    private fun startBridgeReader() {
        val responses = LinkedBlockingQueue<Result<JsonObject>>()
        bridgeResponses = responses
        Thread.ofVirtual().name("ij-rex-control").start {
            try {
                while (true) responses.add(Result.success(readResponse()))
            } catch (e: Exception) {
                ws.close()
                responses.add(Result.failure(e))
            }
        }
    }

    private fun readResponse(): JsonObject {
        while (true) {
            val frame = ws.readMessage()
            if (frame.opcode == WebSocketFrame.OPCODE_CLOSE) throw IOException("Rex control connection closed")
            if (frame.opcode != WebSocketFrame.OPCODE_TEXT) continue
            val msg = JsonParser.parseString(frame.payload.decodeToString()).asJsonObject
            when (msg["type"]?.asString) {
                "response" -> return msg
                "event" -> onEvent?.invoke(msg)
            }
        }
    }

    override fun listSessions(): List<RexSessionSummary> =
        parseSessionSummaries(call("session.list", JsonObject()))

    override fun createSession(
        label: String,
        cwd: String?,
        cols: Int,
        rows: Int,
        windowLabel: String?,
        command: List<String>?,
        keepOpen: Boolean,
        shell: String?,
        env: Map<String, String>
    ): RexCreatedSession {
        val windowObj = JsonObject().apply {
            if (!windowLabel.isNullOrBlank()) addProperty("window_label", windowLabel)
            add("layout", buildTerminalLayout(cwd, cols, rows, command, keepOpen, shell, env))
        }
        val req = JsonObject().apply {
            if (label.isNotBlank()) addProperty("label", label)
            add("initial_windows", JsonArray().apply { add(windowObj) })
        }
        val payload = call("session.create", req)
        val sessionId = payload["session_id"].asString
        val firstWin = payload.getAsJsonArray("initial_windows")?.firstOrNull()?.asJsonObject
        val windowId = firstWin?.get("window_id")?.asString
        val blockId = firstWin?.getAsJsonArray("block_ids")?.firstOrNull()?.asString
        return RexCreatedSession(sessionId, windowId, blockId)
    }

    override fun newWindow(
        sessionId: String,
        windowLabel: String?,
        cwd: String?,
        cols: Int,
        rows: Int,
        command: List<String>?,
        keepOpen: Boolean,
        shell: String?,
        env: Map<String, String>
    ): RexCreatedWindow {
        val req = JsonObject().apply {
            addProperty("session_id", sessionId)
            if (!windowLabel.isNullOrBlank()) addProperty("window_label", windowLabel)
            add("layout", buildTerminalLayout(cwd, cols, rows, command, keepOpen, shell, env))
        }
        val payload = call("session.new_window", req)
        val windowId = payload["window_id"].asString
        val blockIds = payload.getAsJsonArray("block_ids")?.map { it.asString } ?: emptyList()
        return RexCreatedWindow(windowId, blockIds)
    }

    override fun attachSession(sessionId: String): RexSessionView {
        val payload = call("session.attach", sessionRequest(sessionId))
        return parseSessionView(payload.getAsJsonObject("view"))
    }

    override fun attachAll(eventScope: String): List<RexSessionSummary> {
        val req = JsonObject().apply { addProperty("event_scope", eventScope) }
        return parseSessionSummaries(call("session.attach_all", req))
    }

    private fun parseSessionSummaries(payload: JsonObject): List<RexSessionSummary> {
        val arr = payload.getAsJsonArray("sessions") ?: return emptyList()
        return arr.map { elem ->
            val obj = elem.asJsonObject
            RexSessionSummary(
                sessionId = obj["session_id"].asString,
                label = obj.stringOrEmpty("label")
            )
        }
    }

    override fun getSessionView(sessionId: String): RexSessionView =
        parseSessionView(call("session.view", sessionRequest(sessionId)))

    fun readNextEvent(): RexServerEvent? {
        while (true) {
            val frame = try {
                ws.readMessage()
            } catch (_: IOException) {
                return null
            }
            if (frame.opcode == WebSocketFrame.OPCODE_CLOSE) return null
            if (frame.opcode != WebSocketFrame.OPCODE_TEXT) continue
            val msg = runCatching {
                JsonParser.parseString(String(frame.payload, StandardCharsets.UTF_8)).asJsonObject
            }.getOrNull() ?: continue
            val parsed = RexServerEventParser.parse(msg)
            if (parsed != null) return parsed
        }
    }

    private fun parseSessionView(view: JsonObject): RexSessionView {
        val windows = view.getAsJsonArray("windows")?.map { winElem ->
            val w = winElem.asJsonObject
            val blocks = mutableListOf<RexBlockInfo>()
            w.getAsJsonArray("layers")?.forEach { layerElem ->
                layerElem.asJsonObject.getAsJsonArray("blocks")?.forEach { blockElem ->
                    val b = blockElem.asJsonObject
                    blocks.add(
                        RexBlockInfo(
                            blockId = b["block_id"].asString,
                            label = b.stringOrEmpty("label"),
                            creatorName = b.stringOrEmpty("creator_name"),
                            flavor = b.stringOrEmpty("flavor")
                        )
                    )
                }
            }
            RexWindowInfo(
                windowId = w["window_id"].asString,
                label = w.stringOrEmpty("label"),
                focusedBlockId = w.stringOrNull("focused_block_id"),
                blocks = blocks
            )
        } ?: emptyList()

        return RexSessionView(
            sessionId = view["session_id"].asString,
            label = view.stringOrEmpty("label"),
            activeWindowId = view.stringOrNull("active_window_id"),
            windows = windows
        )
    }

    override fun ownBlocks(sessionId: String, blockIds: List<String>, mode: String) {
        val req = JsonObject().apply {
            addProperty("session_id", sessionId)
            add("block_ids", JsonArray().apply { blockIds.forEach { add(it) } })
            addProperty("mode", mode)
        }
        call("session.own_block", req)
    }

    override fun connectData(sessionId: String, blockId: String): RexDataTicket {
        val req = JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("block_id", blockId)
            addProperty("data_ref_id", "terminal")
            addProperty("subprotocol", RexDataProtocol.SUBPROTOCOL_TERMINAL)
        }
        val payload = call("data.connect", req)
        return RexDataTicket(
            ticketBase64Url = payload["ticket"].asString,
            expiresInMs = payload["expires_in_ms"]?.asLong ?: 60_000L
        )
    }

    override fun terminalWrite(sessionId: String, blockId: String, data: String): Int {
        val req = JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("block_id", blockId)
            add("args", JsonObject().apply { addProperty("data", data) })
        }
        val payload = call("com.superlogical.terminal.write", req)
        return payload["bytes_written"]?.asInt ?: data.toByteArray(StandardCharsets.UTF_8).size
    }

    override fun terminalResize(sessionId: String, blockId: String, cols: Int, rows: Int) {
        val req = JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("block_id", blockId)
            add("args", JsonObject().apply {
                addProperty("columns", cols.coerceIn(1, 65535))
                addProperty("rows", rows.coerceIn(1, 65535))
            })
        }
        call("com.superlogical.terminal.resize", req)
    }

    override fun terminalTitle(sessionId: String, blockId: String): String? {
        val request = sessionRequest(sessionId).apply {
            addProperty("block_id", blockId)
            add("args", JsonObject())
        }
        return call("com.superlogical.terminal.title", request).stringOrNull("title")
    }

    override fun terminalFormatVt(sessionId: String, blockId: String): String =
        terminalFormat(sessionId, blockId) {
            addProperty("extra_cursor", true)
            addProperty("extra_style", true)
            addProperty("extra_modes", true)
        }

    override fun terminalFormatMirrorVt(sessionId: String, blockId: String): String =
        terminalFormat(sessionId, blockId) {
            addProperty("trim", true)
            addProperty("unwrap", true)
        }

    private fun terminalFormat(sessionId: String, blockId: String, configureArgs: JsonObject.() -> Unit): String {
        val req = JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("block_id", blockId)
            add("args", JsonObject().apply {
                addProperty("format", "vt")
                configureArgs()
            })
        }
        return call("com.superlogical.terminal.format", req).stringOrEmpty("content")
    }

    override fun setSessionLabel(sessionId: String, label: String) {
        val sanitized = sanitizeLabel(label)
        val req = sessionRequest(sessionId).apply {
            addProperty("label", sanitized)
        }
        call("session.set_label", req)
    }

    override fun setWindowLabel(sessionId: String, windowId: String, label: String) {
        val sanitized = sanitizeWindowLabel(label)
        val req = windowRequest(sessionId, windowId).apply {
            addProperty("label", sanitized)
        }
        call("session.set_window_label", req)
    }

    override fun focusWindow(sessionId: String, windowId: String) {
        call("session.focus_window", windowRequest(sessionId, windowId))
    }

    override fun moveWindow(sessionId: String, windowId: String, beforeWindowId: String?) {
        val req = windowRequest(sessionId, windowId).apply {
            if (!beforeWindowId.isNullOrBlank()) {
                addProperty("before_window_id", beforeWindowId)
            }
        }
        call("session.move_window", req)
    }

    override fun closeWindow(sessionId: String, windowId: String) {
        call("session.close_window", windowRequest(sessionId, windowId))
    }

    override fun destroySession(sessionId: String) {
        call("session.destroy", sessionRequest(sessionId))
    }

    private fun sessionRequest(sessionId: String): JsonObject =
        JsonObject().apply { addProperty("session_id", sessionId) }

    private fun windowRequest(sessionId: String, windowId: String): JsonObject =
        sessionRequest(sessionId).apply { addProperty("window_id", windowId) }

    fun call(method: String, payload: JsonObject? = null): JsonObject {
        synchronized(rpcLock) {
            val id = nextId.getAndIncrement().toString()
            val req = JsonObject().apply {
                addProperty("type", "request")
                addProperty("id", id)
                addProperty("method", method)
                if (payload != null) add("payload", payload)
            }
            ws.sendText(gson.toJson(req))

            while (true) {
                val msg = bridgeResponses?.take()?.getOrThrow() ?: readResponse()
                if (msg["id"]?.asString != id) continue
                val err = msg["error"]?.takeIf { it.isJsonObject }?.asJsonObject
                if (err != null) {
                    throw RexRpcException(
                        code = err["code"]?.asString ?: "internal",
                        message = err["message"]?.asString ?: "unknown error",
                        status = err["status"]?.asInt ?: 500
                    )
                }
                return msg["payload"]?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            }
        }
    }

    override fun close() {
        ws.close()
    }

    private fun buildTerminalLayout(
        cwd: String?,
        cols: Int,
        rows: Int,
        command: List<String>?,
        keepOpen: Boolean,
        shell: String?,
        env: Map<String, String>
    ): JsonObject {
        val options = JsonObject().apply {
            if (!shell.isNullOrBlank()) addProperty("shell", shell)
            if (!cwd.isNullOrBlank()) addProperty("cwd", cwd)
            add("size", JsonObject().apply {
                addProperty("columns", cols.coerceIn(1, 65535))
                addProperty("rows", rows.coerceIn(1, 65535))
            })
            if (!command.isNullOrEmpty()) {
                add("command", JsonArray().apply { command.forEach { add(it) } })
            }
            if (env.isNotEmpty()) {
                add("env", JsonObject().apply {
                    env.forEach { (k, v) -> addProperty(k, v) }
                })
            }
            if (keepOpen) {
                add("exit", JsonObject().apply {
                    addProperty("on_completion", false)
                })
            }
        }
        val block = JsonObject().apply {
            addProperty("flavor", TERMINAL_SHELL_FLAVOR)
            add("options", options)
        }
        return JsonObject().apply { add("block", block) }
    }

    companion object {
        const val SUBPROTOCOL_CONTROL = "rex.control.v1"
        const val API_REVISION = 31
        const val TERMINAL_SHELL_FLAVOR = "com.superlogical.terminal.shell"
        const val MAX_LABEL_LENGTH = 128
        const val MAX_WINDOW_LABEL_LENGTH = MAX_LABEL_LENGTH

        fun sanitizeLabel(raw: String): String =
            raw.filter { it >= ' ' && it != '\u007f' }
                .trim()
                .take(MAX_LABEL_LENGTH)
                .trimEnd()

        fun sanitizeWindowLabel(raw: String): String = sanitizeLabel(raw)

        fun connectBridge(socketPath: Path): RexControlClient =
            connect(socketPath, clientName = "ij-rex-bridge").apply { startBridgeReader() }

        fun connect(
            socketPath: Path,
            clientName: String = "ij-rex",
            clientVersion: String = "1.2.0",
            onEvent: ((JsonObject) -> Unit)? = null
        ): RexControlClient {
            val ws = UnixWebSocketClient.connect(socketPath, "/api/control", SUBPROTOCOL_CONTROL)
            try {
                val platform = detectPlatform()
                val hello = JsonObject().apply {
                    addProperty("type", "hello")
                    addProperty("api_revision", API_REVISION)
                    add("client", JsonObject().apply {
                        addProperty("kind", "cli")
                        addProperty("platform", platform)
                        addProperty("name", clientName)
                        addProperty("version", clientVersion)
                    })
                }
                val helloText = Gson().toJson(hello)
                ws.sendText(helloText)

                val frame = ws.readMessage()
                if (frame.opcode != WebSocketFrame.OPCODE_TEXT) {
                    throw IOException("Expected welcome text frame, got opcode ${frame.opcode}")
                }
                val obj = JsonParser.parseString(String(frame.payload, StandardCharsets.UTF_8)).asJsonObject
                if (obj["type"]?.asString != "welcome" || obj["protocol"]?.asString != SUBPROTOCOL_CONTROL) {
                    throw IOException("Unexpected welcome response: $obj")
                }
                val clientObj = obj["client"]?.takeIf { it.isJsonObject }?.asJsonObject
                val limitsObj = obj["limits"]?.takeIf { it.isJsonObject }?.asJsonObject
                val welcome = RexControlWelcome(
                    clientId = clientObj?.get("id")?.asString,
                    reconnectToken = clientObj?.get("reconnect_token")?.asString,
                    maxMessageBytes = limitsObj?.get("max_message_bytes")?.asInt ?: 65_536,
                    apiRevision = obj["api_revision"]?.asInt ?: 0
                )
                return RexControlClient(ws, welcome, onEvent)
            } catch (e: Exception) {
                ws.close()
                throw e
            }
        }

        private fun detectPlatform(): String {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return when {
                os.contains("mac") -> "macos"
                os.contains("linux") -> "linux"
                os.contains("win") -> "windows"
                os.contains("freebsd") -> "freebsd"
                else -> "other"
            }
        }
    }
}

internal fun JsonObject.stringOrNull(key: String): String? =
    this[key]?.takeIf { it.isJsonPrimitive }?.asString

internal fun JsonObject.stringOrEmpty(key: String): String =
    stringOrNull(key).orEmpty()

internal fun JsonObject.objectOrNull(key: String): JsonObject? =
    this[key]?.takeIf { it.isJsonObject }?.asJsonObject
