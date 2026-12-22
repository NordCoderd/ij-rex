package com.github.nordcoderd.ijrex.bridge

import sun.misc.Signal
import java.io.File

interface TtyController {
    fun enterRawMode()
    fun restoreMode()
    fun currentSize(): Pair<Int, Int>
    fun onResize(listener: (cols: Int, rows: Int) -> Unit)
    fun onFocusGained(listener: () -> Unit) {}
}

class PosixTtyController : TtyController {
    private val sttyExecutable: String = resolveSttyExecutable()
    private var savedSttyState: String? = null

    override fun enterRawMode() {
        savedSttyState = runStty("-g")?.trim()?.takeIf { it.isNotEmpty() }
        runStty("raw", "-echo")
    }

    override fun restoreMode() {
        val saved = savedSttyState ?: return
        runStty(saved)
    }

    override fun currentSize(): Pair<Int, Int> {
        parseSttySize(runStty("size"))?.let { return it }
        val envCols = System.getenv("COLUMNS")?.toIntOrNull()?.takeIf { it > 0 } ?: 80
        val envRows = System.getenv("LINES")?.toIntOrNull()?.takeIf { it > 0 } ?: 24
        return envCols to envRows
    }

    override fun onResize(listener: (cols: Int, rows: Int) -> Unit) {
        try {
            Signal.handle(Signal("WINCH")) {
                val (cols, rows) = currentSize()
                listener(cols, rows)
            }
        } catch (_: IllegalArgumentException) {
            // Platform does not support SIGWINCH
        }
    }

    override fun onFocusGained(listener: () -> Unit) {
        try {
            Signal.handle(Signal("USR1")) {
                listener()
            }
        } catch (_: IllegalArgumentException) {
            // Platform does not support SIGUSR1
        }
    }

    private fun runStty(vararg args: String): String? {
        return try {
            val process = ProcessBuilder(listOf(sttyExecutable) + args)
                .redirectInput(ProcessBuilder.Redirect.INHERIT)
                .redirectErrorStream(true)
                .start()
            val out = process.inputStream.bufferedReader().readText()
            if (process.waitFor() == 0) out else null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        fun parseSttySize(output: String?): Pair<Int, Int>? {
            val trimmed = output?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size != 2) return null
            val rows = parts[0].toIntOrNull() ?: return null
            val cols = parts[1].toIntOrNull() ?: return null
            if (rows <= 0 || cols <= 0) return null
            return cols to rows
        }

        private fun resolveSttyExecutable(): String =
            listOf("/bin/stty", "/usr/bin/stty").firstOrNull { File(it).canExecute() } ?: "stty"
    }
}
