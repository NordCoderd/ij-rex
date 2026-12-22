package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.bridge.RexPtyBridgeMain
import com.google.gson.Gson
import com.intellij.util.PathUtil
import java.io.File
import java.net.URI
import java.nio.file.Path
import java.util.UUID

object RexBridgeCommandBuilder {

    private val KNOWN_SHELL_BASENAMES = setOf(
        "zsh", "bash", "sh", "fish", "dash", "ksh", "tcsh", "csh", "nu", "pwsh", "powershell"
    )
    private val INTERACTIVE_SHELL_FLAGS = setOf(
        "-l", "--login", "-i", "--interactive", "-il", "-li"
    )

    fun buildNewTabCommand(
        javaExecutable: String,
        classpath: String,
        socketPath: Path,
        sessionLabel: String,
        workingDirectory: String?,
        windowLabel: String?,
        explicitCommand: List<String>?,
        pidFile: Path? = null,
        shell: String? = null
    ): List<String> = buildList {
        addBridgeBase(javaExecutable, classpath, socketPath)
        add("--session")
        add(sessionLabel)
        if (!workingDirectory.isNullOrBlank()) {
            add("--cwd")
            add(workingDirectory)
        }
        if (!windowLabel.isNullOrBlank()) {
            add("--window-label")
            add(windowLabel)
        }
        if (!shell.isNullOrBlank()) {
            add("--shell")
            add(shell)
        }
        if (pidFile != null) {
            add("--pid-file")
            add(pidFile.toString())
        }
        if (!explicitCommand.isNullOrEmpty()) {
            add("--")
            addAll(explicitCommand)
        }
    }

    fun buildAttachCommand(
        javaExecutable: String,
        classpath: String,
        socketPath: Path,
        sessionId: String,
        blockId: String,
        pidFile: Path? = null
    ): List<String> = buildList {
        addBridgeBase(javaExecutable, classpath, socketPath)
        add("--session-id")
        add(sessionId)
        add("--block-id")
        add(blockId)
        if (pidFile != null) {
            add("--pid-file")
            add(pidFile.toString())
        }
    }

    private fun MutableList<String>.addBridgeBase(
        javaExecutable: String,
        classpath: String,
        socketPath: Path
    ) {
        add(javaExecutable)
        add("-Djava.awt.headless=true")
        add("-Dapple.awt.UIElement=true")
        add("-cp")
        add(classpath)
        add(RexPtyBridgeMain::class.java.name)
        add("--socket")
        add(socketPath.toString())
    }

    fun createTempPidFile(): Path =
        Path.of(System.getProperty("java.io.tmpdir"), "ij-rex-bridge-${UUID.randomUUID()}.pid")

    fun extractFlagValue(command: List<String>, flag: String): String? {
        val idx = command.indexOf(flag)
        return if (idx >= 0 && idx + 1 < command.size) command[idx + 1] else null
    }

    fun extractPidFile(command: List<String>): Path? =
        extractFlagValue(command, "--pid-file")?.let(Path::of)

    fun isBridgeCommand(command: List<String>): Boolean =
        command.any { it == RexPtyBridgeMain::class.java.name }

    /**
     * Returns null when [command] is just launching a standard interactive shell
     * (so Rex uses its own configured shell). Returns [command] unchanged when
     * the caller explicitly asked to run a specific program or `-c` script.
     */
    fun extractExplicitCommand(command: List<String>): List<String>? {
        if (command.isEmpty()) return null
        val basename = Path.of(command.first()).fileName?.toString()?.lowercase()?.removeSuffix(".exe").orEmpty()
        if (basename !in KNOWN_SHELL_BASENAMES) return command
        val flags = command.drop(1)
        return if (flags.all { it in INTERACTIVE_SHELL_FLAGS }) null else command
    }

    fun resolveRuntimeJavaExecutable(): String {
        val javaHome = System.getProperty("java.home")
        val exeName = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) "java.exe" else "java"
        return Path.of(javaHome, "bin", exeName).toString()
    }

    fun resolveRuntimeClasspath(): String {
        val classes = listOf(
            RexPtyBridgeMain::class.java,
            Gson::class.java,
            Unit::class.java
        )
        return classes
            .mapNotNull { resolveClassLocation(it) }
            .distinct()
            .joinToString(File.pathSeparator)
    }

    internal fun resolveClassLocation(clazz: Class<*>): String? {
        runCatching { PathUtil.getJarPathForClass(clazz) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        runCatching {
            val location = clazz.protectionDomain?.codeSource?.location ?: return@runCatching null
            urlToLocalPath(location.toString(), clazz)
        }.getOrNull()?.let { return it }

        val resourcePath = "/" + clazz.name.replace('.', '/') + ".class"
        val resourceUrl = clazz.getResource(resourcePath) ?: return null
        return urlToLocalPath(resourceUrl.toString(), clazz)
    }

    private fun urlToLocalPath(urlString: String, clazz: Class<*>): String? {
        return when {
            urlString.startsWith("jar:file:") -> {
                val jarUri = urlString.removePrefix("jar:").substringBefore("!/")
                runCatching { Path.of(URI.create(jarUri)).toAbsolutePath().toString() }.getOrNull()
            }
            urlString.startsWith("file:") -> {
                val fullPath = runCatching { Path.of(URI.create(urlString)).toAbsolutePath() }.getOrNull()
                    ?: return null
                val suffix = clazz.name.replace('.', File.separatorChar) + ".class"
                val str = fullPath.toString()
                if (str.endsWith(suffix)) {
                    str.removeSuffix(suffix).trimEnd(File.separatorChar).ifEmpty { File.separator }
                } else {
                    str
                }
            }
            else -> null
        }
    }
}
