package com.github.nordcoderd.ijrex.idea

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class RexBridgeProcessTerminatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `terminates running bridge process by pid file and waits until dead`() {
        val proc = ProcessBuilder("/bin/sleep", "30").start()
        try {
            val pidFile = tempFolder.root.toPath().resolve("bridge.pid")
            Files.writeString(pidFile, proc.pid().toString(), StandardCharsets.UTF_8)

            assertTrue(proc.isAlive)
            val terminated = RexBridgeProcessTerminator.terminateAndWait(
                pidFile = pidFile,
                fallbackPid = null,
                timeoutMs = 3000
            )
            assertTrue("Expected terminator to confirm process exited", terminated)
            assertFalse("Expected bridge process to be dead before closing IDEA tab", proc.isAlive)
        } finally {
            proc.destroyForcibly()
        }
    }

    @Test
    fun `returns true immediately when pid file is missing or null`() {
        val missing = tempFolder.root.toPath().resolve("nonexistent.pid")
        assertTrue(RexBridgeProcessTerminator.terminateAndWait(missing, fallbackPid = null, timeoutMs = 500))
        assertTrue(RexBridgeProcessTerminator.terminateAndWait(null, fallbackPid = null, timeoutMs = 500))
    }
}
