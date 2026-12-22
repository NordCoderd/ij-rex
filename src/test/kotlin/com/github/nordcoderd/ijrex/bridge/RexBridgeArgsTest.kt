package com.github.nordcoderd.ijrex.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Path

class RexBridgeArgsTest {

    @Test
    fun `parses new-terminal mode arguments with optional command`() {
        val parsed = RexBridgeArgs.parse(
            arrayOf(
                "--socket", "/tmp/rex.sock",
                "--session", "idea:ij-rex",
                "--cwd", "/Users/dev/ij-rex",
                "--window-label", "ij-rex",
                "--shell", "/bin/bash",
                "--pid-file", "/tmp/ij-rex-1.pid",
                "--", "./gradlew", "test"
            )
        )
        assertEquals(Path.of("/tmp/rex.sock"), parsed.socketPath)
        assertEquals("idea:ij-rex", parsed.sessionLabel)
        assertEquals("/Users/dev/ij-rex", parsed.cwd)
        assertEquals("ij-rex", parsed.windowLabel)
        assertEquals("/bin/bash", parsed.shell)
        assertEquals(Path.of("/tmp/ij-rex-1.pid"), parsed.pidFile)
        assertNull(parsed.attachSessionId)
        assertNull(parsed.attachBlockId)
        assertEquals(listOf("./gradlew", "test"), parsed.command)
    }

    @Test
    fun `parses attach mode arguments`() {
        val parsed = RexBridgeArgs.parse(
            arrayOf(
                "--socket", "/tmp/rex.sock",
                "--session-id", "session:123",
                "--block-id", "block:456"
            )
        )
        assertEquals(Path.of("/tmp/rex.sock"), parsed.socketPath)
        assertEquals("session:123", parsed.attachSessionId)
        assertEquals("block:456", parsed.attachBlockId)
        assertNull(parsed.command)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects block-id without session-id`() {
        RexBridgeArgs.parse(arrayOf("--block-id", "block:456"))
    }
}
