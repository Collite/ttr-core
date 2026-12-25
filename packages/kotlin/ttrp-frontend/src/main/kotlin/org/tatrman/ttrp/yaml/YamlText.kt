// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

/**
 * Writes maps, lists, texts, flags and numbers as YAML a person reads: a text stands without quotes where no reader
 * could take it for anything else, between single quotes otherwise, and as a block when it has lines.
 */
internal object YamlText {
    /** A list of short texts, written on one line where the line does not get long. */
    class Short(
        val items: List<String>,
    )

    fun write(root: Map<String, Any>): String = StringBuilder().apply { map(root, 0) }.toString()

    private fun StringBuilder.map(
        value: Map<*, *>,
        indent: Int,
    ) = value.entries.forEachIndexed { i, (k, v) ->
        if (i > 0 || indent == 0) append(" ".repeat(indent))
        append(scalar(k as String)).append(':')
        value(v!!, indent, inMap = true)
    }

    private fun StringBuilder.value(
        v: Any,
        indent: Int,
        inMap: Boolean,
    ) {
        when {
            v is Map<*, *> && v.isEmpty() -> append(" {}\n")
            v is List<*> && v.isEmpty() -> append(" []\n")
            v is Short -> {
                val line = v.items.joinToString(", ", " [", "]") { inList(it) }
                val fits = v.items.isNotEmpty() && length - lastIndexOf("\n") + line.length <= WIDTH
                if (fits) append(line).append('\n') else value(v.items, indent, inMap)
            }
            v is Map<*, *> -> {
                if (inMap) append('\n').append(" ".repeat(indent + STEP)) else append(' ')
                map(v, indent + STEP)
            }
            v is List<*> -> {
                append('\n')
                v.forEach {
                    append(" ".repeat(indent + STEP)).append('-')
                    value(it!!, indent + STEP, inMap = false)
                }
            }
            v is String && isBlock(v) -> block(v, indent + STEP)
            v is String -> append(' ').append(scalar(v)).append('\n')
            else -> append(' ').append(v).append('\n')
        }
    }

    private fun isBlock(text: String) = '\n' in text && text.any { !it.isWhitespace() } && text.all { isPlainChar(it) }

    private fun StringBuilder.block(
        text: String,
        indent: Int,
    ) {
        val breaks = text.takeLastWhile { it == '\n' }.length
        append(" |")
        // Without the number a reader takes the first line's own spaces for the indentation.
        if (text.lineSequence().first { it.isNotEmpty() }.startsWith(' ') || text.startsWith('\n')) append(STEP)
        when (breaks) {
            0 -> append('-')
            1 -> Unit
            else -> append('+')
        }
        append('\n')
        val lines = if (breaks == 0) text.split('\n') else text.dropLast(1).split('\n')
        lines.forEach {
            if (it.isNotEmpty()) append(" ".repeat(indent)).append(it)
            append('\n')
        }
    }

    private fun scalar(text: String): String =
        when {
            text.any { !isPlainChar(it) || it == '\n' || it == '\t' } -> escaped(text)
            PLAIN.matches(text) && text.lowercase() !in RESERVED -> text
            else -> "'${text.replace("'", "''")}'"
        }

    /** In a list on one line a comma and a bracket are marks as well. */
    private fun inList(text: String): String =
        scalar(text).let { if (it == text && MARKS.containsMatchIn(it)) "'$text'" else it }

    /** The characters YAML lets stand as they are; a surrogate only ever comes in a pair here. */
    private fun isPlainChar(c: Char) =
        c == '\n' || c == '\t' || c in ' '..'~' || c in FIRST_LATIN..LAST_PLAIN && c != Char(0xFEFF)

    private fun escaped(text: String): String =
        text
            .map { c ->
                when {
                    c == '"' || c == '\\' -> "\\$c"
                    c != '\n' && c != '\t' && isPlainChar(c) -> c.toString()
                    else -> "\\u" + c.code.toString(16).padStart(4, '0')
                }
            }.joinToString("", "\"", "\"")

    private const val STEP = 2
    private const val WIDTH = 100
    private val MARKS = Regex("[,\\[\\]{}]")
    private val FIRST_LATIN = Char(0xA0)
    private val LAST_PLAIN = Char(0xFFFD)

    /**
     * Texts no version of YAML reads as anything but a text: they begin with a letter, and no colon or hash in them
     * could be read as a mark.
     */
    private val PLAIN = Regex("""[\p{L}_:]?[\p{L}_]([\p{L}\p{N}_ .,;()/<>=*+-]*[\p{L}\p{N}_)*])?""")
    private val RESERVED = setOf("null", "true", "false", "yes", "no", "on", "off", "y", "n")
}
