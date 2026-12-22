package com.github.nordcoderd.ijrex.bridge

object AnsiLineClipper {

    private val CSI_REGEX = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]")
    private val OSC_REGEX = Regex("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)")

    fun prepareMirrorFrame(vt: String, maxCols: Int): String {
        if (vt.isEmpty() || maxCols <= 0) return ""
        val separator = if (vt.contains("\r\n")) "\r\n" else "\n"
        val rawLines = vt.split(separator).toMutableList()

        // Trim trailing empty/whitespace-only lines from taller remote viewports
        while (rawLines.isNotEmpty() && isVisuallyBlank(rawLines.last())) {
            rawLines.removeAt(rawLines.lastIndex)
        }
        if (rawLines.isEmpty()) return ""

        return rawLines.joinToString(separator) { clipLine(it, maxCols) }
    }

    fun clipLine(line: String, maxCols: Int): String {
        if (maxCols <= 0) return ""
        val out = StringBuilder(line.length)
        var visibleCols = 0
        var clipped = false
        var sawStyle = false
        var i = 0
        val len = line.length

        while (i < len) {
            val ch = line[i]
            if (ch == '\u001b' && i + 1 < len) {
                val next = line[i + 1]
                when (next) {
                    '[' -> {
                        // CSI sequence: ESC [ <params> <intermediates> <final 0x40..0x7E>
                        val start = i
                        i += 2
                        while (i < len && line[i].code !in 0x40..0x7E) {
                            i++
                        }
                        if (i < len) i++
                        val seq = line.substring(start, i)
                        if (!clipped) {
                            out.append(seq)
                            if (seq.endsWith("m")) sawStyle = (seq != "\u001b[0m" && seq != "\u001b[m")
                        }
                    }
                    ']', '_', 'P', '^' -> {
                        // OSC / APC / DCS / PM terminated by BEL (0x07) or ST (ESC \)
                        val start = i
                        i += 2
                        while (i < len) {
                            if (line[i] == '\u0007') {
                                i++
                                break
                            }
                            if (line[i] == '\u001b' && i + 1 < len && line[i + 1] == '\\') {
                                i += 2
                                break
                            }
                            i++
                        }
                        if (!clipped) {
                            out.append(line, start, i)
                        }
                    }
                    else -> {
                        // Two-byte ESC sequence
                        val end = minOf(i + 2, len)
                        if (!clipped) out.append(line, i, end)
                        i = end
                    }
                }
                continue
            }

            if (ch == '\r') {
                i++
                continue
            }

            val codePoint = Character.codePointAt(line, i)
            val charCount = Character.charCount(codePoint)
            val width = charCellWidth(codePoint, visibleCols)

            if (visibleCols + width > maxCols) {
                clipped = true
            } else if (!clipped) {
                out.append(line, i, i + charCount)
                visibleCols += width
            }
            i += charCount
        }

        if (clipped && sawStyle) {
            out.append("\u001b[0m")
        }
        return out.toString()
    }

    private fun isVisuallyBlank(line: String): Boolean {
        val stripped = line.replace(CSI_REGEX, "").replace(OSC_REGEX, "")
        return stripped.isBlank()
    }

    private fun charCellWidth(codePoint: Int, currentCol: Int): Int {
        if (codePoint == '\t'.code) {
            val nextTab = ((currentCol / 8) + 1) * 8
            return nextTab - currentCol
        }
        if (codePoint < 0x20 || codePoint == 0x7F) return 0
        val type = Character.getType(codePoint)
        if (type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt() ||
            type == Character.FORMAT.toInt()
        ) {
            return 0
        }
        return if (isWideCodePoint(codePoint)) 2 else 1
    }

    private fun isWideCodePoint(cp: Int): Boolean =
        (cp in 0x1100..0x115F) ||
            (cp in 0x2E80..0xA4CF && cp != 0x303F) ||
            (cp in 0xAC00..0xD7A3) ||
            (cp in 0xF900..0xFAFF) ||
            (cp in 0xFE10..0xFE19) ||
            (cp in 0xFE30..0xFE6F) ||
            (cp in 0xFF00..0xFF60) ||
            (cp in 0xFFE0..0xFFE6) ||
            (cp in 0x1F300..0x1FAFF) ||
            (cp in 0x20000..0x3FFFD)
}
