package com.github.nordcoderd.ijrex.idea

import com.intellij.terminal.TerminalTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RexTabTitleResolverTest {

    @Test
    fun `assigns Rex, Rex #2, Rex #3 and reuses gaps for project-root tabs`() {
        assertEquals(
            "Rex",
            RexTabTitleResolver.nextTabTitle(
                existingTitles = emptyList(),
                workingDirectory = "/Users/dev/ij-rex",
                projectBasePath = "/Users/dev/ij-rex"
            )
        )
        assertEquals(
            "Rex #2",
            RexTabTitleResolver.nextTabTitle(
                existingTitles = listOf("Rex"),
                workingDirectory = "/Users/dev/ij-rex",
                projectBasePath = "/Users/dev/ij-rex"
            )
        )
        assertEquals(
            "Rex #3",
            RexTabTitleResolver.nextTabTitle(
                existingTitles = listOf("Rex", "Rex #2"),
                workingDirectory = "/Users/dev/ij-rex",
                projectBasePath = "/Users/dev/ij-rex"
            )
        )
        assertEquals(
            "Rex #2",
            RexTabTitleResolver.nextTabTitle(
                existingTitles = listOf("Rex", "Rex #3"),
                workingDirectory = "/Users/dev/ij-rex",
                projectBasePath = "/Users/dev/ij-rex"
            )
        )
    }

    @Test
    fun `includes subdirectory name when opened inside a subfolder`() {
        assertEquals(
            "Rex: backend",
            RexTabTitleResolver.nextTabTitle(
                existingTitles = listOf("Rex"),
                workingDirectory = "/Users/dev/ij-rex/backend",
                projectBasePath = "/Users/dev/ij-rex"
            )
        )
        assertEquals(
            "Rex: backend #2",
            RexTabTitleResolver.nextTabTitle(
                existingTitles = listOf("Rex", "Rex: backend"),
                workingDirectory = "/Users/dev/ij-rex/backend",
                projectBasePath = "/Users/dev/ij-rex"
            )
        )
    }

    @Test
    fun `extracts title from Rex bridge env or window-label argument`() {
        val fromEnv = RexTabTitleResolver.resolveTitleFromLaunch(
            command = listOf("/jbr/bin/java", "com.github.nordcoderd.ijrex.bridge.RexPtyBridgeMain", "--window-label", "Rex #2"),
            env = mapOf("IJ_REX_BRIDGE" to "1", "IJ_REX_TAB_TITLE" to "Rex #2"),
            existingTitles = listOf("Rex")
        )
        assertEquals("Rex #2", fromEnv)

        val fromFlagOnly = RexTabTitleResolver.resolveTitleFromLaunch(
            command = listOf("/jbr/bin/java", "com.github.nordcoderd.ijrex.bridge.RexPtyBridgeMain", "--window-label", "Rex: api"),
            env = emptyMap(),
            existingTitles = listOf("Rex")
        )
        assertEquals("Rex: api", fromFlagOnly)

        val nonRex = RexTabTitleResolver.resolveTitleFromLaunch(
            command = listOf("/bin/zsh", "-l"),
            env = emptyMap(),
            existingTitles = emptyList()
        )
        assertNull(nonRex)
    }

    @Test
    fun `applies Rex title to TerminalTitle, clears Local tag, and respects userDefinedTitle`() {
        val title = TerminalTitle()
        title.change {
            defaultTitle = "Local"
            tag = "(2)"
        }

        val updated = RexTabTitleResolver.applyToTerminalTitle(title, "Rex #2")
        assertTrue(updated)
        assertEquals("Rex #2", title.defaultTitle)
        assertNull(title.tag)
        assertEquals("Rex #2", title.buildTitle())

        // Once user renames manually, do not overwrite
        title.change { userDefinedTitle = "my-server" }
        val overwritten = RexTabTitleResolver.applyToTerminalTitle(title, "Rex #3")
        assertFalse(overwritten)
        assertEquals("my-server", title.buildTitle())
    }
}
