package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.protocol.RexSessionSummary
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.Separator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RexSessionDropdownTest {

    @Test
    fun `formats tool window caption as Rex when enabled and Terminal when disabled`() {
        assertEquals("Rex", RexToolWindowCaption.format(rexEnabled = true))
        assertEquals("Terminal", RexToolWindowCaption.format(rexEnabled = false))
    }

    @Test
    fun `preserves Rex Server session order and falls back to sessionId when label is blank`() {
        val sessions = listOf(
            RexSessionSummary("session:z", "zeta"),
            RexSessionSummary("session:empty", ""),
            RexSessionSummary("session:a", "Alpha"),
            RexSessionSummary("session:b", "beta")
        )
        val items = RexSessionDropdownBuilder.buildPopupItems(
            sessionsHeader = "Rex Sessions",
            sessionActions = sessions.map { dummyAction(RexSessionDropdownBuilder.displayName(it)) },
            shellActions = emptyList(),
            customActions = emptyList(),
            settingsAction = null
        )
        assertEquals(
            listOf("zeta", "session:empty", "Alpha", "beta"),
            items.drop(1).map { it.templateText }
        )
    }

    @Test
    fun `places Rex sessions and session management actions on top of dropdown list before shells, custom actions, and settings`() {
        val sessionActions = listOf(dummyAction("ij:work:alpha"), dummyAction("ij:work:beta"))
        val managementActions = listOf(dummyAction("New Rex Session…"), dummyAction("Rename Current Session…"), dummyAction("Kill Current Session…"))
        val shellActions = listOf(dummyAction("bash"), dummyAction("zsh"))
        val customActions = listOf(dummyAction("SSH"))
        val settingsAction = dummyAction("Settings")

        val children = RexSessionDropdownBuilder.buildPopupItems(
            sessionsHeader = "Rex Sessions",
            sessionActions = sessionActions,
            sessionManagementActions = managementActions,
            shellActions = shellActions,
            customActions = customActions,
            settingsAction = settingsAction
        )

        assertTrue("First entry should be Rex Sessions separator header", children[0] is Separator)
        assertEquals("Rex Sessions", (children[0] as Separator).text)
        assertEquals("ij:work:alpha", children[1].templateText)
        assertEquals("ij:work:beta", children[2].templateText)
        assertTrue("Separator should separate sessions from management actions", children[3] is Separator)
        assertEquals("New Rex Session…", children[4].templateText)
        assertEquals("Rename Current Session…", children[5].templateText)
        assertEquals("Kill Current Session…", children[6].templateText)
        assertTrue("Separator should separate Rex section from shells", children[7] is Separator)
        assertEquals("bash", children[8].templateText)
        assertEquals("zsh", children[9].templateText)
        assertEquals("SSH", children[10].templateText)
        assertTrue("Separator should precede Settings", children[11] is Separator)
        assertEquals("Settings", children[12].templateText)
    }

    @Test
    fun `renders management actions under Rex Sessions even when no sessions exist yet`() {
        val children = RexSessionDropdownBuilder.buildPopupItems(
            sessionsHeader = "Rex Sessions",
            sessionActions = emptyList(),
            sessionManagementActions = listOf(dummyAction("New Rex Session…")),
            shellActions = listOf(dummyAction("bash")),
            customActions = emptyList(),
            settingsAction = dummyAction("Settings")
        )

        assertTrue(children[0] is Separator)
        assertEquals("Rex Sessions", (children[0] as Separator).text)
        assertEquals("New Rex Session…", children[1].templateText)
        assertTrue(children[2] is Separator)
        assertEquals("bash", children[3].templateText)
        assertTrue(children[4] is Separator)
        assertEquals("Settings", children[5].templateText)
    }

    @Test
    fun `omits Rex sessions section when no sessions are available`() {
        val children = RexSessionDropdownBuilder.buildPopupItems(
            sessionsHeader = "Rex Sessions",
            sessionActions = emptyList(),
            shellActions = listOf(dummyAction("bash"), dummyAction("zsh")),
            customActions = emptyList(),
            settingsAction = dummyAction("Settings")
        )

        assertEquals(4, children.size)
        assertEquals("bash", children[0].templateText)
        assertEquals("zsh", children[1].templateText)
        assertTrue(children[2] is Separator)
        assertEquals("Settings", children[3].templateText)
    }

    private fun dummyAction(name: String): AnAction = object : AnAction(name) {
        override fun actionPerformed(e: AnActionEvent) = Unit
    }
}
