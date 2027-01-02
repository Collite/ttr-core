// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.expr

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The texts that a step on Polars takes for a date: `2026-09-18`, and for a timestamp also a time of day behind it,
 * `2026-09-18 10:30`, with seconds and up to six digits of them, a `T` before it and a `Z` after it. Blanks around it
 * do not count. PostgreSQL reads the same value in each of them. It reads more, by its settings and by the day on which
 * it is asked: `1.2.2026`, `today`, and a time zone that it leaves out without a word.
 */
object DateText {
    /** What Python calls these in a pattern; a script that reads a column has the same ones. */
    const val DAY = "[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}"
    const val TIME = "[T ][0-9]{1,2}:[0-9]{2}(:[0-9]{2}([.][0-9]{1,6})?)?Z?"

    /** What counts as a blank. */
    const val BLANKS = " \t\n\r\u000c\u000b"

    private val FORM = Regex("$DAY($TIME)?")

    /** The date that [text] writes, or null. */
    fun date(text: String): LocalDate? = timestamp(text)?.toLocalDate()?.takeIf { ':' !in text }

    /** The timestamp that [text] writes, or null; a date is its midnight. */
    fun timestamp(text: String): LocalDateTime? {
        val written = text.trim { it in BLANKS }
        if (!FORM.matches(written)) return null
        val numbers = written.removeSuffix("Z").split('-', 'T', ' ', ':', '.')

        fun number(i: Int) = numbers.getOrNull(i)?.toInt() ?: 0
        val nanos = numbers.getOrNull(6)?.padEnd(9, '0')?.toInt() ?: 0
        return try {
            LocalDateTime
                .of(number(0), number(1), number(2), number(3), number(4), number(5), nanos)
                .takeIf { it.year > 0 }
        } catch (_: DateTimeException) {
            null
        }
    }
}
