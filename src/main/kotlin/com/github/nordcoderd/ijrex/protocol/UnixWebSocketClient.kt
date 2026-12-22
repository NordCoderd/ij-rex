package com.github.nordcoderd.ijrex.protocol

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class WebSocketFrame(
    val opcode: Int,
    val payload: ByteArray
) {
    companion object {
        const val OPCODE_CONTINUATION = 0x0
        const val OPCODE_TEXT = 0x1
        const val OPCODE_BINARY = 0x2
        const val OPCODE_CLOSE = 0x8
        const val OPCODE_PING = 0x9
        const val OPCODE_PONG = 0xA
    }
}

class UnixWebSocketClient private constructor(
    private val channel: SocketChannel,
    initialBytes: ByteArray
) : Closeable {

    private val writeLock = Any()
    private val readLock = Any()
    private val random = SecureRandom()
    private var readBuf = ByteArray(8192)
    private var readPos = 0
    private var readLen = 0

    @Volatile
    private var closed = false

    init {
        if (initialBytes.isNotEmpty()) {
            if (initialBytes.size > readBuf.size) {
                readBuf = ByteArray(initialBytes.size)
            }
            System.arraycopy(initialBytes, 0, readBuf, 0, initialBytes.size)
            readLen = initialBytes.size
        }
    }

    fun sendText(text: String) {
        sendFrame(WebSocketFrame.OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun sendBinary(bytes: ByteArray) {
        sendFrame(WebSocketFrame.OPCODE_BINARY, bytes)
    }

    fun sendPong(payload: ByteArray) {
        sendFrame(WebSocketFrame.OPCODE_PONG, payload)
    }

    fun sendClose(statusCode: Int = 1000, reason: String = "") {
        val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((statusCode ushr 8) and 0xFF).toByte()
        payload[1] = (statusCode and 0xFF).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        try {
            sendFrame(WebSocketFrame.OPCODE_CLOSE, payload)
        } catch (_: IOException) {
            // Peer already closed
        }
    }

    fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            if (closed) throw IOException("WebSocket is closed")
            val mask = ByteArray(4)
            random.nextBytes(mask)
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len < 126 -> header.write(0x80 or len)
                len < 65536 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val lenBuf = ByteBuffer.allocate(8).putLong(len.toLong()).array()
                    header.write(lenBuf)
                }
            }
            header.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            writeFully(header.toByteArray())
            if (masked.isNotEmpty()) {
                writeFully(masked)
            }
        }
    }

    fun readMessage(): WebSocketFrame {
        synchronized(readLock) {
            var fragmentedOpcode = -1
            var fragmentBuf: ByteArrayOutputStream? = null

            while (true) {
                val b1 = readByte()
                val b2 = readByte()
                val fin = (b1 and 0x80) != 0
                val opcode = b1 and 0x0F
                val masked = (b2 and 0x80) != 0
                var length = (b2 and 0x7F).toLong()
                if (length == 126L) {
                    val ext = readExact(2)
                    length = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                } else if (length == 127L) {
                    length = ByteBuffer.wrap(readExact(8)).long
                }
                if (length < 0 || length > MAX_FRAME_BYTES) {
                    throw IOException("Invalid WebSocket frame length: $length")
                }
                val mask = if (masked) readExact(4) else null
                val payload = readExact(length.toInt())
                if (mask != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }

                // Control frames can appear interleaved between fragments
                when (opcode) {
                    WebSocketFrame.OPCODE_PING -> {
                        sendPong(payload)
                        continue
                    }
                    WebSocketFrame.OPCODE_PONG -> continue
                    WebSocketFrame.OPCODE_CLOSE -> return WebSocketFrame(opcode, payload)
                }

                if (opcode != WebSocketFrame.OPCODE_CONTINUATION) {
                    if (fin) {
                        return WebSocketFrame(opcode, payload)
                    }
                    fragmentedOpcode = opcode
                    fragmentBuf = ByteArrayOutputStream().apply { write(payload) }
                } else {
                    val buf = fragmentBuf ?: throw IOException("Unexpected WebSocket continuation frame")
                    buf.write(payload)
                    if (fin) {
                        return WebSocketFrame(fragmentedOpcode, buf.toByteArray())
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed) {
            try {
                sendClose(1000)
            } finally {
                closed = true
                try {
                    channel.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun readByte(): Int {
        ensureBuffered(1)
        return readBuf[readPos++].toInt() and 0xFF
    }

    private fun readExact(n: Int): ByteArray {
        if (n == 0) return ByteArray(0)
        val out = ByteArray(n)
        var offset = 0
        while (offset < n) {
            val available = readLen - readPos
            if (available > 0) {
                val copy = minOf(available, n - offset)
                System.arraycopy(readBuf, readPos, out, offset, copy)
                readPos += copy
                offset += copy
            } else {
                refillBuffer()
            }
        }
        return out
    }

    private fun ensureBuffered(needed: Int) {
        if (readLen - readPos < needed) {
            refillBuffer()
        }
    }

    private fun refillBuffer() {
        readPos = 0
        readLen = 0
        val bb = ByteBuffer.wrap(readBuf)
        val n = channel.read(bb)
        if (n < 0) throw EOFException("Unix WebSocket closed by peer")
        readLen = n
    }

    private fun writeFully(bytes: ByteArray) {
        val bb = ByteBuffer.wrap(bytes)
        while (bb.hasRemaining()) {
            val written = channel.write(bb)
            if (written < 0) throw IOException("Closed while writing to Unix WebSocket")
        }
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024L

        fun connect(socketPath: Path, requestPath: String, subprotocol: String): UnixWebSocketClient {
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            try {
                channel.connect(UnixDomainSocketAddress.of(socketPath))
                val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val key = Base64.getEncoder().encodeToString(keyBytes)
                val request = buildString {
                    append("GET ").append(requestPath).append(" HTTP/1.1\r\n")
                    append("Host: localhost\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: ").append(key).append("\r\n")
                    append("Sec-WebSocket-Version: 13\r\n")
                    append("Sec-WebSocket-Protocol: ").append(subprotocol).append("\r\n")
                    append("\r\n")
                }.toByteArray(StandardCharsets.ISO_8859_1)

                val reqBuf = ByteBuffer.wrap(request)
                while (reqBuf.hasRemaining()) {
                    channel.write(reqBuf)
                }

                val responseBuf = ByteArrayOutputStream()
                val tmp = ByteBuffer.allocate(4096)
                var headerEnd = -1
                while (headerEnd < 0) {
                    tmp.clear()
                    val n = channel.read(tmp)
                    if (n < 0) throw EOFException("EOF during WebSocket HTTP upgrade")
                    responseBuf.write(tmp.array(), 0, n)
                    headerEnd = findHeaderEnd(responseBuf.toByteArray())
                }

                val allBytes = responseBuf.toByteArray()
                val headerText = String(allBytes, 0, headerEnd, StandardCharsets.ISO_8859_1)
                val remaining = allBytes.copyOfRange(headerEnd + 4, allBytes.size)
                validateUpgradeResponse(headerText, key, subprotocol)
                return UnixWebSocketClient(channel, remaining)
            } catch (e: Exception) {
                try {
                    channel.close()
                } catch (_: IOException) {
                }
                throw e
            }
        }

        private fun validateUpgradeResponse(headerText: String, key: String, expectedSubprotocol: String) {
            val lines = headerText.split("\r\n")
            val statusLine = lines.firstOrNull().orEmpty()
            if (!statusLine.startsWith("HTTP/1.1 101")) {
                throw IOException("WebSocket upgrade failed: $statusLine")
            }
            val headers = lines.drop(1)
                .mapNotNull { line ->
                    val idx = line.indexOf(':')
                    if (idx > 0) line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim() else null
                }
                .toMap()

            val expectedAccept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((key + WS_GUID).toByteArray(StandardCharsets.ISO_8859_1))
            )
            val actualAccept = headers["sec-websocket-accept"]
            if (actualAccept != expectedAccept) {
                throw IOException("Invalid Sec-WebSocket-Accept header: $actualAccept")
            }
            val negotiatedProtocol = headers["sec-websocket-protocol"]
            if (negotiatedProtocol != null && negotiatedProtocol != expectedSubprotocol) {
                throw IOException("Unexpected WebSocket subprotocol: $negotiatedProtocol (expected $expectedSubprotocol)")
            }
        }

        private fun findHeaderEnd(bytes: ByteArray): Int {
            for (i in 0..bytes.size - 4) {
                if (bytes[i] == '\r'.code.toByte() &&
                    bytes[i + 1] == '\n'.code.toByte() &&
                    bytes[i + 2] == '\r'.code.toByte() &&
                    bytes[i + 3] == '\n'.code.toByte()
                ) {
                    return i
                }
            }
            return -1
        }
    }
}
