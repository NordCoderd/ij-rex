package com.github.nordcoderd.ijrex.idea

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class RexLocalShellDetectorTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `discovers shells from SHELL env, etc shells, and bin dirs without duplicates`() {
        val bin = tempDir.newFolder("bin").toPath()
        val homebrew = tempDir.newFolder("homebrew").toPath()
        val zsh = bin.resolve("zsh")
        val bash = bin.resolve("bash")
        val fish = homebrew.resolve("fish")
        val missing = bin.resolve("nonexistent")

        val etcShells = tempDir.newFile("shells").toPath()
        Files.writeString(
            etcShells,
            """
            # List of acceptable shells
            $zsh
            $bash # inline comment
            $missing
            """.trimIndent()
        )

        val executables = setOf(zsh, bash, fish)
        val detected = RexLocalShellDetector.detectLocalShells(
            osName = "Mac OS X",
            env = mapOf("SHELL" to zsh.toString()),
            etcShellsPath = etcShells,
            unixBinDirs = listOf(bin.toString(), homebrew.toString()),
            isExecutableFile = { it in executables }
        )

        assertEquals(
            listOf(
                RexDetectedShell("zsh", zsh.toString()),
                RexDetectedShell("bash", bash.toString()),
                RexDetectedShell("fish", fish.toString())
            ),
            detected
        )
    }

    @Test
    fun `preserves distinct paths with the same shell basename`() {
        val bin = tempDir.newFolder("bin").toPath()
        val opt = tempDir.newFolder("opt").toPath()
        val sysZsh = bin.resolve("zsh")
        val brewZsh = opt.resolve("zsh")
        val executables = setOf(sysZsh, brewZsh)

        val detected = RexLocalShellDetector.detectLocalShells(
            osName = "Linux",
            env = emptyMap(),
            etcShellsPath = tempDir.root.toPath().resolve("missing-shells"),
            unixBinDirs = listOf(bin.toString(), opt.toString()),
            isExecutableFile = { it in executables }
        )

        assertEquals(2, detected.size)
        assertTrue(detected.all { it.name == "zsh" })
        assertEquals(listOf(sysZsh.toString(), brewZsh.toString()), detected.map { it.path })
    }
}
