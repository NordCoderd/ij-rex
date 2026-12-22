package com.github.nordcoderd.ijrex.protocol

import com.google.gson.JsonObject

sealed class RexServerEvent {
    abstract val sessionId: String

    data class SessionCreated(override val sessionId: String, val label: String) : RexServerEvent()
    data class SessionDestroyed(override val sessionId: String) : RexServerEvent()
    data class SessionLabelChanged(override val sessionId: String, val label: String) : RexServerEvent()
    data class WindowCreated(override val sessionId: String, val windowId: String, val label: String) : RexServerEvent()
    data class WindowClosed(override val sessionId: String, val windowId: String) : RexServerEvent()
    data class WindowLabelChanged(override val sessionId: String, val windowId: String, val label: String) : RexServerEvent()
    data class ActiveWindowChanged(override val sessionId: String, val windowId: String?) : RexServerEvent()
    data class SessionViewChanged(override val sessionId: String, val revision: Int) : RexServerEvent()
    data class BlockClosed(override val sessionId: String, val blockId: String) : RexServerEvent()
}

object RexServerEventParser {

    fun parse(envelope: JsonObject): RexServerEvent? {
        if (envelope.stringOrNull("type") != "event") return null
        val outer = envelope.objectOrNull("payload") ?: return null
        val eventType = outer.stringOrNull("type") ?: return null
        val payload = outer.objectOrNull("payload") ?: JsonObject()

        return when (eventType) {
            "session_created" -> {
                val sess = payload.objectOrNull("session") ?: return null
                val sid = sess.stringOrNull("session_id") ?: return null
                RexServerEvent.SessionCreated(sid, sess.stringOrEmpty("label"))
            }
            "session_destroyed" -> {
                val sid = payload.stringOrNull("session_id") ?: return null
                RexServerEvent.SessionDestroyed(sid)
            }
            "session_event" -> {
                val sid = payload.stringOrNull("session_id") ?: return null
                val inner = payload.objectOrNull("event") ?: return null
                val innerType = inner.stringOrNull("type") ?: return null
                val innerPayload = inner.objectOrNull("payload") ?: JsonObject()
                parseSessionEvent(sid, innerType, innerPayload)
            }
            else -> null
        }
    }

    private fun parseSessionEvent(sessionId: String, type: String, payload: JsonObject): RexServerEvent? =
        when (type) {
            "window_created" -> payload.stringOrNull("window_id")?.let { wid ->
                RexServerEvent.WindowCreated(sessionId, wid, payload.stringOrEmpty("label"))
            }
            "window_closed" -> payload.stringOrNull("window_id")?.let { wid ->
                RexServerEvent.WindowClosed(sessionId, wid)
            }
            "window_label_changed" -> payload.stringOrNull("window_id")?.let { wid ->
                RexServerEvent.WindowLabelChanged(sessionId, wid, payload.stringOrEmpty("label"))
            }
            "active_window_changed" -> RexServerEvent.ActiveWindowChanged(sessionId, payload.stringOrNull("window_id"))
            "session_label_changed" -> RexServerEvent.SessionLabelChanged(sessionId, payload.stringOrEmpty("label"))
            "session_view_changed" -> RexServerEvent.SessionViewChanged(sessionId, payload["revision"]?.asInt ?: 0)
            "block_closed" -> payload.stringOrNull("block_id")?.let { bid ->
                RexServerEvent.BlockClosed(sessionId, bid)
            }
            else -> null
        }
}
