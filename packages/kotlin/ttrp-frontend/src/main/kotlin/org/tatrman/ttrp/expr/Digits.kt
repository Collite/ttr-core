// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.expr

/**
 * The digits after the point of a computed number: one rule for the expressions of a rule set and for those of a recipe.
 * A whole number has 0. Null means that nobody can know them, for the model does not say them or a value was divided,
 * and what is computed of such a value has none either.
 */
object Digits {
    /** Of a sum, a difference or one of several values: the most that any of them has. */
    fun most(digits: List<Int?>): Int? = over(digits, ::maxOf)

    /** Of a product: those of all its factors together. */
    fun together(digits: List<Int?>): Int? = over(digits, Int::plus)

    private fun over(
        digits: List<Int?>,
        both: (Int, Int) -> Int,
    ): Int? = digits.fold<Int?, Int?>(0) { a, b -> if (a == null || b == null) null else both(a, b) }
}
