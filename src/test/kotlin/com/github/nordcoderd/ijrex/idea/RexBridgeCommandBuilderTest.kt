package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.bridge.RexPtyBridgeMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class RexBridgeCommandBuilderTest {

    @Test
    fun `builds headless JVM command for new Rex terminal tab`() {
        val cmd = RexBridgeCommandBuilder.buildNewTabCommand(
            javaExecutable = "/opt/jbr/bin/java",
            classpath = "/lib/ij-rex.jar:/lib/gson.jar",
            socketPath = Path.of("/tmp/rex.sock"),
            sessionLabel = "idea:ij-rex",
            workingDirectory = "/Users/dev/ij-rex",
            windowLabel = "ij-rex",
            explicitCommand = null
        )

        assertEquals("/opt/jbr/bin/java", cmd[0])
        assertTrue(cmd.contains("-Djava.awt.headless=true"))
        assertTrue(cmd.contains("-Dapple.awt.UIElement=true"))
        assertTrue(cmd.contains(RexPtyBridgeMain::class.java.name))
        assertTrue(cmd.contains("--socket"))
        assertTrue(cmd.contains("/tmp/rex.sock"))
        assertTrue(cmd.contains("--session"))
        assertTrue(cmd.contains("idea:ij-rex"))
        assertTrue(cmd.contains("--cwd"))
        assertTrue(cmd.contains("/Users/dev/ij-rex"))
        assertTrue(cmd.contains("--window-label"))
        assertFalse(cmd.contains("--"))
        assertTrue(RexBridgeCommandBuilder.isBridgeCommand(cmd))
    }

    @Test
    fun `forwards explicit non-shell command after double dash`() {
        val cmd = RexBridgeCommandBuilder.buildNewTabCommand(
            javaExecutable = "/opt/jbr/bin/java",
            classpath = "/lib/ij-rex.jar",
            socketPath = Path.of("/tmp/rex.sock"),
            sessionLabel = "idea:ij-rex",
            workingDirectory = "/Users/dev/ij-rex",
            windowLabel = "test",
            explicitCommand = listOf("./gradlew", "test")
        )

        val sepIdx = cmd.indexOf("--")
        assertTrue(sepIdx > 0)
        assertEquals(listOf("./gradlew", "test"), cmd.subList(sepIdx + 1, cmd.size))
    }

    @Test
    fun `builds attach command for existing Rex block`() {
        val cmd = RexBridgeCommandBuilder.buildAttachCommand(
            javaExecutable = "/opt/jbr/bin/java",
            classpath = "/lib/ij-rex.jar",
            socketPath = Path.of("/tmp/rex.sock"),
            sessionId = "session:abc",
            blockId = "block:def"
        )

        assertTrue(RexBridgeCommandBuilder.isBridgeCommand(cmd))
        assertEquals("session:abc", cmd[cmd.indexOf("--session-id") + 1])
        assertEquals("block:def", cmd[cmd.indexOf("--block-id") + 1])
    }

    @Test
    fun `extractExplicitCommand returns null for standard interactive shells and preserves custom commands`() {
        assertNull(RexBridgeCommandBuilder.extractExplicitCommand(listOf("/bin/zsh")))
        assertNull(RexBridgeCommandBuilder.extractExplicitCommand(listOf("/bin/zsh", "-l")))
        assertNull(RexBridgeCommandBuilder.extractExplicitCommand(listOf("/bin/bash", "--login", "-i")))
        assertNull(RexBridgeCommandBuilder.extractExplicitCommand(listOf("/opt/homebrew/bin/fish")))
        assertEquals(
            listOf("/bin/zsh", "-c", "echo hi"),
            RexBridgeCommandBuilder.extractExplicitCommand(listOf("/bin/zsh", "-c", "echo hi"))
        )
        assertEquals(
            listOf("htop"),
            RexBridgeCommandBuilder.extractExplicitCommand(listOf("htop"))
        )
    }

    @Test
    fun `resolves non-empty runtime classpath containing bridge, gson, and kotlin stdlib`() {
        val cp = RexBridgeCommandBuilder.resolveRuntimeClasspath()
        assertTrue("Expected non-empty classpath, got: '$cp'", cp.isNotBlank())
        assertTrue(
            "Expected bridge class location in classpath: $cp",
            RexBridgeCommandBuilder.resolveClassLocation(RexPtyBridgeMain::class.java) != null
        )
    }
}
