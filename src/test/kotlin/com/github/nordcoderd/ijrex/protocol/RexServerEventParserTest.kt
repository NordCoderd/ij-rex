package com.github.nordcoderd.ijrex.protocol

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RexServerEventParserTest {

    @Test
    fun `parses server-level session_created and session_destroyed events`() {
        val created = JsonParser.parseString(
            """{"type":"event","seq":1,"payload":{"type":"session_created","payload":{"session":{"session_id":"session:s1","label":"ij:work:demo"}}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.SessionCreated("session:s1", "ij:work:demo"),
            RexServerEventParser.parse(created)
        )

        val destroyed = JsonParser.parseString(
            """{"type":"event","seq":2,"payload":{"type":"session_destroyed","payload":{"session_id":"session:s1"}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.SessionDestroyed("session:s1"),
            RexServerEventParser.parse(destroyed)
        )
    }

    @Test
    fun `parses session-scoped window and label events`() {
        val winCreated = JsonParser.parseString(
            """{"type":"event","seq":3,"payload":{"type":"session_event","payload":{"session_id":"session:s1","event":{"type":"window_created","payload":{"window_id":"window:w1","label":"Logs"}}}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.WindowCreated("session:s1", "window:w1", "Logs"),
            RexServerEventParser.parse(winCreated)
        )

        val winRenamed = JsonParser.parseString(
            """{"type":"event","seq":4,"payload":{"type":"session_event","payload":{"session_id":"session:s1","event":{"type":"window_label_changed","payload":{"window_id":"window:w1","label":"Backend API"}}}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.WindowLabelChanged("session:s1", "window:w1", "Backend API"),
            RexServerEventParser.parse(winRenamed)
        )

        val winClosed = JsonParser.parseString(
            """{"type":"event","seq":5,"payload":{"type":"session_event","payload":{"session_id":"session:s1","event":{"type":"window_closed","payload":{"window_id":"window:w1"}}}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.WindowClosed("session:s1", "window:w1"),
            RexServerEventParser.parse(winClosed)
        )

        val sessRenamed = JsonParser.parseString(
            """{"type":"event","seq":6,"payload":{"type":"session_event","payload":{"session_id":"session:s1","event":{"type":"session_label_changed","payload":{"label":"having-fun"}}}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.SessionLabelChanged("session:s1", "having-fun"),
            RexServerEventParser.parse(sessRenamed)
        )

        val viewChanged = JsonParser.parseString(
            """{"type":"event","seq":7,"payload":{"type":"session_event","payload":{"session_id":"session:s1","event":{"type":"session_view_changed","payload":{"revision":12}}}}}"""
        ).asJsonObject
        assertEquals(
            RexServerEvent.SessionViewChanged("session:s1", 12),
            RexServerEventParser.parse(viewChanged)
        )
    }

    @Test
    fun `ignores unknown event types cleanly`() {
        val unknown = JsonParser.parseString(
            """{"type":"event","seq":8,"payload":{"type":"future_event","payload":{}}}"""
        ).asJsonObject
        assertNull(RexServerEventParser.parse(unknown))
    }
}
