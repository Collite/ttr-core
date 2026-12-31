// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.semantics

/**
 * The types of a `def parameter`, each with the one word that writes it. Who reads a parameter's type asks here, with a
 * `when` that names all of them: another type is then no word that a reader takes for `text` in silence.
 */
enum class ParameterType(
    val word: String,
) {
    DECIMAL("decimal"),
    INT("int"),
    TEXT("text"),
    DATE("date"),
    DAYS("days"),
    WORKING_DAYS("working_days"),
    BOOL("bool"),
    ;

    companion object {
        /** The type that [word] writes, or null; the case of its letters counts. */
        fun of(word: String?): ParameterType? = entries.firstOrNull { it.word == word }

        /** The type that [word] writes, where the checks have let the parameter through. */
        fun checked(word: String?): ParameterType =
            of(word) ?: error("`$word` is no type of a parameter, and no check has said so")
    }
}
