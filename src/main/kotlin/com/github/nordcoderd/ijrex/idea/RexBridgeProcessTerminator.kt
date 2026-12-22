package com.github.nordcoderd.ijrex.idea

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

object RexBridgeProcessTerminator {

    fun terminateAndWait(
        pidFile: Path?,
        fallbackPid: Long?,
        timeoutMs: Long = 1500L
    ): Boolean {
        val pid = readPid(pidFile) ?: fallbackPid ?: return true
        val handle = ProcessHandle.of(pid).orElse(null) ?: return true
        if (!handle.isAlive) return true

        runCatching { handle.destroy() }
        val exitedGracefully = waitForExit(handle, timeoutMs)
        if (exitedGracefully) return true

        runCatching { handle.destroyForcibly() }
        return waitForExit(handle, minOf(500L, timeoutMs))
    }

    private fun waitForExit(handle: ProcessHandle, timeoutMs: Long): Boolean {
        if (!handle.isAlive) return true
        return try {
            handle.onExit().get(timeoutMs, TimeUnit.MILLISECONDS)
            !handle.isAlive
        } catch (_: Exception) {
            !handle.isAlive
        }
    }

    internal fun readPid(pidFile: Path?): Long? {
        if (pidFile == null || !Files.exists(pidFile)) return null
        return runCatching { Files.readString(pidFile).trim().toLong() }.getOrNull()
    }
}
