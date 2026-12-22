package com.github.nordcoderd.ijrex.bridge

import com.github.nordcoderd.ijrex.protocol.RexDataHandshake
import com.github.nordcoderd.ijrex.protocol.RexDataProtocol
import com.github.nordcoderd.ijrex.protocol.UnixWebSocketClient
import com.github.nordcoderd.ijrex.protocol.WebSocketFrame
import java.io.Closeable
import java.io.IOException
import java.nio.file.Path

interface RexDataStream : Closeable {
    fun handshake(ticketBase64Url: String): RexDataHandshake.Welcome
    fun readChunk(): ByteArray?
}

class UnixRexDataStream(
    private val socketPath: Path
) : RexDataStream {
    private var ws: UnixWebSocketClient? = null

    override fun handshake(ticketBase64Url: String): RexDataHandshake.Welcome {
        val client = UnixWebSocketClient.connect(
            socketPath = socketPath,
            requestPath = "/api/data",
            subprotocol = RexDataProtocol.SUBPROTOCOL_TERMINAL
        )
        ws = client
        client.sendBinary(RexDataProtocol.encodeHelloFromBase64Url(ticketBase64Url))
        val frame = client.readMessage()
        if (frame.opcode != WebSocketFrame.OPCODE_BINARY) {
            throw IOException("Expected binary data handshake response, got opcode ${frame.opcode}")
        }
        return when (val decoded = RexDataProtocol.decodeHandshake(frame.payload)) {
            is RexDataHandshake.Welcome -> decoded
            is RexDataHandshake.Reject -> throw IOException("Rex data handshake rejected with reason 0x${decoded.reason.toString(16)}")
        }
    }

    override fun readChunk(): ByteArray? {
        val client = ws ?: return null
        try {
            while (true) {
                val frame = client.readMessage()
                when (frame.opcode) {
                    WebSocketFrame.OPCODE_BINARY -> return frame.payload
                    WebSocketFrame.OPCODE_CLOSE -> return null
                }
            }
        } catch (_: IOException) {
            return null
        }
    }

    override fun close() {
        ws?.close()
    }
}
