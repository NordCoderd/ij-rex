package com.github.nordcoderd.ijrex.bridge

import com.github.nordcoderd.ijrex.protocol.RexControlClient
import com.github.nordcoderd.ijrex.protocol.RexControlSession
import com.github.nordcoderd.ijrex.protocol.RexRpcException
import com.github.nordcoderd.ijrex.protocol.RexSocketLocator
import com.github.nordcoderd.ijrex.protocol.RexStreamControlMessage
import com.github.nordcoderd.ijrex.protocol.RexTerminalStreamDecoder
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

class RexPtyBridge(
    private val control: RexControlSession,
    private val dataStreamFactory: () -> RexDataStream,
    private val tty: TtyController,
    private val stdin: InputStream,
    private val stdout: OutputStream,
    private val mirrorDebounceMs: Long = 150L,
    private val bridgeEnv: Map<String, String> = System.getenv()
) {

    fun run(args: RexBridgeArgs): Int {
        args.pidFile?.let { file ->
            runCatching {
                Files.writeString(file, ProcessHandle.current().pid().toString(), StandardCharsets.UTF_8)
                file.toFile().deleteOnExit()
            }
        }
        tty.enterRawMode()
        try {
            val (cols, rows) = tty.currentSize()
            val (sessionId, blockId) = resolveTargetBlock(args, cols, rows)

            control.attachSession(sessionId)
            control.ownBlocks(sessionId, listOf(blockId), mode = "take")
            if (args.isAttachMode) {
                control.terminalResize(sessionId, blockId, cols, rows)
            }

            val ticket = control.connectData(sessionId, blockId)
            val running = AtomicBoolean(true)
            val childExited = AtomicBoolean(false)
            val exitCode = AtomicInteger(0)
            val needsOwnershipReclaim = AtomicBoolean(false)
            val serverSizeMismatched = AtomicBoolean(false)
            val pendingCleanRedraw = AtomicBoolean(false)
            val mirrorDirty = AtomicBoolean(false)
            val lastMirrorRefreshMs = AtomicLong(0L)
            val stdoutLock = Any()

            fun writeStdout(bytes: ByteArray) {
                if (bytes.isEmpty()) return
                synchronized(stdoutLock) {
                    stdout.write(bytes)
                    stdout.flush()
                }
            }

            fun writeAtomicScreen(vt: String, hideCursor: Boolean = false, showCursor: Boolean = false) {
                val cursorSeq = when {
                    hideCursor -> HIDE_CURSOR
                    showCursor -> SHOW_CURSOR
                    else -> ""
                }
                writeStdout(
                    (SYNC_BEGIN + CLEAR_SCREEN_AND_SCROLLBACK + cursorSeq + vt + SYNC_END)
                        .toByteArray(StandardCharsets.UTF_8)
                )
            }

            fun refreshMirrorSnapshot() {
                mirrorDirty.set(false)
                lastMirrorRefreshMs.set(System.currentTimeMillis())
                val mirrorVt = runCatching { control.terminalFormatMirrorVt(sessionId, blockId) }.getOrNull() ?: return
                if (serverSizeMismatched.get()) {
                    val (localCols, _) = tty.currentSize()
                    val clipped = AnsiLineClipper.prepareMirrorFrame(mirrorVt, localCols)
                    writeAtomicScreen(clipped, hideCursor = true)
                }
            }

            fun reclaimOwnershipAndResize() {
                if (!needsOwnershipReclaim.compareAndSet(true, false)) return
                runCatching {
                    control.ownBlocks(sessionId, listOf(blockId), mode = "take")
                    val (curCols, curRows) = tty.currentSize()
                    control.terminalResize(sessionId, blockId, curCols, curRows)
                }
            }

            tty.onResize { newCols, newRows ->
                if (running.get()) {
                    runCatching {
                        if (needsOwnershipReclaim.compareAndSet(true, false)) {
                            control.ownBlocks(sessionId, listOf(blockId), mode = "take")
                        }
                        control.terminalResize(sessionId, blockId, newCols, newRows)
                    }
                }
            }

            tty.onFocusGained {
                if (running.get()) {
                    reclaimOwnershipAndResize()
                }
            }

            // Catch any PTY resize that occurred while connecting before WINCH handler was registered
            val (postConnectCols, postConnectRows) = tty.currentSize()
            if (postConnectCols != cols || postConnectRows != rows) {
                runCatching { control.terminalResize(sessionId, blockId, postConnectCols, postConnectRows) }
            }

            dataStreamFactory().use { dataStream ->
                val welcome = dataStream.handshake(ticket.ticketBase64Url)

                val stdinThread = Thread({
                    forwardStdin(sessionId, blockId, running, childExited, { reclaimOwnershipAndResize() }, dataStream)
                }, "ij-rex-stdin").apply {
                    isDaemon = true
                    start()
                }

                // Trailing-edge mirror flush so the final frame after streaming stops always renders cleanly
                val mirrorThread = Thread({
                    val pollMs = maxOf(50L, mirrorDebounceMs)
                    while (running.get()) {
                        try {
                            Thread.sleep(pollMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (running.get() && serverSizeMismatched.get() && mirrorDirty.get()) {
                            val elapsed = System.currentTimeMillis() - lastMirrorRefreshMs.get()
                            if (elapsed >= mirrorDebounceMs) {
                                refreshMirrorSnapshot()
                            }
                        }
                    }
                }, "ij-rex-mirror").apply {
                    isDaemon = true
                    start()
                }

                val decoder = RexTerminalStreamDecoder(welcome.channelNonce) { msg ->
                    when (msg) {
                        is RexStreamControlMessage.ChildExited -> {
                            exitCode.set(msg.exitCode)
                            childExited.set(true)
                            // Keep the bridge open when Rex preserves the block (e.g. --keep-open or quick failure)
                            if (isConfirmedBlockRemoved(sessionId, blockId)) {
                                running.set(false)
                            }
                        }
                        is RexStreamControlMessage.Resize -> {
                            val myClientId = control.welcome.clientId
                            val (localCols, localRows) = tty.currentSize()
                            if (msg.owner != null && myClientId != null) {
                                if (msg.owner != myClientId) {
                                    needsOwnershipReclaim.set(true)
                                    if (msg.cols != localCols || msg.rows != localRows) {
                                        serverSizeMismatched.set(true)
                                        mirrorDirty.set(true)
                                    } else {
                                        serverSizeMismatched.set(false)
                                    }
                                } else {
                                    needsOwnershipReclaim.set(false)
                                    if (msg.cols == localCols && msg.rows == localRows &&
                                        serverSizeMismatched.compareAndSet(true, false)
                                    ) {
                                        mirrorDirty.set(false)
                                        pendingCleanRedraw.set(true)
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }

                var vtReplayed = !args.isAttachMode
                while (running.get()) {
                    val chunk = dataStream.readChunk() ?: break
                    val liveBytes = decoder.feed(chunk)
                    var skipLiveForCurrentChunk = false
                    if (!vtReplayed && decoder.hasPassedInitialSnapshot) {
                        vtReplayed = true
                        val vt = runCatching { control.terminalFormatVt(sessionId, blockId) }.getOrDefault("")
                        if (vt.isNotEmpty()) {
                            writeAtomicScreen(vt)
                            skipLiveForCurrentChunk = true
                        }
                    } else if (pendingCleanRedraw.compareAndSet(true, false)) {
                        val vt = runCatching { control.terminalFormatVt(sessionId, blockId) }.getOrDefault("")
                        writeAtomicScreen(vt, showCursor = true)
                    }

                    if (!skipLiveForCurrentChunk && liveBytes.isNotEmpty()) {
                        if (serverSizeMismatched.get()) {
                            // Another client (e.g. Rex.app) owns the block at a different size.
                            // Never dump raw mismatched cursor-move bytes into IDEA; render clean unwrapped VT instead.
                            mirrorDirty.set(true)
                            val elapsed = System.currentTimeMillis() - lastMirrorRefreshMs.get()
                            if (elapsed >= mirrorDebounceMs) {
                                refreshMirrorSnapshot()
                            }
                        } else {
                            writeStdout(liveBytes)
                        }
                    }
                }

                running.set(false)
                stdinThread.interrupt()
                mirrorThread.interrupt()
            }

            return exitCode.get()
        } finally {
            tty.restoreMode()
            args.pidFile?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun resolveTargetBlock(args: RexBridgeArgs, cols: Int, rows: Int): Pair<String, String> {
        if (args.isAttachMode) {
            return args.attachSessionId!! to args.attachBlockId!!
        }

        val forwardedEnv = extractBridgeForwardedEnv()
        val targetLabel = args.sessionLabel?.takeIf { it.isNotBlank() } ?: "idea"
        val existing = control.listSessions().firstOrNull { it.label == targetLabel }
        if (existing != null) {
            control.attachSession(existing.sessionId)
            val window = control.newWindow(
                sessionId = existing.sessionId,
                windowLabel = args.windowLabel,
                cwd = args.cwd,
                cols = cols,
                rows = rows,
                command = args.command,
                shell = args.shell,
                env = forwardedEnv
            )
            val blockId = window.blockIds.firstOrNull()
                ?: error("Rex server returned no block_id for new window in ${existing.sessionId}")
            return existing.sessionId to blockId
        }

        val created = control.createSession(
            label = targetLabel,
            cwd = args.cwd,
            cols = cols,
            rows = rows,
            windowLabel = args.windowLabel,
            command = args.command,
            shell = args.shell,
            env = forwardedEnv
        )
        val blockId = created.firstBlockId
            ?: error("Rex server returned no initial block_id for session ${created.sessionId}")
        return created.sessionId to blockId
    }

    private fun forwardStdin(
        sessionId: String,
        blockId: String,
        running: AtomicBoolean,
        childExited: AtomicBoolean,
        reclaimIfNeeded: () -> Unit,
        dataStream: RexDataStream
    ) {
        val buf = ByteArray(4096)
        try {
            while (running.get()) {
                val n = stdin.read(buf)
                if (n < 0) {
                    // IDE tab closed: detach cleanly without closing Rex block
                    running.set(false)
                    dataStream.close()
                    break
                }
                if (n > 0) {
                    if (childExited.get()) continue
                    reclaimIfNeeded()
                    if (!running.get() || childExited.get()) continue
                    val text = String(buf, 0, n, StandardCharsets.UTF_8)
                    try {
                        control.terminalWrite(sessionId, blockId, text)
                    } catch (e: RexRpcException) {
                        if (isChildExitedWriteError(e) && !isConfirmedBlockRemoved(sessionId, blockId)) {
                            // Preserved (--keep-open) panes reject input after exit; stop forwarding input
                            childExited.set(true)
                        } else {
                            throw e
                        }
                    }
                }
            }
        } catch (_: Exception) {
            running.set(false)
            runCatching { dataStream.close() }
        }
    }

    private fun extractBridgeForwardedEnv(): Map<String, String> {
        val rawKeys = bridgeEnv[ENV_FORWARD_ENV_KEYS]?.trim().orEmpty()
        if (rawKeys.isEmpty()) return emptyMap()
        return buildMap {
            for (key in rawKeys.split(',')) {
                val trimmed = key.trim()
                if (trimmed.isEmpty()) continue
                bridgeEnv[trimmed]?.let { put(trimmed, it) }
            }
        }
    }

    private fun isConfirmedBlockRemoved(sessionId: String, blockId: String): Boolean =
        try {
            !control.getSessionView(sessionId).containsBlock(blockId)
        } catch (e: RexRpcException) {
            e.code in NOT_FOUND_ERROR_CODES
        } catch (_: Exception) {
            false
        }

    private fun isChildExitedWriteError(error: RexRpcException): Boolean =
        error.code == "failed_precondition" ||
            error.code == "conflict" ||
            error.message.contains("exit", ignoreCase = true)

    companion object {
        const val ENV_FORWARD_ENV_KEYS = "IJ_REX_FORWARD_ENV_KEYS"
        private val NOT_FOUND_ERROR_CODES = setOf("not_found", "session_not_found", "block_not_found")
        const val SYNC_BEGIN = "\u001b[?2026h"
        const val SYNC_END = "\u001b[?2026l"
        const val HIDE_CURSOR = "\u001b[?25l"
        const val SHOW_CURSOR = "\u001b[?25h"
        const val CLEAR_SCREEN_AND_SCROLLBACK = "\u001b[0m\u001b[2J\u001b[3J\u001b[H"
    }
}

object RexPtyBridgeMain {
    @JvmStatic
    fun main(rawArgs: Array<String>) {
        val exitCode = try {
            val args = RexBridgeArgs.parse(rawArgs)
            val socketPath = args.socketPath ?: RexSocketLocator.resolveSocketPath()
            RexControlClient.connect(socketPath, clientName = "ij-rex-bridge").use { control ->
                val bridge = RexPtyBridge(
                    control = control,
                    dataStreamFactory = { UnixRexDataStream(socketPath) },
                    tty = PosixTtyController(),
                    stdin = System.`in`,
                    stdout = System.out
                )
                bridge.run(args)
            }
        } catch (e: Exception) {
            System.err.println("[ij-rex] Bridge error: ${e.message}")
            1
        }
        exitProcess(exitCode)
    }
}
