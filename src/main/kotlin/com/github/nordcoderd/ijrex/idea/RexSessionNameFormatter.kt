package com.github.nordcoderd.ijrex.idea

import java.nio.file.Path

object RexSessionNameFormatter {

    private val NON_ALNUM = Regex("[^a-z0-9]+")

    fun formatSessionLabel(
        prefix: String,
        projectBasePath: String?,
        projectName: String
    ): String {
        val normalizedPrefix = normalizeSegment(prefix, fallback = "ij")
        val normalizedProject = normalizeSegment(projectName, fallback = "default")
        val parentFolder = projectBasePath
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Path.of(it).normalize().parent?.fileName?.toString() }.getOrNull() }
            ?.takeIf { it.isNotBlank() }

        return if (parentFolder != null) {
            val normalizedParent = normalizeSegment(parentFolder, fallback = "root")
            "$normalizedPrefix:$normalizedParent:$normalizedProject"
        } else {
            "$normalizedPrefix:$normalizedProject"
        }
    }

    fun normalizeSegment(raw: String, fallback: String = "default"): String {
        val cleaned = raw
            .trim()
            .lowercase()
            .replace(NON_ALNUM, "-")
            .trim('-')
        return cleaned.ifEmpty { fallback }
    }
}
