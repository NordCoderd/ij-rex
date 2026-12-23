package com.github.nordcoderd.ijrex.idea

import com.intellij.platform.eel.path.EelPath
import com.intellij.platform.eel.provider.LocalEelDescriptor
import org.jetbrains.plugins.terminal.startup.MutableShellExecOptionsImpl
import org.jetbrains.plugins.terminal.startup.ShellExecCommandImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class RexShellExecLauncherTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `quotes POSIX arguments safely including single quotes and spaces`() {
        assertEquals("'hello world'", RexShellExecLauncher.quotePosix("hello world"))
        assertEquals("'it'\\''s ok'", RexShellExecLauncher.quotePosix("it's ok"))
    }

    @Test
    fun `zsh ZDOTDIR bootstrap execs target command and removes temporary exec script`() {
        val zshBin = Path.of("/bin/zsh")
        assumeTrue("Requires /bin/zsh on Unix", Files.isExecutable(zshBin))

        val launchDir = tempDir.newFolder("launch").toPath()
        val launcher = RexShellExecLauncher(launchDir)
        val envs = mutableMapOf<String, String>()
        val options = MutableShellExecOptionsImpl(
            ShellExecCommandImpl(listOf("/bin/zsh", "-l")),
            EelPath.parse("/tmp", LocalEelDescriptor),
            envs,
            false,
            RexShellExecOptionsCustomizer::class.java
        )

        val execScript = launcher.installLaunch(
            kind = RexShellInterceptKind.ZSH_ZDOTDIR,
            options = options,
            bridgeCommand = listOf("/bin/sh", "-c", "printf 'OK:%s:%s' \"\$1\" \"\${ZDOTDIR:-unset}\"", "_", "arg's value"),
            originalZdotdir = "/custom/zdotdir"
        )
        assertTrue(Files.isRegularFile(execScript))

        val pb = ProcessBuilder("/bin/zsh", "-c", "echo SHOULD_NOT_RUN")
        pb.environment().putAll(envs)
        val proc = pb.start()
        val stdout = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()

        assertEquals(0, exitCode)
        assertEquals("OK:arg's value:/custom/zdotdir", stdout)
        assertFalse("Exec script should self-delete upon launch", Files.exists(execScript))
    }
}
