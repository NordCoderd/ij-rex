package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.bridge.RexPtyBridgeMain
import com.intellij.platform.eel.path.EelPath
import com.intellij.platform.eel.provider.LocalEelDescriptor
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptions
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptionsImpl
import org.jetbrains.plugins.terminal.startup.ShellExecCommandImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class RexShellExecOptionsCustomizerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `failed binding leaves the local shell intact so the watcher cannot duplicate an untracked bridge`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/tmp", mutableMapOf(
            "ZDOTDIR" to "/idea/zsh/zdotdir", "JETBRAINS_INTELLIJ_ZSH_DIR" to "/idea/zsh"
        ))
        val originalEnv = options.envs.toMap()
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, _, _ -> null },
            launcher = RexShellExecLauncher(tempDir.newFolder().toPath())
        )
        assertFalse(customizer.applyCustomization(options))
        assertEquals(originalEnv, options.envs)
    }

    @Test
    fun `intercepts default zsh startup via ZDOTDIR when enabled and server reachable`() {
        val launchDir = tempDir.newFolder("launch").toPath()
        val options = createExecOptions(
            initialCommand = listOf("/bin/zsh", "-l"),
            workingDir = "/Users/dev/IdeaProjects/ij-rex"
        )
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, label, _ ->
                RexWindowBinding("session:s1", "window:w1", "block:b1", label, false)
            },
            launcher = RexShellExecLauncher(launchDir)
        )

        val rewritten = customizer.applyCustomization(
            options = options,
            projectBasePath = "/Users/dev/IdeaProjects/ij-rex",
            existingTitles = listOf("Rex")
        )

        assertTrue(rewritten)
        assertEquals("1", options.envs["IJ_REX_BRIDGE"])
        assertEquals("Rex #2", options.envs[RexTabTitleResolver.ENV_TAB_TITLE])
        assertNotNull(options.envs[RexShellExecOptionsCustomizer.ENV_PID_FILE])
        assertEquals(launchDir.resolve("zdotdir").toString(), options.envs["ZDOTDIR"])
        assertTrue(Files.isRegularFile(launchDir.resolve("zdotdir/.zshenv")))

        val execScript = Path.of(options.envs[RexShellExecLauncher.ENV_EXEC_FILE]!!)
        val scriptText = Files.readString(execScript)
        assertTrue(scriptText.contains(RexPtyBridgeMain::class.java.name))
        assertTrue(scriptText.contains("'--session-id' 'session:s1'"))
        assertTrue(scriptText.contains("'--block-id' 'block:b1'"))
        assertTrue(scriptText.contains("unset ZDOTDIR"))
    }

    @Test
    fun `binds restored existing Rex window with replayVt enabled and sets window ID env`() {
        val launchDir = tempDir.newFolder("launch").toPath()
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
            },
            launcher = RexShellExecLauncher(launchDir)
        )

        val rewritten = customizer.applyCustomization(
            options = options,
            projectBasePath = "/Users/dev/IdeaProjects/ij-rex"
        )

        assertTrue(rewritten)
        val scriptText = Files.readString(Path.of(options.envs[RexShellExecLauncher.ENV_EXEC_FILE]!!))
        assertTrue(scriptText.contains("'--session-id' 'session:s1'"))
        assertTrue(scriptText.contains("'--block-id' 'block:b1'"))
        assertFalse(scriptText.contains("--no-replay-vt"))
        assertEquals("window:w1", options.envs[RexProjectSessionService.ENV_WINDOW_ID])
        assertEquals("Backend Logs", options.envs[RexTabTitleResolver.ENV_TAB_TITLE])
        assertTrue(scriptText.contains("unset ZDOTDIR"))
    }

    @Test
    fun `binds brand-new Rex window with replayVt enabled so initial shell prompt is never lost`() {
        val launchDir = tempDir.newFolder("launch").toPath()
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/Users/dev/IdeaProjects/ij-rex")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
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
            },
            launcher = RexShellExecLauncher(launchDir)
        )

        val rewritten = customizer.applyCustomization(
            options = options,
            projectBasePath = "/Users/dev/IdeaProjects/ij-rex"
        )

        assertTrue(rewritten)
        val scriptText = Files.readString(Path.of(options.envs[RexShellExecLauncher.ENV_EXEC_FILE]!!))
        assertTrue(scriptText.contains("'--session-id' 'session:new-s'"))
        assertTrue(scriptText.contains("'--block-id' 'block:new-b'"))
        assertFalse("Brand-new Rex windows must still replay VT so early shell prompts in GHOSTSNP are rendered", scriptText.contains("--no-replay-vt"))
        assertEquals("window:new-w", options.envs[RexProjectSessionService.ENV_WINDOW_ID])
        assertEquals("Rex", options.envs[RexTabTitleResolver.ENV_TAB_TITLE])
    }

    @Test
    fun `falls back without modifying options when disabled`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/tmp")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { false },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization(options)

        assertFalse(rewritten)
        assertNull(options.envs["IJ_REX_BRIDGE"])
    }

    @Test
    fun `falls back without modifying options when Rex server socket is unreachable`() {
        val options = createExecOptions(listOf("/bin/zsh", "-l"), "/tmp")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/missing.sock") },
            isSocketReachable = { false },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization(options)

        assertFalse(rewritten)
        assertNull(options.envs["IJ_REX_BRIDGE"])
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
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" }
        )

        val rewritten = customizer.applyCustomization(options)

        assertFalse(rewritten)
        assertNull(options.envs[RexShellExecLauncher.ENV_EXEC_FILE])
    }

    @Test
    fun `skips arbitrary non-shell executable without creating orphan Rex window`() {
        var binderCalled = false
        val options = createExecOptions(listOf("./gradlew", "test"), "/Users/dev/ij-rex")
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, _, _ ->
                binderCalled = true
                null
            }
        )

        val rewritten = customizer.applyCustomization(options)

        assertFalse(rewritten)
        assertFalse(binderCalled)
    }

    @Test
    fun `intercepts fish via shellIntegrationConfigurer and forwards filtered non-secret env vars`() {
        val launchDir = tempDir.newFolder("launch").toPath()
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
            ),
            shellIntegrationAvailable = true
        )
        var capturedLabel = ""
        var capturedLaunch: RexLaunchOptions? = null
        val customizer = RexShellExecOptionsCustomizer(
            isEnabled = { true },
            resolveSocket = { Path.of("/tmp/rex.sock") },
            isSocketReachable = { true },
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            parentEnvProvider = { mapOf("INHERITED_VAR" to "same-as-parent", "CUSTOM_FLAG" to "old") },
            windowBinder = { _, _, _, label, launch ->
                capturedLabel = label
                capturedLaunch = launch
                RexWindowBinding("session:s1", "window:w1", "block:b1", label, isRestoredExisting = false)
            },
            launcher = RexShellExecLauncher(launchDir)
        )

        assertTrue(customizer.applyCustomization(options, existingTitles = listOf("fish")))
        assertEquals("fish #2", capturedLabel)
        assertEquals("/opt/homebrew/bin/fish", capturedLaunch?.shell)
        assertEquals(null, capturedLaunch?.command)
        assertEquals(
            mapOf("VIRTUAL_ENV" to "/Users/dev/ij-rex/.venv", "CUSTOM_FLAG" to "enabled"),
            capturedLaunch?.env
        )
        assertEquals(launchDir.resolve("bootstrap.fish").toString(), options.envs["JEDITERM_SOURCE"])
    }

    @Test
    fun `intercepts bash -c via BASH_ENV and does not set both shell and command`() {
        val launchDir = tempDir.newFolder("launch").toPath()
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
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            windowBinder = { _, _, _, label, launch ->
                capturedLaunch = launch
                RexWindowBinding("session:s1", "window:w1", "block:b1", label, isRestoredExisting = false)
            },
            launcher = RexShellExecLauncher(launchDir)
        )

        assertTrue(customizer.applyCustomization(options))
        assertEquals(null, capturedLaunch?.shell)
        assertEquals(listOf("/bin/bash", "-c", "echo hi"), capturedLaunch?.command)
        assertEquals(launchDir.resolve("bootstrap.sh").toString(), options.envs["BASH_ENV"])
    }

    @Test
    fun `passes shell and restores the original ZDOTDIR inside exec script for a new tab`() {
        val launchDir = tempDir.newFolder("launch").toPath()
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
            javaExecutableProvider = { "/jbr/bin/java" },
            classpathProvider = { "/plugin/ij-rex.jar" },
            parentEnvProvider = { emptyMap() },
            windowBinder = { _, _, _, label, launch ->
                assertEquals("/bin/zsh", launch.shell)
                assertEquals(mapOf("VIRTUAL_ENV" to "/tmp/.venv", "ZDOTDIR" to "/Users/dev/.config/zsh"), launch.env)
                RexWindowBinding("session:s1", "window:w1", "block:b1", label, false)
            },
            launcher = RexShellExecLauncher(launchDir)
        )

        assertTrue(customizer.applyCustomization(options))
        val scriptText = Files.readString(Path.of(options.envs[RexShellExecLauncher.ENV_EXEC_FILE]!!))
        assertTrue(scriptText.contains("export ZDOTDIR='/Users/dev/.config/zsh'"))
        assertEquals(launchDir.resolve("zdotdir").toString(), options.envs["ZDOTDIR"])
    }

    private fun createExecOptions(
        initialCommand: List<String>,
        workingDir: String,
        envs: MutableMap<String, String> = mutableMapOf(),
        shellIntegrationAvailable: Boolean = false
    ): MutableShellExecOptions =
        MutableShellExecOptionsImpl(
            ShellExecCommandImpl(initialCommand),
            EelPath.parse(workingDir, LocalEelDescriptor),
            envs,
            shellIntegrationAvailable,
            RexShellExecOptionsCustomizer::class.java
        )
}
