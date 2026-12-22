package com.github.nordcoderd.ijrex.idea

import org.junit.Assert.assertEquals
import org.junit.Test

class RexSessionNameFormatterTest {

    @Test
    fun `formats normalized ij parent-folder project-name label`() {
        assertEquals(
            "ij:ideaprojects:ij-rex",
            RexSessionNameFormatter.formatSessionLabel(
                prefix = "ij",
                projectBasePath = "/Users/nordcoderd/IdeaProjects/ij-rex",
                projectName = "ij-rex"
            )
        )
    }

    @Test
    fun `normalizes uppercase, spaces, underscores, and special characters`() {
        assertEquals(
            "ij:my-work-dir:cloud-security-plugin",
            RexSessionNameFormatter.formatSessionLabel(
                prefix = "IJ",
                projectBasePath = "/Users/dev/My Work_Dir/Cloud (Security) Plugin",
                projectName = "Cloud (Security) Plugin"
            )
        )
    }

    @Test
    fun `falls back gracefully when projectBasePath is missing or root`() {
        assertEquals(
            "ij:my-app",
            RexSessionNameFormatter.formatSessionLabel(
                prefix = "ij",
                projectBasePath = null,
                projectName = "My App"
            )
        )
        assertEquals(
            "ij:root-proj",
            RexSessionNameFormatter.formatSessionLabel(
                prefix = "ij",
                projectBasePath = "/root-proj",
                projectName = "root-proj"
            )
        )
    }

    @Test
    fun `defaults empty prefix to ij`() {
        assertEquals(
            "ij:work:demo",
            RexSessionNameFormatter.formatSessionLabel(
                prefix = "  ",
                projectBasePath = "/Users/dev/work/demo",
                projectName = "demo"
            )
        )
    }
}
