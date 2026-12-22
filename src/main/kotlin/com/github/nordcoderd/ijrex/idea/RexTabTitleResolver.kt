package com.github.nordcoderd.ijrex.idea

import com.intellij.terminal.TerminalTitle
import java.nio.file.Path

object RexTabTitleResolver {

    const val ENV_TAB_TITLE = "IJ_REX_TAB_TITLE"
    const val DEFAULT_BASE_TITLE = "Rex"

    fun nextTabTitle(
        existingTitles: Collection<String>,
        workingDirectory: String?,
        projectBasePath: String?
    ): String {
        val baseTitle = baseTitleForDirectory(workingDirectory, projectBasePath)
        return deduplicateTitle(baseTitle, existingTitles)
    }

    fun deduplicateTitle(baseTitle: String, existingTitles: Collection<String>): String {
        val used = existingTitles.map { it.trim() }.toSet()
        if (baseTitle !in used) return baseTitle
        var index = 2
        while ("$baseTitle #$index" in used) {
            index++
        }
        return "$baseTitle #$index"
    }

    fun resolveTitleFromLaunch(
        command: List<String>,
        env: Map<String, String>,
        existingTitles: Collection<String>
    ): String? {
        val isRex = RexBridgeCommandBuilder.isBridgeCommand(command) || env["IJ_REX_BRIDGE"] == "1"
        if (!isRex) return null

        val explicitTitle = env[ENV_TAB_TITLE]?.trim()?.takeIf { it.isNotEmpty() }
            ?: RexBridgeCommandBuilder.extractFlagValue(command, "--window-label")?.trim()?.takeIf { it.isNotEmpty() }

        return if (explicitTitle != null) {
            deduplicateTitle(explicitTitle, existingTitles)
        } else {
            deduplicateTitle(DEFAULT_BASE_TITLE, existingTitles)
        }
    }

    fun applyToTerminalTitle(title: TerminalTitle, rexTitle: String): Boolean {
        if (!title.userDefinedTitle.isNullOrBlank()) return false
        title.change {
            defaultTitle = rexTitle
            tag = null
        }
        return true
    }

    fun applyServerTitle(title: TerminalTitle, rexTitle: String) {
        title.change {
            userDefinedTitle = null
            defaultTitle = rexTitle
            tag = null
        }
    }

    private fun baseTitleForDirectory(workingDirectory: String?, projectBasePath: String?): String {
        if (workingDirectory.isNullOrBlank() || projectBasePath.isNullOrBlank()) {
            return DEFAULT_BASE_TITLE
        }
        val wdPath = runCatching { Path.of(workingDirectory).normalize() }.getOrNull() ?: return DEFAULT_BASE_TITLE
        val basePath = runCatching { Path.of(projectBasePath).normalize() }.getOrNull() ?: return DEFAULT_BASE_TITLE
        if (wdPath == basePath) return DEFAULT_BASE_TITLE
        val dirName = wdPath.fileName?.toString()?.takeIf { it.isNotBlank() } ?: return DEFAULT_BASE_TITLE
        return "$DEFAULT_BASE_TITLE: $dirName"
    }
}
