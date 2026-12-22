package com.github.nordcoderd.ijrex.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnsiLineClipperTest {

    @Test
    fun `preserves lines within maxCols including ANSI color sequences`() {
        val input = "\u001b[32mhello world\u001b[0m\r\nsecond line"
        assertEquals(input, AnsiLineClipper.prepareMirrorFrame(input, maxCols = 80))
    }

    @Test
    fun `clips wide lines by visible column count without counting ANSI escape codes`() {
        val wideRule = "\u001b[90m" + "─".repeat(50) + " ctx 7% ──\u001b[0m\r\n" +
            "\u001b[90m? for shortcuts" + " ".repeat(40) + "high · 2%\u001b[0m"

        val clipped = AnsiLineClipper.prepareMirrorFrame(wideRule, maxCols = 20)
        val lines = clipped.split("\r\n")
        assertEquals(2, lines.size)

        val plain0 = stripAnsi(lines[0])
        val plain1 = stripAnsi(lines[1])
        assertEquals(20, plain0.length)
        assertEquals("─".repeat(20), plain0)
        assertEquals(20, plain1.length)
        assertTrue(plain1.startsWith("? for shortcuts"))
        assertFalse(plain1.contains("high"))
        assertTrue("Expected SGR reset on clipped styled line", lines[0].endsWith("\u001b[0m"))
    }

    @Test
    fun `trims trailing blank lines from taller remote viewport`() {
        val input = "line 1\r\nline 2\r\n\r\n   \r\n"
        assertEquals("line 1\r\nline 2", AnsiLineClipper.prepareMirrorFrame(input, maxCols = 80))
    }

    @Test
    fun `handles OSC sequences cleanly without breaking terminator`() {
        val input = "\u001b]8;;https://example.com\u0007click-here-long-link-text\u001b]8;;\u0007"
        val clipped = AnsiLineClipper.prepareMirrorFrame(input, maxCols = 10)
        assertEquals("click-here", stripAnsi(clipped))
        assertTrue(clipped.contains("\u001b]8;;https://example.com\u0007"))
    }

    private fun stripAnsi(s: String): String =
        s.replace(Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]"), "")
            .replace(Regex("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)"), "")
}
