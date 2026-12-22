package com.github.nordcoderd.ijrex.bridge

import java.nio.file.Path

data class RexBridgeArgs(
    val socketPath: Path?,
    val sessionLabel: String?,
    val cwd: String?,
    val windowLabel: String?,
    val attachSessionId: String?,
    val attachBlockId: String?,
    val command: List<String>?,
    val pidFile: Path? = null,
    val shell: String? = null
) {
    val isAttachMode: Boolean
        get() = attachSessionId != null && attachBlockId != null

    companion object {
        fun parse(args: Array<String>): RexBridgeArgs {
            var socketPath: Path? = null
            var sessionLabel: String? = null
            var cwd: String? = null
            var windowLabel: String? = null
            var attachSessionId: String? = null
            var attachBlockId: String? = null
            var command: List<String>? = null
            var pidFile: Path? = null
            var shell: String? = null

            var i = 0
            while (i < args.size) {
                when (val arg = args[i]) {
                    "--" -> {
                        command = args.slice((i + 1) until args.size).takeIf { it.isNotEmpty() }
                        break
                    }
                    "--socket" -> {
                        socketPath = Path.of(requireValue(args, i, arg))
                        i += 2
                    }
                    "--session" -> {
                        sessionLabel = requireValue(args, i, arg)
                        i += 2
                    }
                    "--cwd" -> {
                        cwd = requireValue(args, i, arg)
                        i += 2
                    }
                    "--window-label" -> {
                        windowLabel = requireValue(args, i, arg)
                        i += 2
                    }
                    "--session-id" -> {
                        attachSessionId = requireValue(args, i, arg)
                        i += 2
                    }
                    "--block-id" -> {
                        attachBlockId = requireValue(args, i, arg)
                        i += 2
                    }
                    "--pid-file" -> {
                        pidFile = Path.of(requireValue(args, i, arg))
                        i += 2
                    }
                    "--shell" -> {
                        shell = requireValue(args, i, arg)
                        i += 2
                    }
                    else -> throw IllegalArgumentException("Unknown argument: $arg")
                }
            }

            if ((attachSessionId == null) != (attachBlockId == null)) {
                throw IllegalArgumentException("--session-id and --block-id must be provided together")
            }

            return RexBridgeArgs(
                socketPath = socketPath,
                sessionLabel = sessionLabel,
                cwd = cwd,
                windowLabel = windowLabel,
                attachSessionId = attachSessionId,
                attachBlockId = attachBlockId,
                command = command,
                pidFile = pidFile,
                shell = shell
            )
        }

        private fun requireValue(args: Array<String>, index: Int, flag: String): String {
            if (index + 1 >= args.size) {
                throw IllegalArgumentException("Missing value for $flag")
            }
            return args[index + 1]
        }
    }
}
