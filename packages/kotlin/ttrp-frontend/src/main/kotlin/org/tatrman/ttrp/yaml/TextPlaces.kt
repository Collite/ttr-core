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
            val at = IntArray(points.size + 1)
            val style = raw.getOrNull(start)
            var j = start
            when (style) {
                '"'.code, '\''.code -> j++
                '|'.code, '>'.code -> {
                    while (j < raw.size && raw[j] != '\n'.code) j++
                    j++
                }
            }
            for ((i, point) in points.withIndex()) {
                if (style == '"'.code) j = lineContinuation(raw, j)
                val escaped = style == '"'.code && raw.getOrNull(j) == '\\'.code
                if (!FileText.isBlank(point) && !escaped) {
                    while (j < raw.size && FileText.isBlank(raw[j])) j++
                    if (style == '"'.code) j = lineContinuation(raw, j)
                }
                at[i] = j.coerceAtMost(raw.size)
                when {
                    style == '"'.code && raw.getOrNull(j) == '\\'.code -> j += escapeLength(raw, j)
                    style == '\''.code && point == '\''.code -> j += 2
                    // A folded line break is one space of the text; what follows it in the file is skipped above.
                    FileText.isBlank(point) && raw.getOrNull(j) != point -> Unit
                    else -> j++
                }
            }
            at[points.size] = j.coerceAtMost(raw.size)
            return TextPlaces(file, at)
        }

        /** After a backslash that ends a line, and the indentation of the next one: nothing of it is in the text. */
        private fun lineContinuation(
            raw: IntArray,
            from: Int,
        ): Int {
            var j = from
            while (raw.getOrNull(j) == '\\'.code) {
                var next = j + 1
                if (raw.getOrNull(next) == '\r'.code) next++
                if (raw.getOrNull(next) != '\n'.code) return j
                while (next < raw.size && FileText.isBlank(raw[next])) next++
                j = next
            }
            return j
        }

        private fun escapeLength(
            raw: IntArray,
            at: Int,
        ): Int =
            when (raw.getOrNull(at + 1)) {
                'x'.code -> 4
                'u'.code -> 6
                'U'.code -> 10
                else -> 2
            }
    }
}
