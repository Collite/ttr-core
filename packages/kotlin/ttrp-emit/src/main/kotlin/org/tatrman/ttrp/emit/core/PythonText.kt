// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.core

/** A text that a script of Python carries: Python reads back exactly the signs that are given here. */
object PythonText {
    private const val QUOTES = "\"\"\""

    /** [text] as a string on one line. */
    fun line(text: String): String = "\"" + escaped(text).replace("\"", "\\\"").replace("\n", "\\n") + "\""

    /** [sql] as a string over several lines, to be read in the script as it stands in its program. */
    fun sql(sql: String): String = "$QUOTES\n${escaped(sql.trimEnd()).replace(QUOTES, "\\\"\\\"\\\"")}\n$QUOTES"

    /** [text] as a part of a variable's name. */
    fun name(text: String): String = text.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("")

    /**
     * Python reads a line end of Windows in a script as a line feed alone, and no script with a zero character, so
     * both signs are spelled.
     */
    private fun escaped(text: String): String =
        text.replace("\\", "\\\\").replace("\r", "\\r").replace("\u0000", "\\x00")
}
