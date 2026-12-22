package com.github.nordcoderd.ijrex.protocol

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64

sealed class RexDataHandshake {
    data class Welcome(
        val reconnectToken: ByteArray,
        val resumeTtlMs: Long,
        val channelNonce: Long
    ) : RexDataHandshake() {
        val nonceDecimal: String
            get() = java.lang.Long.toUnsignedString(channelNonce)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Welcome) return false
            return reconnectToken.contentEquals(other.reconnectToken) &&
                resumeTtlMs == other.resumeTtlMs &&
                channelNonce == other.channelNonce
        }

        override fun hashCode(): Int {
            var result = reconnectToken.contentHashCode()
            result = 31 * result + resumeTtlMs.hashCode()
            result = 31 * result + channelNonce.hashCode()
            return result
        }
    }

    data class Reject(val reason: Int) : RexDataHandshake()
}

sealed class RexStreamControlMessage {
    data class Resize(val cols: Int, val rows: Int, val owner: String? = null) : RexStreamControlMessage()
    data class Theme(val scheme: String?) : RexStreamControlMessage()
    data class ChildExited(val exitCode: Int) : RexStreamControlMessage()
    data class Unknown(val type: String, val rawJson: String) : RexStreamControlMessage()
}

object RexDataProtocol {
    const val SUBPROTOCOL_TERMINAL = "rex.data.terminal.v1"
    private const val OPCODE_HELLO: Byte = 0x01
    private const val OPCODE_WELCOME: Byte = 0x81.toByte()
    private const val OPCODE_REJECT: Byte = 0x82.toByte()

    fun encodeHelloFromBase64Url(ticketBase64Url: String): ByteArray {
        val decoded = Base64.getUrlDecoder().decode(ticketBase64Url)
        return encodeHello(decoded)
    }

    fun encodeHello(ticketBytes: ByteArray): ByteArray {
        require(ticketBytes.size == 16) { "Rex data ticket must be 16 bytes, got ${ticketBytes.size}" }
        val frame = ByteArray(17)
        frame[0] = OPCODE_HELLO
        System.arraycopy(ticketBytes, 0, frame, 1, 16)
        return frame
    }

    fun decodeHandshake(frame: ByteArray): RexDataHandshake {
        require(frame.isNotEmpty()) { "Empty data handshake frame" }
        return when (frame[0]) {
            OPCODE_WELCOME -> {
                require(frame.size == 32) { "Expected 32-byte WELCOME frame, got ${frame.size}" }
                val bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
                bb.get() // 0x81
                val token = ByteArray(16)
                bb.get(token)
                bb.get()
                bb.get()
                bb.get() // 3 reserved zero bytes
                val ttlMs = Integer.toUnsignedLong(bb.int)
                val nonce = bb.long
                RexDataHandshake.Welcome(token, ttlMs, nonce)
            }
            OPCODE_REJECT -> {
                require(frame.size >= 2) { "Expected 2-byte REJECT frame, got ${frame.size}" }
                RexDataHandshake.Reject(frame[1].toInt() and 0xFF)
            }
            else -> throw IllegalArgumentException("Unknown data handshake opcode: 0x${(frame[0].toInt() and 0xFF).toString(16)}")
        }
    }
}

/**
 * Decodes a `rex.data.terminal.v1` stream:
 * 1. Skips the initial libghostty binary snapshot (`GHOSTSNP...`) up to the first
 *    matching `ESC _ rex1;<nonce>;<json> ESC \` control message.
 * 2. Strips all matching Rex APC control messages from the live PTY byte stream
 *    and dispatches them to [onControlMessage], while passing non-matching bytes
 *    and spoofed APC sequences through untouched.
 */
class RexTerminalStreamDecoder(
    channelNonce: Long,
    private val onControlMessage: (RexStreamControlMessage) -> Unit
) {
    private val apcPrefix: ByteArray =
        "\u001b_rex1;${java.lang.Long.toUnsignedString(channelNonce)};".toByteArray(StandardCharsets.US_ASCII)
    private val apcTerminator: ByteArray = byteArrayOf(0x1B, '\\'.code.toByte())

    private val pending = ByteArrayOutputStream()
    private var snapshotSkipped = false
    private var inMatchingApc = false

    val hasPassedInitialSnapshot: Boolean
        get() = snapshotSkipped

    fun feed(chunk: ByteArray): ByteArray {
        if (chunk.isEmpty()) return ByteArray(0)
        pending.write(chunk)
        val output = ByteArrayOutputStream()
        var data = pending.toByteArray()
        pending.reset()

        var pos = 0
        while (pos < data.size) {
            if (!snapshotSkipped) {
                val idx = indexOf(data, apcPrefix, pos)
                if (idx >= 0) {
                    snapshotSkipped = true
                    inMatchingApc = true
                    pos = idx + apcPrefix.size
                } else {
                    // Retain only enough tail bytes to match a split apcPrefix
                    val keep = minOf(data.size - pos, apcPrefix.size - 1)
                    if (keep > 0) {
                        pending.write(data, data.size - keep, keep)
                    }
                    break
                }
            } else if (inMatchingApc) {
                val endIdx = indexOf(data, apcTerminator, pos)
                if (endIdx >= 0) {
                    val jsonText = String(data, pos, endIdx - pos, StandardCharsets.UTF_8)
                    dispatchControlJson(jsonText)
                    inMatchingApc = false
                    pos = endIdx + apcTerminator.size
                } else {
                    pending.write(data, pos, data.size - pos)
                    break
                }
            } else {
                val idx = indexOf(data, apcPrefix, pos)
                if (idx >= 0) {
                    if (idx > pos) {
                        output.write(data, pos, idx - pos)
                    }
                    inMatchingApc = true
                    pos = idx + apcPrefix.size
                } else {
                    val tailPrefixLen = longestSuffixMatchingPrefix(data, pos, apcPrefix)
                    val safeEnd = data.size - tailPrefixLen
                    if (safeEnd > pos) {
                        output.write(data, pos, safeEnd - pos)
                    }
                    if (tailPrefixLen > 0) {
                        pending.write(data, safeEnd, tailPrefixLen)
                    }
                    break
                }
            }
        }

        return output.toByteArray()
    }

    private fun dispatchControlJson(jsonText: String) {
        val obj = runCatching { JsonParser.parseString(jsonText).asJsonObject }.getOrNull() ?: return
        val type = obj["type"]?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val message = when (type) {
            "resize" -> RexStreamControlMessage.Resize(
                cols = obj["cols"]?.asInt ?: 80,
                rows = obj["rows"]?.asInt ?: 24,
                owner = obj["owner"]?.takeIf { it.isJsonPrimitive }?.asString
            )
            "theme" -> RexStreamControlMessage.Theme(
                scheme = obj["scheme"]?.takeIf { it.isJsonPrimitive }?.asString
            )
            "child_exited" -> RexStreamControlMessage.ChildExited(
                exitCode = obj["exit_code"]?.asInt ?: 0
            )
            else -> RexStreamControlMessage.Unknown(type, jsonText)
        }
        onControlMessage(message)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        val max = haystack.size - needle.size
        outer@ for (i in fromIndex..max) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun longestSuffixMatchingPrefix(data: ByteArray, fromIndex: Int, prefix: ByteArray): Int {
        val maxCheck = minOf(data.size - fromIndex, prefix.size - 1)
        for (len in maxCheck downTo 1) {
            val start = data.size - len
            var match = true
            for (j in 0 until len) {
                if (data[start + j] != prefix[j]) {
                    match = false
                    break
                }
            }
            if (match) return len
        }
        return 0
    }
}
