package com.github.nordcoderd.ijrex.bridge

import com.github.nordcoderd.ijrex.protocol.RexBlockInfo
import com.github.nordcoderd.ijrex.protocol.RexControlSession
import com.github.nordcoderd.ijrex.protocol.RexControlWelcome
import com.github.nordcoderd.ijrex.protocol.RexCreatedSession
import com.github.nordcoderd.ijrex.protocol.RexCreatedWindow
import com.github.nordcoderd.ijrex.protocol.RexDataHandshake
import com.github.nordcoderd.ijrex.protocol.RexDataTicket
import com.github.nordcoderd.ijrex.protocol.RexRpcException
import com.github.nordcoderd.ijrex.protocol.RexSessionSummary
import com.github.nordcoderd.ijrex.protocol.RexSessionView
import com.github.nordcoderd.ijrex.protocol.RexWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RexPtyBridgeTest {

    @Test
    fun `creates new session when none matches, bridges stdin stdout resize and exits with child exit code`() {
        val control = FakeControlSession()
        val tty = FakeTtyController(cols = 100, rows = 30)
        val dataStream = FakeDataStream(nonce = 42L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(
            socketPath = null,
            sessionLabel = "idea:ij-rex",
            cwd = "/Users/dev/ij-rex",
            windowLabel = "main",
            attachSessionId = null,
            attachBlockId = null,
            command = null
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }

            // Wait until data stream is connected
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue(tty.rawModeEntered)
            assertEquals(listOf("idea:ij-rex:/Users/dev/ij-rex:100x30"), control.createdSessions)
            assertEquals(listOf("session:new-1" to listOf("block:new-1")), control.ownedBlocks)

            // Push initial GHOSTSNP + resize APC + live PTY text
            dataStream.pushChunk(
                ("GHOSTSNP_BINARY" +
                    "\u001b_rex1;42;{\"type\":\"resize\",\"cols\":100,\"rows\":30}\u001b\\" +
                    "welcome$ ").toByteArray(StandardCharsets.UTF_8)
            )

            // Simulate user typing into stdin
            stdinPipeOut.write("echo ok\n".toByteArray(StandardCharsets.UTF_8))
            stdinPipeOut.flush()

            // Simulate terminal resize via SIGWINCH
            tty.triggerResize(132, 45)

            // Wait briefly for stdin write to arrive
            val deadline = System.currentTimeMillis() + 3000
            while (control.writes.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(listOf("echo ok\n"), control.writes)
            assertTrue(control.resizes.contains(132 to 45))

            // Emit more output then child_exited(7)
            dataStream.pushChunk(
                ("ok\r\n\u001b_rex1;42;{\"type\":\"child_exited\",\"exit_code\":7}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )

            val exitCode = exitFuture.get(5, TimeUnit.SECONDS)
            assertEquals(7, exitCode)
            assertEquals("welcome$ ok\r\n", stdout.toString(StandardCharsets.UTF_8))
            assertTrue(tty.rawModeRestored)
            assertTrue(control.destroyedSessions.isEmpty())
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `reuses existing session with matching label by opening a new window`() {
        val control = FakeControlSession(
            existingSessions = mutableListOf(RexSessionSummary("session:existing", "idea:ij-rex"))
        )
        val tty = FakeTtyController(80, 24)
        val dataStream = FakeDataStream(nonce = 99L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(
            socketPath = null,
            sessionLabel = "idea:ij-rex",
            cwd = "/tmp",
            windowLabel = "tab2",
            attachSessionId = null,
            attachBlockId = null,
            command = null
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue(control.createdSessions.isEmpty())
            assertEquals(listOf("session:existing:/tmp:80x24"), control.createdWindows)

            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;99;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                    "\u001b_rex1;99;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `attach mode replays VT screen format once after skipping GHOSTSNP`() {
        val control = FakeControlSession(vtFormatOutput = "\u001b[2J\u001b[Hrestored-screen$ ")
        val tty = FakeTtyController(80, 24)
        val dataStream = FakeDataStream(nonce = 55L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(
            socketPath = null,
            sessionLabel = null,
            cwd = null,
            windowLabel = null,
            attachSessionId = "session:old",
            attachBlockId = "block:old",
            command = null
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))

            dataStream.pushChunk(
                ("GHOSTSNP_BYTES\u001b_rex1;55;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                    "restored-screen$ ")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            dataStream.pushChunk(
                ("live-after\r\n" +
                    "\u001b_rex1;55;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )

            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
            assertEquals(
                "${RexPtyBridge.SYNC_BEGIN}${RexPtyBridge.CLEAR_SCREEN_AND_SCROLLBACK}\u001b[2J\u001b[Hrestored-screen$ ${RexPtyBridge.SYNC_END}live-after\r\n",
                stdout.toString(StandardCharsets.UTF_8)
            )
            assertFalse(control.destroyedSessions.contains("session:old"))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `stdin EOF detaches cleanly without destroying Rex session`() {
        val control = FakeControlSession()
        val tty = FakeTtyController(80, 24)
        val dataStream = FakeDataStream(nonce = 77L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, "idea:proj", "/tmp", null, null, null, null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            // Close stdin like IDE tab close
            stdinPipeOut.close()

            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
            assertTrue(control.destroyedSessions.isEmpty())
            assertTrue(tty.rawModeRestored)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `reclaims block ownership and resyncs size when user types after another client resized block`() {
        val control = FakeControlSession()
        val tty = FakeTtyController(cols = 135, rows = 22)
        val dataStream = FakeDataStream(nonce = 88L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, "idea:proj", "/tmp", null, null, null, null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))

            // Initial snapshot + another client (e.g. Rex.app) takes ownership and resizes to 80x40
            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;88;{\"type\":\"resize\",\"cols\":80,\"rows\":40,\"owner\":\"client:rex-app\"}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            Thread.sleep(50)

            val ownedBefore = control.ownedBlocks.size
            // Now user types in IDEA -> bridge should reclaim ownership and resize back to IDEA's 135x22
            stdinPipeOut.write("ls\n".toByteArray(StandardCharsets.UTF_8))
            stdinPipeOut.flush()

            val deadline = System.currentTimeMillis() + 3000
            while (control.writes.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("Expected bridge to reclaim ownership on input", control.ownedBlocks.size > ownedBefore)
            assertTrue("Expected bridge to resync size to 135x22", control.resizes.contains(135 to 22))
            assertEquals(listOf("ls\n"), control.writes)

            dataStream.pushChunk("\u001b_rex1;88;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\".toByteArray())
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `focus signal reclaims ownership, resizes, clears screen, and redraws VT after another client resized block`() {
        val control = FakeControlSession(vtFormatOutput = "clean-167x23-screen$ ")
        val tty = FakeTtyController(cols = 167, rows = 23)
        val dataStream = FakeDataStream(nonce = 91L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, "idea:proj", "/tmp", null, null, null, null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))

            // Initial snapshot owned by us -> focus should be a no-op
            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;91;{\"type\":\"resize\",\"cols\":167,\"rows\":23,\"owner\":\"client:fake\"}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            Thread.sleep(40)
            val ownedAfterInit = control.ownedBlocks.size
            tty.triggerFocusGained()
            assertEquals("Focus when already owner should be a no-op", ownedAfterInit, control.ownedBlocks.size)

            // Rex.app takes ownership at 189x51
            dataStream.pushChunk(
                ("\u001b_rex1;91;{\"type\":\"resize\",\"cols\":189,\"rows\":51,\"owner\":\"client:rex-app\"}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            Thread.sleep(40)

            // User clicks back into IDEA -> focus signal fires
            tty.triggerFocusGained()

            assertEquals(ownedAfterInit + 1, control.ownedBlocks.size)
            assertTrue(control.resizes.contains(167 to 23))

            // Server confirms resize back to IDEA's 167x23 -> bridge clears screen and replays clean VT before live bytes
            dataStream.pushChunk(
                ("\u001b_rex1;91;{\"type\":\"resize\",\"cols\":167,\"rows\":23,\"owner\":\"client:fake\"}\u001b\\" +
                    "after-sync\r\n" +
                    "\u001b_rex1;91;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))

            val rendered = stdout.toString(StandardCharsets.UTF_8)
            assertTrue("Expected screen clear on size-mismatch reclaim, got: $rendered", rendered.contains(RexPtyBridge.CLEAR_SCREEN_AND_SCROLLBACK))
            assertTrue("Expected VT redraw before live bytes, got: $rendered", rendered.contains("clean-167x23-screen$ ${RexPtyBridge.SYNC_END}after-sync\r\n"))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `writes bridge PID to pidFile on startup and removes it on exit`() {
        val pidFile = java.nio.file.Files.createTempFile("ij-rex-pid-test", ".pid")
        java.nio.file.Files.deleteIfExists(pidFile)

        val control = FakeControlSession()
        val tty = FakeTtyController(cols = 80, rows = 24)
        val dataStream = FakeDataStream(nonce = 92L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, "idea:proj", "/tmp", null, null, null, null, pidFile = pidFile)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Expected pidFile to exist while running", java.nio.file.Files.exists(pidFile))
            val writtenPid = java.nio.file.Files.readString(pidFile).trim().toLong()
            assertEquals(ProcessHandle.current().pid(), writtenPid)

            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;92;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                    "\u001b_rex1;92;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
            assertFalse("Expected pidFile to be deleted on exit", java.nio.file.Files.exists(pidFile))
        } finally {
            stdinPipeOut.close()
            java.nio.file.Files.deleteIfExists(pidFile)
            executor.shutdownNow()
        }
    }

    @Test
    fun `suppresses raw mismatched-size bytes while another client owns block and renders clipped atomic VT mirror`() {
        val wideStatusBar = "? for shortcuts" + " ".repeat(140) + "auto · high · 2%"
        val control = FakeControlSession(
            vtFormatOutput = "restored-matching-130x22",
            mirrorVtOutput = "<begin> lantern <end>\r\n$wideStatusBar\r\n"
        )
        val tty = FakeTtyController(cols = 130, rows = 22)
        val dataStream = FakeDataStream(nonce = 95L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, "idea:proj", "/tmp", null, null, null, null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(
                    control = control,
                    dataStreamFactory = { dataStream },
                    tty = tty,
                    stdin = stdinPipeIn,
                    stdout = stdout,
                    mirrorDebounceMs = 0L
                ).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))

            // Rex.app takes ownership at 189x51 and streams raw 189x51 cursor-positioned output
            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;95;{\"type\":\"resize\",\"cols\":189,\"rows\":51,\"owner\":\"client:rex-app\"}\u001b\\" +
                    "RAW_189x51_CURSOR_DIFF_ARTIFACT")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            Thread.sleep(60)

            val duringMismatch = stdout.toString(StandardCharsets.UTF_8)
            assertFalse(
                "Raw mismatched-size bytes must NOT be written directly to IDEA stdout: $duringMismatch",
                duringMismatch.contains("RAW_189x51_CURSOR_DIFF_ARTIFACT")
            )
            assertFalse(
                "Status bar wider than 130 cols must be clipped to prevent wrap artifacts: $duringMismatch",
                duringMismatch.contains("auto · high · 2%")
            )
            assertTrue(
                "Expected mirror output with clipped status bar and hidden cursor, got: $duringMismatch",
                duringMismatch.contains("${RexPtyBridge.SYNC_BEGIN}${RexPtyBridge.CLEAR_SCREEN_AND_SCROLLBACK}${RexPtyBridge.HIDE_CURSOR}<begin> lantern <end>\r\n? for shortcuts")
            )

            // User clicks back to IDEA -> server resizes back to 130x22 owned by IDEA -> cursor restored and live bytes resume
            dataStream.pushChunk(
                ("\u001b_rex1;95;{\"type\":\"resize\",\"cols\":130,\"rows\":22,\"owner\":\"client:fake\"}\u001b\\" +
                    "LIVE_130x22_OK\r\n" +
                    "\u001b_rex1;95;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
            val finalOut = stdout.toString(StandardCharsets.UTF_8)
            assertTrue("Expected cursor restored on ownership return, got: $finalOut", finalOut.contains(RexPtyBridge.SHOW_CURSOR))
            assertTrue("Expected live bytes after size match, got: $finalOut", finalOut.contains("LIVE_130x22_OK\r\n"))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `keeps bridge alive after child_exited when block stays open on Rex server and ignores input`() {
        val preservedView = RexSessionView(
            sessionId = "session:keep",
            label = "work",
            activeWindowId = "window:diff",
            windows = listOf(
                RexWindowInfo(
                    windowId = "window:diff",
                    label = "Diff",
                    focusedBlockId = "block:diff",
                    blocks = listOf(
                        RexBlockInfo(
                            blockId = "block:diff",
                            label = "git",
                            creatorName = "com.superlogical.terminal",
                            flavor = "com.superlogical.terminal.shell"
                        )
                    )
                )
            )
        )
        val control = FakeControlSession(
            vtFormatOutput = "diff --git a/foo b/foo\r\n+added\r\n",
            sessionView = preservedView
        )
        val tty = FakeTtyController(cols = 100, rows = 30)
        val dataStream = FakeDataStream(nonce = 96L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, null, null, null, "session:keep", "block:diff", null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))

            // Initial snapshot + child_exited(0) on a --keep-open block
            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;96;{\"type\":\"resize\",\"cols\":100,\"rows\":30}\u001b\\" +
                    "\u001b_rex1;96;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )

            // Bridge must stay alive so user can read the preserved output
            Thread.sleep(150)
            assertFalse("Bridge must stay open while --keep-open block remains in session view", exitFuture.isDone)

            // Typing into the preserved pane must not crash or close the bridge
            stdinPipeOut.write("q".toByteArray(StandardCharsets.UTF_8))
            stdinPipeOut.flush()
            Thread.sleep(80)
            assertFalse("Typing into preserved pane must not terminate bridge", exitFuture.isDone)
            assertTrue("No writes should be sent after child exited", control.writes.isEmpty())

            // Closing the data stream (when Rex closes the window/block) terminates the bridge cleanly
            dataStream.close()
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
            assertTrue(stdout.toString(StandardCharsets.UTF_8).contains("diff --git a/foo b/foo"))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `keeps bridge alive when terminalWrite rejects input on an already-exited keep-open block and stops retrying`() {
        val preservedView = RexSessionView(
            sessionId = "session:keep",
            label = "work",
            activeWindowId = "window:done",
            windows = listOf(
                RexWindowInfo(
                    windowId = "window:done",
                    label = "Tests",
                    focusedBlockId = "block:done",
                    blocks = listOf(
                        RexBlockInfo("block:done", "npm", "com.superlogical.terminal", "com.superlogical.terminal.shell")
                    )
                )
            )
        )
        val control = FakeControlSession(
            vtFormatOutput = "test summary\r\n",
            sessionView = preservedView,
            failWritesWithRpcError = true
        )
        val tty = FakeTtyController(cols = 80, rows = 24)
        val dataStream = FakeDataStream(nonce = 97L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, null, null, null, "session:keep", "block:done", null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            dataStream.pushChunk(
                "GHOSTSNP\u001b_rex1;97;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\"
                    .toByteArray(StandardCharsets.UTF_8)
            )

            stdinPipeOut.write("x".toByteArray(StandardCharsets.UTF_8))
            stdinPipeOut.flush()
            Thread.sleep(80)
            stdinPipeOut.write("y".toByteArray(StandardCharsets.UTF_8))
            stdinPipeOut.flush()
            Thread.sleep(80)
            assertFalse("RPC write rejection on already-exited preserved pane must not kill bridge", exitFuture.isDone)
            assertEquals("Should mark childExited after first rejection and not retry further writes", 1, control.writeAttempts.get())

            dataStream.close()
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `exits with child exit code on stream EOF when child_exited arrives before server removes block`() {
        val transientView = RexSessionView(
            sessionId = "session:race",
            label = "work",
            activeWindowId = "window:w1",
            windows = listOf(
                RexWindowInfo(
                    windowId = "window:w1",
                    label = "Shell",
                    focusedBlockId = "block:b1",
                    blocks = listOf(
                        RexBlockInfo("block:b1", "zsh", "com.superlogical.terminal", "com.superlogical.terminal.shell")
                    )
                )
            )
        )
        val control = FakeControlSession(sessionView = transientView)
        val tty = FakeTtyController(cols = 80, rows = 24)
        val dataStream = FakeDataStream(nonce = 98L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, null, null, null, "session:race", "block:b1", null)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;98;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                    "\u001b_rex1;98;{\"type\":\"child_exited\",\"exit_code\":42}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            // Rex finishes closing the block moments later and closes the data stream
            Thread.sleep(40)
            dataStream.close()
            assertEquals(42, exitFuture.get(5, TimeUnit.SECONDS))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `forwards bridge env keys listed in IJ_REX_FORWARD_ENV_KEYS when creating a new session`() {
        val control = FakeControlSession()
        val tty = FakeTtyController(cols = 80, rows = 24)
        val dataStream = FakeDataStream(nonce = 99L)

        val stdinPipeOut = PipedOutputStream()
        val stdinPipeIn = PipedInputStream(stdinPipeOut)
        val stdout = ByteArrayOutputStream()

        val args = RexBridgeArgs(null, "idea:proj", "/tmp", "bash", null, null, null, shell = "/bin/bash")
        val bridgeEnv = mapOf(
            RexPtyBridge.ENV_FORWARD_ENV_KEYS to "VIRTUAL_ENV,CUSTOM_FLAG",
            "VIRTUAL_ENV" to "/tmp/.venv",
            "CUSTOM_FLAG" to "yes",
            "UNLISTED_SECRET" to "ignore"
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val exitFuture = executor.submit<Int> {
                RexPtyBridge(control, { dataStream }, tty, stdinPipeIn, stdout, bridgeEnv = bridgeEnv).run(args)
            }
            assertTrue(dataStream.connectedLatch.await(3, TimeUnit.SECONDS))
            assertEquals("/bin/bash", control.lastShell)
            assertEquals(mapOf("VIRTUAL_ENV" to "/tmp/.venv", "CUSTOM_FLAG" to "yes"), control.lastEnv)

            dataStream.pushChunk(
                ("GHOSTSNP\u001b_rex1;99;{\"type\":\"resize\",\"cols\":80,\"rows\":24}\u001b\\" +
                    "\u001b_rex1;99;{\"type\":\"child_exited\",\"exit_code\":0}\u001b\\")
                    .toByteArray(StandardCharsets.UTF_8)
            )
            assertEquals(0, exitFuture.get(5, TimeUnit.SECONDS))
        } finally {
            stdinPipeOut.close()
            executor.shutdownNow()
        }
    }

    private class FakeTtyController(
        private var cols: Int,
        private var rows: Int
    ) : TtyController {
        @Volatile var rawModeEntered = false
        @Volatile var rawModeRestored = false
        private var resizeListener: ((Int, Int) -> Unit)? = null
        private var focusListener: (() -> Unit)? = null

        override fun enterRawMode() {
            rawModeEntered = true
        }

        override fun restoreMode() {
            rawModeRestored = true
        }

        override fun currentSize(): Pair<Int, Int> = cols to rows

        override fun onResize(listener: (Int, Int) -> Unit) {
            resizeListener = listener
        }

        override fun onFocusGained(listener: () -> Unit) {
            focusListener = listener
        }

        fun triggerResize(newCols: Int, newRows: Int) {
            cols = newCols
            rows = newRows
            resizeListener?.invoke(newCols, newRows)
        }

        fun triggerFocusGained() {
            focusListener?.invoke()
        }
    }

    private class FakeDataStream(private val nonce: Long) : RexDataStream {
        val connectedLatch = CountDownLatch(1)
        private val chunks = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        @Volatile private var closed = false

        override fun handshake(ticketBase64Url: String): RexDataHandshake.Welcome {
            connectedLatch.countDown()
            return RexDataHandshake.Welcome(ByteArray(16), 60_000L, nonce)
        }

        override fun readChunk(): ByteArray? {
            if (closed && chunks.isEmpty()) return null
            val item = chunks.take()
            return if (item.isEmpty() && closed) null else item
        }

        fun pushChunk(bytes: ByteArray) {
            chunks.put(bytes)
        }

        override fun close() {
            closed = true
            chunks.offer(ByteArray(0))
        }
    }

    private class FakeControlSession(
        private val existingSessions: MutableList<RexSessionSummary> = mutableListOf(),
        private val vtFormatOutput: String = "",
        private val mirrorVtOutput: String = vtFormatOutput,
        private val sessionView: RexSessionView? = null,
        private val failWritesWithRpcError: Boolean = false
    ) : RexControlSession {
        override val welcome = RexControlWelcome("client:fake", "tok", 1_048_576, 31)
        val createdSessions = CopyOnWriteArrayList<String>()
        val createdWindows = CopyOnWriteArrayList<String>()
        val ownedBlocks = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val writes = CopyOnWriteArrayList<String>()
        val writeAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        val resizes = CopyOnWriteArrayList<Pair<Int, Int>>()
        val destroyedSessions = CopyOnWriteArrayList<String>()
        @Volatile var lastShell: String? = null
        @Volatile var lastEnv: Map<String, String> = emptyMap()

        override fun listSessions(): List<RexSessionSummary> = existingSessions.toList()

        override fun createSession(
            label: String,
            cwd: String?,
            cols: Int,
            rows: Int,
            windowLabel: String?,
            command: List<String>?,
            keepOpen: Boolean,
            shell: String?,
            env: Map<String, String>
        ): RexCreatedSession {
            lastShell = shell
            lastEnv = env
            createdSessions.add("$label:$cwd:${cols}x$rows")
            return RexCreatedSession("session:new-1", "window:new-1", "block:new-1")
        }

        override fun newWindow(
            sessionId: String,
            windowLabel: String?,
            cwd: String?,
            cols: Int,
            rows: Int,
            command: List<String>?,
            keepOpen: Boolean,
            shell: String?,
            env: Map<String, String>
        ): RexCreatedWindow {
            lastShell = shell
            lastEnv = env
            createdWindows.add("$sessionId:$cwd:${cols}x$rows")
            return RexCreatedWindow("window:w-2", listOf("block:b-2"))
        }

        override fun attachSession(sessionId: String): RexSessionView =
            sessionView ?: RexSessionView(sessionId, "label", null, emptyList())

        override fun attachAll(eventScope: String): List<RexSessionSummary> = existingSessions.toList()

        override fun getSessionView(sessionId: String): RexSessionView =
            sessionView ?: RexSessionView(sessionId, "label", null, emptyList())

        override fun ownBlocks(sessionId: String, blockIds: List<String>, mode: String) {
            ownedBlocks.add(sessionId to blockIds)
        }

        override fun connectData(sessionId: String, blockId: String): RexDataTicket =
            RexDataTicket("AAECAwQFBgcICQoLDA0ODw", 60_000L)

        override fun terminalWrite(sessionId: String, blockId: String, data: String): Int {
            writeAttempts.incrementAndGet()
            if (failWritesWithRpcError) {
                throw RexRpcException("failed_precondition", "terminal child has exited", 409)
            }
            writes.add(data)
            return data.toByteArray().size
        }

        override fun terminalResize(sessionId: String, blockId: String, cols: Int, rows: Int) {
            resizes.add(cols to rows)
        }

        override fun terminalFormatVt(sessionId: String, blockId: String): String = vtFormatOutput

        override fun terminalFormatMirrorVt(sessionId: String, blockId: String): String = mirrorVtOutput

        override fun setSessionLabel(sessionId: String, label: String) {}

        override fun setWindowLabel(sessionId: String, windowId: String, label: String) {}

        override fun focusWindow(sessionId: String, windowId: String) {}

        override fun moveWindow(sessionId: String, windowId: String, beforeWindowId: String?) {}

        override fun closeWindow(sessionId: String, windowId: String) {}

        override fun destroySession(sessionId: String) {
            destroyedSessions.add(sessionId)
        }

        override fun close() {}
    }
}
