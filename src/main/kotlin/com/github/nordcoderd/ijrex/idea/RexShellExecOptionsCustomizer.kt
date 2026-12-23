package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.protocol.RexSocketLocator
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.platform.eel.provider.LocalEelDescriptor
import com.intellij.platform.eel.provider.asNioPath
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptions
import org.jetbrains.plugins.terminal.startup.ShellExecOptionsCustomizer
import java.nio.file.Path

class RexShellExecOptionsCustomizer(
    private val isEnabled: () -> Boolean,
    private val resolveSocket: () -> Path,
    private val isSocketReachable: (Path) -> Boolean,
    private val sessionPrefix: () -> String,
    private val javaExecutableProvider: () -> String,
    private val classpathProvider: () -> String,
    private val existingTabTitlesProvider: (Project?) -> Collection<String> = { project ->
        readExistingTerminalTabTitles(project)
    },
    private val parentEnvProvider: () -> Map<String, String> = { System.getenv() },
    private val windowBinder: (Project?, Path, String, String, RexLaunchOptions) -> RexWindowBinding? =
        { project, socket, cwd, label, launch ->
            project?.let {
                RexProjectSessionService.getInstance(it).claimOrCreateWindow(socket, cwd, label, launch)
            }
        },
    private val launcher: RexShellExecLauncher = RexShellExecLauncher()
) : ShellExecOptionsCustomizer {

    @Suppress("unused")
    constructor() : this(
        isEnabled = { RexSettings.getInstance().enabled },
        resolveSocket = { RexSocketLocator.resolveSocketPath(RexSettings.getInstance().customSocketPath) },
        isSocketReachable = { RexSocketLocator.isSocketReachable(it) },
        sessionPrefix = { RexSettings.getInstance().sessionPrefix },
        javaExecutableProvider = { RexBridgeCommandBuilder.resolveRuntimeJavaExecutable() },
        classpathProvider = { RexBridgeCommandBuilder.resolveRuntimeClasspath() }
    )

    override fun customizeExecOptions(project: Project, shellExecOptions: MutableShellExecOptions) {
        applyCustomization(
            projectName = project.name,
            options = shellExecOptions,
            projectBasePath = project.basePath,
            existingTitles = existingTabTitlesProvider(project),
            project = project
        )
    }

    internal fun applyCustomization(
        projectName: String,
        options: MutableShellExecOptions,
        projectBasePath: String? = null,
        existingTitles: Collection<String> = emptyList(),
        project: Project? = null
    ): Boolean {
        if (!isEnabled()) return false
        if (options.eelDescriptor != LocalEelDescriptor) return false

        val originalCommand = options.execCommand.command
        if (RexBridgeCommandBuilder.isBridgeCommand(originalCommand)) return false

        val socketPath = resolveSocket()
        if (!isSocketReachable(socketPath)) return false

        val explicitCommand = RexBridgeCommandBuilder.extractExplicitCommand(originalCommand)
        val interceptKind = launcher.determineInterceptKind(options, explicitCommand) ?: return false

        val workingDir = runCatching { options.workingDirectory.asNioPath().toString() }
            .getOrElse { options.workingDirectory.toString() }
        val sessionLabel = RexSessionNameFormatter.formatSessionLabel(sessionPrefix(), projectBasePath, projectName)
        val explicitTabTitle = options.envs[ENV_EXPLICIT_TAB_TITLE]?.trim()?.takeIf { it.isNotEmpty() }
        val tabTitle = if (explicitTabTitle != null) {
            RexTabTitleResolver.deduplicateTitle(explicitTabTitle, existingTitles)
        } else {
            RexTabTitleResolver.nextTabTitle(existingTitles, workingDir, projectBasePath)
        }
        // Avoid sending both options.shell and options.command when an explicit argv command is already being run
        val explicitShell = if (explicitCommand == null) {
            options.envs[ENV_EXPLICIT_SHELL]?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val ideaZshDir = options.envs["JETBRAINS_INTELLIJ_ZSH_DIR"]
        val originalZdotdir = if (ideaZshDir != null && options.envs["ZDOTDIR"] == "$ideaZshDir/zdotdir") {
            // Rex launches its own shell without IntelliJ's startup scripts.
            val orig = options.envs["JETBRAINS_INTELLIJ_ORIGINAL_ZDOTDIR"]?.takeIf(String::isNotEmpty)
            options.setEnvironmentVariable("ZDOTDIR", orig)
            orig
        } else {
            options.envs["ZDOTDIR"]?.takeIf(String::isNotEmpty)
        }
        val forwardedEnv = extractForwardedEnv(options.envs, parentEnvProvider())
        val launch = RexLaunchOptions(
            command = explicitCommand,
            shell = explicitShell,
            env = forwardedEnv
        )
        val pidFile = RexBridgeCommandBuilder.createTempPidFile()

        val binding = windowBinder(project, socketPath, workingDir, tabTitle, launch)
        val effectiveTitle: String
        val bridgeCommand: List<String>

        if (binding != null) {
            effectiveTitle = binding.label.ifBlank { tabTitle }
            bridgeCommand = RexBridgeCommandBuilder.buildAttachCommand(
                javaExecutable = javaExecutableProvider(),
                classpath = classpathProvider(),
                socketPath = socketPath,
                sessionId = binding.sessionId,
                blockId = binding.blockId,
                pidFile = pidFile
            )
            options.setEnvironmentVariable(RexProjectSessionService.ENV_WINDOW_ID, binding.windowId)
        } else {
            effectiveTitle = tabTitle
            bridgeCommand = RexBridgeCommandBuilder.buildNewTabCommand(
                javaExecutable = javaExecutableProvider(),
                classpath = classpathProvider(),
                socketPath = socketPath,
                sessionLabel = sessionLabel,
                workingDirectory = workingDir,
                windowLabel = tabTitle,
                explicitCommand = launch.command,
                pidFile = pidFile,
                shell = launch.shell
            )
            if (forwardedEnv.isNotEmpty()) {
                options.setEnvironmentVariable(ENV_FORWARD_ENV_KEYS, forwardedEnv.keys.joinToString(","))
            }
        }

        launcher.installLaunch(
            kind = interceptKind,
            options = options,
            bridgeCommand = bridgeCommand,
            originalZdotdir = originalZdotdir
        )
        options.setEnvironmentVariable("IJ_REX_BRIDGE", "1")
        options.setEnvironmentVariable(ENV_PID_FILE, pidFile.toString())
        options.setEnvironmentVariable(RexTabTitleResolver.ENV_TAB_TITLE, effectiveTitle)
        return true
    }

    companion object {
        const val ENV_EXPLICIT_SHELL = "IJ_REX_EXPLICIT_SHELL"
        const val ENV_EXPLICIT_TAB_TITLE = "IJ_REX_EXPLICIT_TAB_TITLE"
        const val ENV_FORWARD_ENV_KEYS = "IJ_REX_FORWARD_ENV_KEYS"
        const val ENV_PID_FILE = "IJ_REX_PID_FILE"

        private val EXCLUDED_ENV_EXACT = setOf(
            "TERM",
            "TERMINAL_EMULATOR",
            "SHELL",
            "PWD",
            "OLDPWD",
            "SHLVL",
            "_",
            "COLORTERM",
            "INTELLIJ_ENVIRONMENT_READER"
        )

        private val EXCLUDED_ENV_PREFIXES = listOf(
            "IJ_REX_",
            "REX_",
            "TERM_",
            "LC_TERMINAL",
            "FIG_",
            "JEDITERM_",
            "JETBRAINS_INTELLIJ_"
        )

        private val SECRET_KEY_TOKENS = listOf(
            "SECRET",
            "TOKEN",
            "PASSWORD",
            "PASSWD",
            "API_KEY",
            "APIKEY",
            "PRIVATE_KEY",
            "ACCESS_KEY",
            "CREDENTIAL",
            "COOKIE",
            "AUTH"
        )

        internal fun extractForwardedEnv(
            optionsEnv: Map<String, String>,
            parentEnv: Map<String, String>
        ): Map<String, String> = buildMap {
            for ((key, value) in optionsEnv) {
                if (key.isBlank()) continue
                if (key in EXCLUDED_ENV_EXACT) continue
                if (EXCLUDED_ENV_PREFIXES.any { key.startsWith(it) }) continue
                if (isSensitiveEnvKey(key)) continue
                if (parentEnv[key] == value) continue
                put(key, value)
            }
        }

        private fun isSensitiveEnvKey(key: String): Boolean {
            val upper = key.uppercase()
            return SECRET_KEY_TOKENS.any { upper.contains(it) }
        }

        private fun readExistingTerminalTabTitles(project: Project?): Collection<String> {
            if (project == null || project.isDisposed) return emptyList()
            val tw = ToolWindowManager.getInstance(project).getToolWindow("Terminal") ?: return emptyList()
            return tw.contentManagerIfCreated
                ?.contents
                ?.mapNotNull { it.displayName?.takeIf(String::isNotBlank) }
                ?: emptyList()
        }
    }
}
