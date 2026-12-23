package com.github.nordcoderd.ijrex.idea

import org.jetbrains.plugins.terminal.session.ShellName
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptions
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID

enum class RexShellInterceptKind {
    ZSH_ZDOTDIR,
    SHELL_INTEGRATION_POSIX,
    SHELL_INTEGRATION_FISH,
    SHELL_INTEGRATION_POWERSHELL,
    BASH_ENV,
    POSIX_ENV
}

class RexShellExecLauncher(
    private val launchDir: Path = defaultLaunchDir()
) {

    fun determineInterceptKind(
        options: MutableShellExecOptions,
        explicitCommand: List<String>?
    ): RexShellInterceptKind? {
        val command = options.execCommand.command
        if (command.isEmpty()) return null
        val basename = Path.of(command.first()).fileName?.toString()?.lowercase()?.removeSuffix(".exe").orEmpty()
        val hasZshNoRcs = basename == "zsh" && command.drop(1).any { it == "-f" || it == "--no-rcs" }

        // Zsh always reads $ZDOTDIR/.zshenv first (even without IDE Shell Integration, and before user .zshrc)
        if (basename == "zsh" && !hasZshNoRcs) {
            return RexShellInterceptKind.ZSH_ZDOTDIR
        }

        // Non-interactive `bash -c ...` reads $BASH_ENV
        if (basename == "bash" && explicitCommand != null && command.drop(1).any { it == "-c" }) {
            return RexShellInterceptKind.BASH_ENV
        }

        if (explicitCommand != null) {
            return null
        }

        val configurer = options.shellIntegrationConfigurer
        if (configurer != null) {
            return when (configurer.shellName) {
                ShellName.FISH -> RexShellInterceptKind.SHELL_INTEGRATION_FISH
                ShellName.POWERSHELL -> RexShellInterceptKind.SHELL_INTEGRATION_POWERSHELL
                else -> RexShellInterceptKind.SHELL_INTEGRATION_POSIX
            }
        }

        return when (basename) {
            "sh", "dash", "ksh" -> RexShellInterceptKind.POSIX_ENV
            else -> null
        }
    }

    fun installLaunch(
        kind: RexShellInterceptKind,
        options: MutableShellExecOptions,
        bridgeCommand: List<String>,
        originalZdotdir: String?
    ): Path {
        ensureLaunchDir()
        cleanupStaleExecScripts()

        return when (kind) {
            RexShellInterceptKind.ZSH_ZDOTDIR -> {
                val execScript = writePosixExecScript(
                    bridgeCommand = bridgeCommand,
                    restoreEnvVar = "ZDOTDIR",
                    restoreEnvValue = originalZdotdir
                )
                val zdotdir = ensureZdotdirBootstrap()
                options.setEnvironmentVariable("ZDOTDIR", zdotdir.toString())
                options.setEnvironmentVariable(ENV_EXEC_FILE, execScript.toString())
                execScript
            }

            RexShellInterceptKind.SHELL_INTEGRATION_POSIX -> {
                val execScript = writePosixExecScript(bridgeCommand = bridgeCommand)
                val bootstrap = ensurePosixBootstrap()
                options.setEnvironmentVariable(ENV_EXEC_FILE, execScript.toString())
                options.shellIntegrationConfigurer?.sourceShellScriptAtShellStartup(bootstrap, emptyList())
                execScript
            }

            RexShellInterceptKind.SHELL_INTEGRATION_FISH -> {
                val execScript = writePosixExecScript(bridgeCommand = bridgeCommand)
                val bootstrap = ensureFishBootstrap()
                options.setEnvironmentVariable(ENV_EXEC_FILE, execScript.toString())
                options.shellIntegrationConfigurer?.sourceShellScriptAtShellStartup(bootstrap, emptyList())
                execScript
            }

            RexShellInterceptKind.SHELL_INTEGRATION_POWERSHELL -> {
                val execScript = writePowerShellExecScript(bridgeCommand = bridgeCommand)
                val bootstrap = ensurePowerShellBootstrap()
                options.setEnvironmentVariable(ENV_EXEC_FILE, execScript.toString())
                options.shellIntegrationConfigurer?.sourceShellScriptAtShellStartup(bootstrap, emptyList())
                execScript
            }

            RexShellInterceptKind.BASH_ENV -> {
                val originalBashEnv = options.envs["BASH_ENV"]
                val execScript = writePosixExecScript(
                    bridgeCommand = bridgeCommand,
                    restoreEnvVar = "BASH_ENV",
                    restoreEnvValue = originalBashEnv
                )
                val bootstrap = ensurePosixBootstrap()
                options.setEnvironmentVariable("BASH_ENV", bootstrap.toString())
                options.setEnvironmentVariable(ENV_EXEC_FILE, execScript.toString())
                execScript
            }

            RexShellInterceptKind.POSIX_ENV -> {
                val originalEnv = options.envs["ENV"]
                val execScript = writePosixExecScript(
                    bridgeCommand = bridgeCommand,
                    restoreEnvVar = "ENV",
                    restoreEnvValue = originalEnv
                )
                val bootstrap = ensurePosixBootstrap()
                options.setEnvironmentVariable("ENV", bootstrap.toString())
                options.setEnvironmentVariable(ENV_EXEC_FILE, execScript.toString())
                execScript
            }
        }
    }

    private fun ensureLaunchDir() {
        Files.createDirectories(launchDir)
        runCatching {
            Files.setPosixFilePermissions(launchDir, PosixFilePermissions.fromString("rwx------"))
        }
    }

    private fun ensureZdotdirBootstrap(): Path {
        val zdotdir = launchDir.resolve("zdotdir")
        Files.createDirectories(zdotdir)
        runCatching {
            Files.setPosixFilePermissions(zdotdir, PosixFilePermissions.fromString("rwx------"))
        }
        val zshenv = zdotdir.resolve(".zshenv")
        writeFileIfChanged(zshenv, POSIX_BOOTSTRAP_CONTENT, executable = false)
        return zdotdir
    }

    private fun ensurePosixBootstrap(): Path {
        val script = launchDir.resolve("bootstrap.sh")
        writeFileIfChanged(script, POSIX_BOOTSTRAP_CONTENT, executable = false)
        return script
    }

    private fun ensureFishBootstrap(): Path {
        val script = launchDir.resolve("bootstrap.fish")
        writeFileIfChanged(script, FISH_BOOTSTRAP_CONTENT, executable = false)
        return script
    }

    private fun ensurePowerShellBootstrap(): Path {
        val script = launchDir.resolve("bootstrap.ps1")
        writeFileIfChanged(script, POWERSHELL_BOOTSTRAP_CONTENT, executable = false)
        return script
    }

    private fun writePosixExecScript(
        bridgeCommand: List<String>,
        restoreEnvVar: String? = null,
        restoreEnvValue: String? = null
    ): Path {
        val script = launchDir.resolve("$EXEC_SCRIPT_PREFIX${UUID.randomUUID()}.sh")
        val content = buildString {
            appendLine("#!/bin/sh")
            appendLine("rm -f \"\$0\"")
            if (restoreEnvVar != null) {
                if (restoreEnvValue != null) {
                    append("export ").append(restoreEnvVar).append('=').appendLine(quotePosix(restoreEnvValue))
                } else {
                    append("unset ").appendLine(restoreEnvVar)
                }
            }
            append("exec ")
            appendLine(bridgeCommand.joinToString(" ") { quotePosix(it) })
        }
        Files.writeString(script, content, StandardCharsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    private fun writePowerShellExecScript(bridgeCommand: List<String>): Path {
        val script = launchDir.resolve("$EXEC_SCRIPT_PREFIX${UUID.randomUUID()}.ps1")
        val exe = quotePowerShell(bridgeCommand.first())
        val args = bridgeCommand.drop(1).joinToString(" ") { quotePowerShell(it) }
        val content = buildString {
            appendLine("Remove-Item -LiteralPath \$PSCommandPath -Force -ErrorAction SilentlyContinue")
            append("& ").append(exe)
            if (args.isNotEmpty()) {
                append(' ').append(args)
            }
            appendLine()
            appendLine("exit \$LASTEXITCODE")
        }
        Files.writeString(script, content, StandardCharsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rw-------"))
        }
        return script
    }

    private fun writeFileIfChanged(path: Path, content: String, executable: Boolean) {
        val existing = runCatching {
            if (Files.isRegularFile(path)) Files.readString(path, StandardCharsets.UTF_8) else null
        }.getOrNull()
        if (existing != content) {
            Files.writeString(path, content, StandardCharsets.UTF_8)
            val perms = if (executable) "rwx------" else "rw-------"
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms))
            }
        }
    }

    private fun cleanupStaleExecScripts() {
        val cutoff = Instant.now().minusSeconds(STALE_SCRIPT_AGE_SECONDS)
        runCatching {
            Files.list(launchDir).use { stream ->
                stream.filter { file ->
                    val name = file.fileName?.toString().orEmpty()
                    name.startsWith(EXEC_SCRIPT_PREFIX) &&
                        runCatching { Files.getLastModifiedTime(file).toInstant().isBefore(cutoff) }.getOrDefault(false)
                }.forEach { file ->
                    runCatching { Files.deleteIfExists(file) }
                }
            }
        }
    }

    companion object {
        const val ENV_EXEC_FILE = "IJ_REX_EXEC_FILE"
        private const val EXEC_SCRIPT_PREFIX = "ij-rex-exec-"
        private const val STALE_SCRIPT_AGE_SECONDS = 3600L

        private val POSIX_BOOTSTRAP_CONTENT = """
            if [ -n "${'$'}{IJ_REX_EXEC_FILE:-}" ] && [ -r "${'$'}IJ_REX_EXEC_FILE" ]; then
              _ij_rex_exec="${'$'}IJ_REX_EXEC_FILE"
              unset IJ_REX_EXEC_FILE
              exec /bin/sh "${'$'}_ij_rex_exec"
            fi
        """.trimIndent() + "\n"

        private val FISH_BOOTSTRAP_CONTENT = """
            if set -q IJ_REX_EXEC_FILE; and test -r "${'$'}IJ_REX_EXEC_FILE"
              set -l _ij_rex_exec "${'$'}IJ_REX_EXEC_FILE"
              set -e IJ_REX_EXEC_FILE
              exec /bin/sh "${'$'}_ij_rex_exec"
            end
        """.trimIndent() + "\n"

        private val POWERSHELL_BOOTSTRAP_CONTENT = """
            if (${'$'}env:IJ_REX_EXEC_FILE -and (Test-Path -LiteralPath ${'$'}env:IJ_REX_EXEC_FILE)) {
              ${'$'}_ij_rex_exec = ${'$'}env:IJ_REX_EXEC_FILE
              Remove-Item Env:IJ_REX_EXEC_FILE -ErrorAction SilentlyContinue
              & ${'$'}_ij_rex_exec
              exit ${'$'}LASTEXITCODE
            }
        """.trimIndent() + "\n"

        fun defaultLaunchDir(): Path =
            Path.of(System.getProperty("java.io.tmpdir"), "ij-rex-launch")

        internal fun quotePosix(arg: String): String =
            "'" + arg.replace("'", "'\\''") + "'"

        internal fun quotePowerShell(arg: String): String =
            "'" + arg.replace("'", "''") + "'"
    }
}
