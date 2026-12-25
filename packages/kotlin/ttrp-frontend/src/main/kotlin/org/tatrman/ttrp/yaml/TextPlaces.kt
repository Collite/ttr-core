// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.SourceLocation

/** The code points of a file, and the line and column of each. */
internal class FileText(
    val name: String,
    source: String,
) {
    val points: IntArray = source.codePoints().toArray()
    private val lineStarts: IntArray =
        (listOf(0) + points.indices.filter { points[it] == '\n'.code }.map { it + 1 }).toIntArray()

    fun line(offset: Int): Int = lineStarts.binarySearch(offset).let { if (it >= 0) it + 1 else -it - 1 }

    fun column(offset: Int): Int = offset - lineStarts[line(offset) - 1]

    /** [from] to [to], without the empty space the YAML parser counts to the end of a block. */
    fun span(
        from: Int,
        to: Int,
    ): SourceLocation {
        var end = to.coerceAtMost(points.size)
        while (end > from + 1 && isBlank(points[end - 1])) end--
        end = end.coerceAtLeast(from)
        return SourceLocation(name, line(from), column(from), line(end), column(end), from, end)
    }

    /** A CRLF is one break, and a CR alone is one to YAML. */
    fun breaks(
        from: Int,
        to: Int,
    ): Int =
        (from until to).count { i ->
            points[i] == '\n'.code || (points[i] == '\r'.code && points.getOrNull(i + 1) != '\n'.code)
        }

    companion object {
        fun isBlank(point: Int): Boolean =
            point == ' '.code || point == '\t'.code || point == '\n'.code || point == '\r'.code
    }
}

/**
 * Where in the file each code point of a text stands that YAML has decoded: quotes, escapes, folded lines and the
 * indentation of a block are in the file and not in the text. A finding inside the text is reported by it.
 */
internal class TextPlaces private constructor(
    private val file: FileText,
    private val at: IntArray,
) {
    /** The place of the text's code points [from] until [to]; the end of the text has a place too. */
    fun span(
        from: Int,
        to: Int,
    ): SourceLocation {
        val start = at[from.coerceIn(0, at.size - 1)]
        val end = if (to > from) at[(to - 1).coerceIn(0, at.size - 1)] + 1 else start
        return SourceLocation(
            file.name,
            file.line(start),
            file.column(start),
            file.line(end),
            file.column(end),
            start,
            end.coerceAtLeast(start),
        )
    }

    /** The line breaks of the file between the text's code points [from] and [to], in the text or not. */
    fun breaks(
        from: Int,
        to: Int,
    ): Int = if (to <= from) 0 else file.breaks(at[from], at[to - 1] + 1)

    /** The line breaks of the text among its code points [from] until [to] that are line breaks of the file, not escapes. */
    fun kept(
        text: FileText,
        from: Int,
        to: Int,
    ): Int = (from until to).count { text.breaks(it, it + 1) > 0 && file.points.getOrNull(at[it]) != '\\'.code }

    /** The places of the text without its first [count] code points. */
    fun drop(count: Int): TextPlaces = TextPlaces(file, at.copyOfRange(count, at.size))

    companion object {
        /** [text] as YAML decoded it from the scalar that begins at the code point [start] of [file]. */
        fun of(
            file: FileText,
            start: Int,
            text: String,
        ): TextPlaces {
            val raw = file.points
            val points = text.codePoints().toArray()
            val style = raw.getOrNull(start)
            if (style == '"'.code) {
                val places = DoubleQuoted(raw, start).places()
                if (places.size == points.size + 1) return TextPlaces(file, places)
            }
            val at = IntArray(points.size + 1)
            var j = start
            when (style) {
                '"'.code, '\''.code -> j++
                '|'.code, '>'.code -> {
                    while (j < raw.size && raw[j] != '\n'.code) j++
                    j++
                }
            }
            for ((i, point) in points.withIndex()) {
                if (!FileText.isBlank(point)) while (j < raw.size && FileText.isBlank(raw[j])) j++
                at[i] = j.coerceAtMost(raw.size)
                when {
                    style == '\''.code && point == '\''.code -> j += 2
                    // A folded line break is one space of the text; what follows it in the file is skipped above.
                    FileText.isBlank(point) && raw.getOrNull(j) != point -> Unit
                    else -> j++
                }
            }
            at[points.size] = j.coerceAtMost(raw.size)
            return TextPlaces(file, at)
        }
    }
}

/** A text between double quotes, read as YAML reads it, to find where each of its characters stands. */
private class DoubleQuoted(
    private val raw: IntArray,
    private val start: Int,
) {
    private val at = mutableListOf<Int>()
    private var j = start + 1

    /** The place of each code point, and of the end. */
    fun places(): IntArray {
        while (j < raw.size && raw[j] != '"'.code) {
            when {
                raw[j] == '\\'.code -> escape()
                FileText.isBlank(raw[j]) -> blanks()
                else -> at += j++
            }
        }
        at += j.coerceAtMost(raw.size)
        return at.toIntArray()
    }

    private fun isSpace(i: Int) = raw.getOrNull(i) == ' '.code || raw.getOrNull(i) == '\t'.code

    /** The length of the line break at [i], or 0. */
    private fun breakAt(i: Int): Int =
        when (raw.getOrNull(i)) {
            '\n'.code -> 1
            '\r'.code -> if (raw.getOrNull(i + 1) == '\n'.code) 2 else 1
            else -> 0
        }

    /** The empty lines from [j] on, each a line break of the text, and the indentation after them. */
    private fun emptyLines(): Int {
        var count = 0
        while (true) {
            var k = j
            while (isSpace(k)) k++
            if (breakAt(k) == 0) {
                j = k
                return count
            }
            at += k
            j = k + breakAt(k)
            count++
        }
    }

    private fun blanks() {
        var k = j
        while (isSpace(k)) k++
        if (breakAt(k) == 0) {
            while (j < k) at += j++
            return
        }
        // A folded line break is one space of the text, unless empty lines follow it.
        val fold = k
        j = k + breakAt(k)
        if (emptyLines() == 0) at += fold
    }

    private fun escape() {
        val joined = breakAt(j + 1)
        if (joined > 0) {
            j += 1 + joined
            emptyLines()
            return
        }
        at += j
        val length = length(j)
        // Two halves of one character are written as two escapes.
        j += if (length == HALF && isHigh(j) && raw.getOrNull(j + HALF) == '\\'.code) 2 * HALF else length
    }

    private fun isHigh(i: Int): Boolean =
        String(raw, i + 2, HALF - 2).toIntOrNull(16)?.let { it in 0xD800..0xDBFF } ?: false

    private fun length(i: Int): Int =
        when (raw.getOrNull(i + 1)) {
            'x'.code -> 4
            'u'.code -> HALF
            'U'.code -> 10
            else -> 2
        }

    private companion object {
        const val HALF = 6
    }
}
