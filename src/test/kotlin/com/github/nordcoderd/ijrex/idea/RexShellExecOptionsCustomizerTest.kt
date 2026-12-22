package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.bridge.RexPtyBridgeMain
import com.intellij.platform.eel.path.EelPath
import com.intellij.platform.eel.provider.LocalEelDescriptor
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptions
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptionsImpl
import org.jetbrains.plugins.terminal.startup.ShellExecCommandImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class RexShellExecOptionsCustomizerTest {

    @Test
    fun `rewrites default shell command to Rex bridge when enabled and server reachable`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/Users/dev/IdeaProjects/ij-rex")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "ij" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, _, _ -> null }
        )

        val rewritten = customizer.applyCustomization(
            projectName = "ij-rex",
            options = options,
            projectBasePath = "/Users/dev/IdeaProjects/ij-rex",
            existingTitles = listOf("Rex")
        )

        assertTrue(rewritten)
        assertTrue(RexBridgeCommandBuilder.isBridgeCommand(options.execCommand.command))
        assertEquals(
            "ij:ideaprojects:ij-rex",
            options.execCommand.command[options.execCommand.command.indexOf("--session") + 1]
        )
        assertEquals(
            "/Users/dev/IdeaProjects/ij-rex",
            options.execCommand.command[options.execCommand.command.indexOf("--cwd") + 1]
        )
        assertEquals("Rex #2", options.execCommand.command[options.execCommand.command.indexOf("--window-label") + 1])
        assertEquals("1", options.envs["IJ_REX_BRIDGE"])
        assertEquals("Rex #2", options.envs[RexTabTitleResolver.ENV_TAB_TITLE])
    }

    @Test
    fun `binds restored existing Rex window with replayVt enabled and sets window ID env`() {
        val options = createExecOptions(
            initialCommand = listOf("/bin/zsh", "-l"),
            workingDir = "/Users/dev/IdeaProjects/ij-rex",
            envs = mutableMapOf(
                "ZDOTDIR" to "/idea/shell-integrations/zsh/zdotdir",
                "JETBRAINS_INTELLIJ_ZSH_DIR" to "/idea/shell-integrations/zsh"
            )
        )
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "ij" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, _, launch ->
                assertTrue("IntelliJ's ZDOTDIR must not turn a plain shell into a custom launch", launch.isDefaultInteractiveShell)
                RexWindowBinding(
                    sessionId = "session:s1",
                    windowId = "window:w1",
                    blockId = "block:b1",
                    label = "Backend Logs",
                    isRestoredExisting = true
                )
            }
        )

        val rewritten = customizer.applyCustomization(
            projectName = "ij-rex",
            options = options,
            projectBasePath = "/Users/dev/IdeaProjects/ij-rex"
        )

        assertTrue(rewritten)
        val cmd = options.execCommand.command
        assertEquals("session:s1", cmd[cmd.indexOf("--session-id") + 1])
        assertEquals("block:b1", cmd[cmd.indexOf("--block-id") + 1])
        assertFalse(cmd.contains("--no-replay-vt"))
        assertEquals("window:w1", options.envs[RexProjectSessionService.ENV_WINDOW_ID])
        assertEquals("Backend Logs", options.envs[RexTabTitleResolver.ENV_TAB_TITLE])
        assertFalse(options.envs.containsKey("ZDOTDIR"))
    }

    @Test
    fun `binds brand-new Rex window with replayVt enabled so initial shell prompt is never lost`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/Users/dev/IdeaProjects/ij-rex")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "ij" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, _, _ ->
                RexWindowBinding(
                    sessionId = "session:new-s",
                    windowId = "window:new-w",
                    blockId = "block:new-b",
                    label = "Rex",
                    isRestoredExisting = false
                )
            }
        )

        val rewritten = customizer.applyCustomization(
            projectName = "ij-rex",
            options = options,
            projectBasePath = "/Users/dev/IdeaProjects/ij-rex"
        )

        assertTrue(rewritten)
        val cmd = options.execCommand.command
        assertEquals("session:new-s", cmd[cmd.indexOf("--session-id") + 1])
        assertEquals("block:new-b", cmd[cmd.indexOf("--block-id") + 1])
        assertFalse("Brand-new Rex windows must still replay VT so early shell prompts in GHOSTSNP are rendered", cmd.contains("--no-replay-vt"))
        assertEquals("window:new-w", options.envs[RexProjectSessionService.ENV_WINDOW_ID])
        assertEquals("Rex", options.envs[RexTabTitleResolver.ENV_TAB_TITLE])
    }

    @Test
    fun `falls back without modifying command when disabled`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/tmp")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { false },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "idea" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization("ij-rex", options)

        assertFalse(rewritten)
        assertEquals(listOf("/bin/zsh", "-l"), options.execCommand.command)
    }

    @Test
    fun `falls back without modifying command when Rex server socket is unreachable`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/tmp")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/missing.sock") },
            isSocketReachable = { false },
            sessionPrefix = { "idea" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization("ij-rex", options)

        assertFalse(rewritten)
        assertEquals(listOf("/bin/zsh", "-l"), options.execCommand.command)
    }

    @Test
    fun `does not double-wrap command that is already invoking RexPtyBridgeMain`() {
        val attachCmd = RexBridgeCommandBuilder.buildAttachCommand(
            javaExecutable = "/jbr/bin/java",
            classpath = "/plugin/ij-rex.jar",
            socketPath = Path.of("/tmp/rex.sock"),
            sessionId = "session:1",
            blockId = "block:1"
        )
        val options = createExecOptions(attachCmd, "/tmp")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "idea" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization("ij-rex", options)

        assertFalse(rewritten)
        assertEquals(attachCmd, options.execCommand.command)
        assertEquals(1, options.execCommand.command.count { it == RexPtyBridgeMain::class.java.name })
    }

    @Test
    fun `forwards explicit non-shell commands through Rex bridge`() {
        val options = createExecOptions(listOf("./gradlew", "test"), "/Users/dev/ij-rex")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "idea" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization("ij-rex", options)

        assertTrue(rewritten)
        val sep = options.execCommand.command.indexOf("--")
        assertTrue(sep > 0)
        assertEquals(listOf("./gradlew", "test"), options.execCommand.command.subList(sep + 1, options.execCommand.command.size))
    }

    @Test
    fun `forwards explicit shell marker, tab title, and filtered non-secret env vars without leaking parent or terminal internals`() {
        val options = createExecOptions(
            initialCommand = listOf("/opt/homebrew/bin/fish"),
            workingDir = "/Users/dev/ij-rex",
            envs = mutableMapOf(
                RexShellExecOptionsCustomizer.ENV_EXPLICIT_SHELL to "/opt/homebrew/bin/fish",
                RexShellExecOptionsCustomizer.ENV_EXPLICIT_TAB_TITLE to "fish",
                "VIRTUAL_ENV" to "/Users/dev/ij-rex/.venv",
                "CUSTOM_FLAG" to "enabled",
                "INHERITED_VAR" to "same-as-parent",
                "OPENAI_API_KEY" to "sk-secret",
                "GITHUB_TOKEN" to "ghp-secret",
                "TERM" to "xterm-256color",
                "TERMINAL_EMULATOR" to "JetBrains-JediTerm",
                "REX_BLOCK" to "block:ambient",
                "IJ_REX_BRIDGE" to "1"
            )
        )
        var capturedLabel = ""
        var capturedLaunch: RexLaunchOptions? = null
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "ij" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            parentEnvProvider = { mapOf("INHERITED_VAR" to "same-as-parent", "CUSTOM_FLAG" to "old") },
            windowBinder = { _, _, _, label, launch ->
                capturedLabel = label
                capturedLaunch = launch
                RexWindowBinding("session:s1", "window:w1", "block:b1", label, isRestoredExisting = false)
            }
        )

        assertTrue(customizer.applyCustomization("ij-rex", options, existingTitles = listOf("fish")))
        assertEquals("fish #2", capturedLabel)
        assertEquals("/opt/homebrew/bin/fish", capturedLaunch?.shell)
        assertEquals(null, capturedLaunch?.command)
        assertEquals(
            mapOf("VIRTUAL_ENV" to "/Users/dev/ij-rex/.venv", "CUSTOM_FLAG" to "enabled"),
            capturedLaunch?.env
        )
    }

    @Test
    fun `does not set both shell and command when explicit command runs through a shell flag`() {
        val options = createExecOptions(
            initialCommand = listOf("/bin/bash", "-c", "echo hi"),
            workingDir = "/tmp",
            envs = mutableMapOf(RexShellExecOptionsCustomizer.ENV_EXPLICIT_SHELL to "/bin/bash")
        )
        var capturedLaunch: RexLaunchOptions? = null
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "ij" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, label, launch ->
                capturedLaunch = launch
                RexWindowBinding("session:s1", "window:w1", "block:b1", label, isRestoredExisting = false)
            }
        )

        assertTrue(customizer.applyCustomization("ij-rex", options))
        assertEquals(null, capturedLaunch?.shell)
        assertEquals(listOf("/bin/bash", "-c", "echo hi"), capturedLaunch?.command)
    }

    @Test
    fun `passes shell and restores the original ZDOTDIR for the fallback new tab`() {
        val options = createExecOptions(
            initialCommand = listOf("/bin/zsh", "-l"),
            workingDir = "/tmp",
            envs = mutableMapOf(
                RexShellExecOptionsCustomizer.ENV_EXPLICIT_SHELL to "/bin/zsh",
                "VIRTUAL_ENV" to "/tmp/.venv",
                "ZDOTDIR" to "/idea/shell-integrations/zsh/zdotdir",
                "JETBRAINS_INTELLIJ_ZSH_DIR" to "/idea/shell-integrations/zsh",
                "JETBRAINS_INTELLIJ_ORIGINAL_ZDOTDIR" to "/Users/dev/.config/zsh"
            )
        )
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            sessionPrefix = { "ij" },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            parentEnvProvider = { emptyMap() },
            windowBinder = { _, _, _, _, _ -> null }
        )

        assertTrue(customizer.applyCustomization("ij-rex", options))
        val cmd = options.execCommand.command
        assertEquals("/bin/zsh", cmd[cmd.indexOf("--shell") + 1])
        assertEquals("/Users/dev/.config/zsh", options.envs["ZDOTDIR"])
        assertEquals("VIRTUAL_ENV,ZDOTDIR", options.envs[RexShellExecOptionsCustomizer.ENV_FORWARD_ENV_KEYS])
    }

    private fun createExecOptions(
        initialCommand: List<String>,
        workingDir: String,
        envs: MutableMap<String, String> = mutableMapOf()
    ): MutableShellExecOptions =
        MutableShellExecOptionsImpl(
            ShellExecCommandImpl(initialCommand),
            EelPath.parse(workingDir, LocalEelDescriptor),
            envs,
            false,
            RexShellExecOptionsCustomizer::class.java
        )
}
