package com.github.nordcoderd.ijrex.bridge

import com.github.nordcoderd.ijrex.idea.RexBridgeCommandBuilder
import com.github.nordcoderd.ijrex.protocol.RexControlClient
import com.github.nordcoderd.ijrex.protocol.RexSocketLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

class RexLiveSmokeTest {

    @Test
    fun `renames and destroys a session on the local Rex Server when available`() {
        val socketPath = RexSocketLocator.resolveSocketPath()
        assumeTrue("Local Rex Server socket not reachable at $socketPath", RexSocketLocator.isSocketReachable(socketPath))

        val label = "ij-rex-session-${UUID.randomUUID().toString().take(8)}"
        val renamed = "$label-renamed"
        RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-session").use { client ->
            val sessionId = client.createSession(label = label, cwd = "/tmp").sessionId
            try {
                client.attachSession(sessionId)
                client.setSessionLabel(sessionId, renamed)
                assertEquals(renamed, client.listSessions().single { it.sessionId == sessionId }.label)
                client.destroySession(sessionId)
                assertFalse(client.listSessions().any { it.sessionId == sessionId })
            } finally {
                destroySession(socketPath, sessionId)
            }
        }
    }

    @Test
    fun `spawns real RexPtyBridgeMain process against local Rex Server when available`() {
        val socketPath = RexSocketLocator.resolveSocketPath()
        assumeTrue("Local Rex Server socket not reachable at $socketPath", RexSocketLocator.isSocketReachable(socketPath))

        val sessionLabel = "ij-rex-smoke-${UUID.randomUUID().toString().take(8)}"
        val cmd = RexBridgeCommandBuilder.buildNewTabCommand(
            javaExecutable = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable(),
            classpath = RexBridgeCommandBuilder.resolveRuntimeClasspath(),
            socketPath = socketPath,
            sessionLabel = sessionLabel,
            workingDirectory = "/tmp",
            windowLabel = "smoke",
            explicitCommand = listOf("/bin/sh", "-c", "echo IJ_REX_LIVE_BRIDGE_OK; exit 0")
        )

        try {
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            val output = process.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue("Bridge process timed out. Output:\n$output", finished)
            assertEquals("Unexpected exit code. Output:\n$output", 0, process.exitValue())
            assertTrue("Expected marker in live Rex output, got:\n$output", output.contains("IJ_REX_LIVE_BRIDGE_OK"))
        } finally {
            destroySessionsByLabel(socketPath, sessionLabel)
        }
        assertNoLiveSessionsWithLabel(socketPath, sessionLabel)
    }

    @Test
    fun `attaching to a brand-new Rex session renders initial prompt already printed before bridge started`() {
        checkInteractiveBridge(idleMinutes = 0)
    }

    @Test
    fun `idle bridge still accepts input after eleven minutes`() {
        assumeTrue(System.getenv("IJ_REX_LONG_TESTS") == "1")
        checkInteractiveBridge(idleMinutes = 11)
    }

    private fun checkInteractiveBridge(idleMinutes: Long) {
        val socketPath = RexSocketLocator.resolveSocketPath()
        assumeTrue("Local Rex Server socket not reachable at $socketPath", RexSocketLocator.isSocketReachable(socketPath))

        val sessionLabel = "ij-rex-prompt-${UUID.randomUUID().toString().take(8)}"
        var createdSessionId: String? = null
        try {
            val created = RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-create").use { client ->
                client.createSession(
                    label = sessionLabel,
                    cwd = "/tmp",
                    windowLabel = "Rex",
                    command = listOf("/bin/sh", "-c", "printf 'IJ_REX_INITIAL_PROMPT> '; read line; echo \"GOT:\$line\"; exit 0")
                )
            }
            createdSessionId = created.sessionId
            val blockId = created.firstBlockId!!

            // Wait so the shell prints its prompt BEFORE the bridge JVM even launches (reproducing IDEA + button timing)
            Thread.sleep(250)

            val cmd = RexBridgeCommandBuilder.buildAttachCommand(
                javaExecutable = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable(),
                classpath = RexBridgeCommandBuilder.resolveRuntimeClasspath(),
                socketPath = socketPath,
                sessionId = created.sessionId,
                blockId = blockId
            )
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            val accumulated = StringBuilder()
            val readerThread = Thread {
                val buf = ByteArray(1024)
                while (true) {
                    val n = process.inputStream.read(buf)
                    if (n < 0) break
                    synchronized(accumulated) {
                        accumulated.append(String(buf, 0, n, StandardCharsets.UTF_8))
                    }
                }
            }.apply { start() }

            // Wait up to 5s for initial prompt WITHOUT sending any input or external resize
            val promptDeadline = System.currentTimeMillis() + 5000
            var sawPrompt = false
            while (System.currentTimeMillis() < promptDeadline) {
                val snap = synchronized(accumulated) { accumulated.toString() }
                if (snap.contains("IJ_REX_INITIAL_PROMPT>")) {
                    sawPrompt = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue(
                "Expected initial prompt to render immediately on attach without external resize. Got:\n$accumulated",
                sawPrompt
            )

            if (process.waitFor(idleMinutes, TimeUnit.MINUTES)) {
                readerThread.join(2000)
                val alive = RexControlClient.connect(socketPath).use { client ->
                    client.attachSession(created.sessionId)
                    client.getSessionView(created.sessionId).containsBlock(blockId)
                }
                org.junit.Assert.fail("Bridge exited while idle, block still present=$alive, output=$accumulated")
            }

            // Now send input and verify interactive round-trip + clean exit
            process.outputStream.write("ping\n".toByteArray(StandardCharsets.UTF_8))
            process.outputStream.flush()

            val finished = process.waitFor(10, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            readerThread.join(2000)

            val finalOutput = synchronized(accumulated) { accumulated.toString() }
            assertTrue("Bridge process timed out after input. Output:\n$finalOutput", finished)
            assertEquals("Unexpected exit code. Output:\n$finalOutput", 0, process.exitValue())
            assertTrue("Expected interactive reply in output:\n$finalOutput", finalOutput.contains("GOT:ping"))
        } finally {
            createdSessionId?.let { sid ->
                destroySession(socketPath, sid)
            }
        }
        assertNoLiveSessionsWithLabel(socketPath, sessionLabel)
    }

    @Test
    fun `keep-open block stays attached after child exits until window closes on Rex server`() {
        val socketPath = RexSocketLocator.resolveSocketPath()
        assumeTrue("Local Rex Server socket not reachable at $socketPath", RexSocketLocator.isSocketReachable(socketPath))

        val sessionLabel = "ij-rex-keepopen-${UUID.randomUUID().toString().take(8)}"
        var createdSessionId: String? = null
        try {
            val created = RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-keepopen").use { client ->
                client.createSession(
                    label = sessionLabel,
                    cwd = "/tmp",
                    windowLabel = "Diff",
                    command = listOf("/bin/sh", "-c", "echo IJ_REX_KEEP_OPEN_OK; exit 0"),
                    keepOpen = true
                )
            }
            createdSessionId = created.sessionId
            val windowId = created.firstWindowId!!
            val blockId = created.firstBlockId!!

            // Wait deterministically for the short-lived command to finish before attaching (like `rex window new Diff --keep-open`)
            waitForChildExit(socketPath, created.sessionId, blockId)

            val cmd = RexBridgeCommandBuilder.buildAttachCommand(
                javaExecutable = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable(),
                classpath = RexBridgeCommandBuilder.resolveRuntimeClasspath(),
                socketPath = socketPath,
                sessionId = created.sessionId,
                blockId = blockId
            )
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            val accumulated = StringBuilder()
            val readerThread = Thread {
                val buf = ByteArray(1024)
                while (true) {
                    val n = process.inputStream.read(buf)
                    if (n < 0) break
                    synchronized(accumulated) {
                        accumulated.append(String(buf, 0, n, StandardCharsets.UTF_8))
                    }
                }
            }.apply { start() }

            val deadline = System.currentTimeMillis() + 5000
            var sawOutput = false
            var lastSnapshot = ""
            while (System.currentTimeMillis() < deadline) {
                lastSnapshot = synchronized(accumulated) { accumulated.toString() }
                if (lastSnapshot.contains("IJ_REX_KEEP_OPEN_OK")) {
                    sawOutput = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue("Expected preserved output on attach, got:\n$lastSnapshot", sawOutput)

            // Bridge must remain alive while the keep-open window is open, even if user types
            process.outputStream.write("x".toByteArray(StandardCharsets.UTF_8))
            process.outputStream.flush()
            Thread.sleep(400)
            assertTrue("Expected keep-open bridge to stay alive until window closes", process.isAlive)

            // Closing the window on Rex Server closes the data stream and terminates the bridge cleanly
            RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-close").use { client ->
                client.attachSession(created.sessionId)
                client.closeWindow(created.sessionId, windowId)
            }

            val finished = process.waitFor(10, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            readerThread.join(2000)
            assertTrue("Expected bridge to exit after Rex window closed", finished)
        } finally {
            createdSessionId?.let { sid ->
                destroySession(socketPath, sid)
            }
        }
        assertNoLiveSessionsWithLabel(socketPath, sessionLabel)
    }

    private fun waitForChildExit(socketPath: Path, sessionId: String, blockId: String) {
        RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-wait").use { client ->
            client.attachSession(sessionId)
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline) {
                val req = com.google.gson.JsonObject().apply {
                    addProperty("session_id", sessionId)
                    addProperty("block_id", blockId)
                    add("args", com.google.gson.JsonObject())
                }
                val resp = client.call("com.superlogical.terminal.process", req)
                if (resp["last_exit"] != null && !resp["last_exit"].isJsonNull) return
                Thread.sleep(30)
            }
            error("Timed out waiting for child process to exit in $blockId")
        }
    }

    private fun destroySessionsByLabel(socketPath: Path, label: String) {
        RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-cleanup").use { client ->
            client.listSessions()
                .filter { it.label == label }
                .forEach { summary ->
                    // Rex Server requires the connection to be attached before session.destroy
                    client.attachSession(summary.sessionId)
                    client.destroySession(summary.sessionId)
                }
        }
    }

    private fun destroySession(socketPath: Path, sessionId: String) {
        RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-cleanup").use { client ->
            if (client.listSessions().any { it.sessionId == sessionId }) {
                client.attachSession(sessionId)
                client.destroySession(sessionId)
            }
        }
    }

    private fun assertNoLiveSessionsWithLabel(socketPath: Path, label: String) {
        RexControlClient.connect(socketPath, clientName = "ij-rex-smoke-verify").use { client ->
            assertFalse(
                "Smoke test leaked Rex session '$label'",
                client.listSessions().any { it.label == label }
            )
        }
    }
}
