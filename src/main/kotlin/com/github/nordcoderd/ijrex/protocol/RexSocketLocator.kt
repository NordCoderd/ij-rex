package com.github.nordcoderd.ijrex.protocol

import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path

object RexSocketLocator {

    fun resolveSocketPath(
        overridePath: String? = null,
        env: Map<String, String> = System.getenv(),
        osName: String = System.getProperty("os.name").orEmpty(),
        userHome: Path = Path.of(System.getProperty("user.home"))
    ): Path {
        overridePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return parseEndpointPath(it)
        }

        env["REX_SERVER"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return parseEndpointPath(it)
        }

        return if (osName.lowercase().contains("mac")) {
            userHome.resolve("Library/Application Support/rex/server.sock")
        } else {
            val runtimeDir = env["XDG_RUNTIME_DIR"]?.trim()?.takeIf { it.isNotEmpty() }
            if (runtimeDir != null) {
                Path.of(runtimeDir).resolve("rex/server.sock")
            } else {
                userHome.resolve(".local/state/rex/server.sock")
            }
        }
    }

    fun isSocketReachable(socketPath: Path): Boolean {
        if (!Files.exists(socketPath)) return false
        return try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(socketPath))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun parseEndpointPath(raw: String): Path {
        val stripped = when {
            raw.startsWith("unix://") -> {
                runCatching { URI.create(raw).path }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: raw.removePrefix("unix://")
            }
            raw.startsWith("unix:") -> raw.removePrefix("unix:")
            else -> raw
        }
        return Path.of(stripped)
    }
}
