package com.github.nordcoderd.ijrex.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path

class RexSocketLocatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `explicit override path takes priority over env and defaults`() {
        val resolved = RexSocketLocator.resolveSocketPath(
            overridePath = "/custom/rex.sock",
            env = mapOf("REX_SERVER" to "unix:///env/rex.sock"),
            osName = "Mac OS X",
            userHome = Path.of("/Users/alice")
        )
        assertEquals(Path.of("/custom/rex.sock"), resolved)
    }

    @Test
    fun `REX_SERVER env var supports unix scheme and raw path`() {
        val withScheme = RexSocketLocator.resolveSocketPath(
            overridePath = "",
            env = mapOf("REX_SERVER" to "unix:///tmp/custom-rex.sock"),
            osName = "Mac OS X",
            userHome = Path.of("/Users/alice")
        )
        assertEquals(Path.of("/tmp/custom-rex.sock"), withScheme)

        val rawPath = RexSocketLocator.resolveSocketPath(
            overridePath = null,
            env = mapOf("REX_SERVER" to "/var/run/rex.sock"),
            osName = "Linux",
            userHome = Path.of("/home/alice")
        )
        assertEquals(Path.of("/var/run/rex.sock"), rawPath)
    }

    @Test
    fun `decodes percent-encoded spaces in REX_SERVER unix URI`() {
        val resolved = RexSocketLocator.resolveSocketPath(
            overridePath = null,
            env = mapOf("REX_SERVER" to "unix:///Users/alice/Library/Application%20Support/rex/server.sock"),
            osName = "Mac OS X",
            userHome = Path.of("/Users/alice")
        )
        assertEquals(
            Path.of("/Users/alice/Library/Application Support/rex/server.sock"),
            resolved
        )
    }

    @Test
    fun `handles unencoded spaces in unix URI override`() {
        val resolved = RexSocketLocator.resolveSocketPath(
            overridePath = "unix:///Users/alice/Library/Application Support/rex/server.sock",
            env = emptyMap(),
            osName = "Mac OS X",
            userHome = Path.of("/Users/alice")
        )
        assertEquals(
            Path.of("/Users/alice/Library/Application Support/rex/server.sock"),
            resolved
        )
    }

    @Test
    fun `resolves macOS default socket path`() {
        val resolved = RexSocketLocator.resolveSocketPath(
            overridePath = null,
            env = emptyMap(),
            osName = "Mac OS X",
            userHome = Path.of("/Users/alice")
        )
        assertEquals(
            Path.of("/Users/alice/Library/Application Support/rex/server.sock"),
            resolved
        )
    }

    @Test
    fun `resolves Linux default socket path from XDG_RUNTIME_DIR`() {
        val resolved = RexSocketLocator.resolveSocketPath(
            overridePath = null,
            env = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000"),
            osName = "Linux",
            userHome = Path.of("/home/alice")
        )
        assertEquals(Path.of("/run/user/1000/rex/server.sock"), resolved)
    }

    @Test
    fun `isSocketReachable detects live unix domain socket and rejects missing file`() {
        val missing = tempFolder.root.toPath().resolve("missing.sock")
        assertFalse(RexSocketLocator.isSocketReachable(missing))

        val liveSock = tempFolder.root.toPath().resolve("live.sock")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(liveSock))
            assertTrue(RexSocketLocator.isSocketReachable(liveSock))
        }
    }
}
