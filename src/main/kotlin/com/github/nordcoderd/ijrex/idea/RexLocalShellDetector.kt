package com.github.nordcoderd.ijrex.idea

import java.nio.file.Files
import java.nio.file.Path

data class RexDetectedShell(
    val name: String,
    val path: String,
    val options: List<String> = emptyList()
)

object RexLocalShellDetector {

    private val UNIX_BIN_DIRS = listOf(
        "/bin",
        "/usr/bin",
        "/usr/local/bin",
        "/opt/homebrew/bin",
        "/opt/local/bin"
    )

    private val UNIX_SHELL_NAMES = listOf(
        "zsh",
        "bash",
        "fish",
        "sh",
        "pwsh",
        "nu",
        "dash",
        "ksh",
        "tcsh",
        "csh"
    )

    fun detectLocalShells(
        osName: String = System.getProperty("os.name").orEmpty(),
        env: Map<String, String> = System.getenv(),
        etcShellsPath: Path = Path.of("/etc/shells"),
        unixBinDirs: List<String> = UNIX_BIN_DIRS,
        isExecutableFile: (Path) -> Boolean = { Files.isRegularFile(it) && Files.isExecutable(it) }
    ): List<RexDetectedShell> {
        val lowerOs = osName.lowercase()
        return if (lowerOs.contains("win")) {
            detectWindowsShells(env, isExecutableFile)
        } else {
            detectUnixShells(env, etcShellsPath, unixBinDirs, isExecutableFile)
        }
    }

    internal fun detectUnixShells(
        env: Map<String, String>,
        etcShellsPath: Path,
        unixBinDirs: List<String>,
        isExecutableFile: (Path) -> Boolean
    ): List<RexDetectedShell> {
        val candidatePaths = LinkedHashSet<Path>()

        env["SHELL"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { Path.of(raw).normalize() }.getOrNull()?.let { candidatePaths.add(it) }
        }

        if (Files.isRegularFile(etcShellsPath)) {
            runCatching { Files.readAllLines(etcShellsPath) }.getOrDefault(emptyList())
                .asSequence()
                .map { it.substringBefore('#').trim() }
                .filter { it.startsWith("/") }
                .forEach { raw ->
                    runCatching { Path.of(raw).normalize() }.getOrNull()?.let { candidatePaths.add(it) }
                }
        }

        for (dir in unixBinDirs) {
            val dirPath = runCatching { Path.of(dir) }.getOrNull() ?: continue
            for (name in UNIX_SHELL_NAMES) {
                candidatePaths.add(dirPath.resolve(name).normalize())
            }
        }

        return candidatePaths
            .filter { path -> runCatching { isExecutableFile(path) }.getOrDefault(false) }
            .map { path ->
                val name = path.fileName?.toString().orEmpty().ifBlank { path.toString() }
                RexDetectedShell(name = name, path = path.toString())
            }
    }

    internal fun detectWindowsShells(
        env: Map<String, String>,
        isExecutableFile: (Path) -> Boolean
    ): List<RexDetectedShell> {
        val systemRoot = env["SystemRoot"] ?: env["WINDIR"] ?: "C:\\Windows"
        val programFiles = env["ProgramFiles"] ?: "C:\\Program Files"
        val candidates = listOf(
            "PowerShell" to Path.of(programFiles, "PowerShell", "7", "pwsh.exe"),
            "Windows PowerShell" to Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe"),
            "Command Prompt" to Path.of(systemRoot, "System32", "cmd.exe"),
            "Git Bash" to Path.of(programFiles, "Git", "bin", "bash.exe")
        )
        return candidates
            .filter { (_, path) -> runCatching { isExecutableFile(path) }.getOrDefault(false) }
            .map { (name, path) -> RexDetectedShell(name = name, path = path.toString()) }
    }
}
