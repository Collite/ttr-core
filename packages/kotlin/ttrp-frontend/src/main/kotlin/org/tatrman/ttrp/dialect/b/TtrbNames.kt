// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.b

/** The names that the decomposition of sentences makes for a value that has none in the text. */
object TtrbNames {
    private const val START = "_b"
    private val made = Regex("$START\\d+")

    fun of(number: Int): String = "$START$number"

    fun isMade(name: String): Boolean = made.matches(name)
}
