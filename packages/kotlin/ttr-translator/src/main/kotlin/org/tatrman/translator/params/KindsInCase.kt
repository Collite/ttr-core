// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.params

/**
 * What stands beside each parameter without a declared type in one statement, for those in a `CASE` or a `COALESCE`.
 *
 *     SELECT COALESCE({p}, amount), COALESCE({p}, name) FROM sales
 *
 * An empty value is bound with one type, and none fits beside a number and beside a text. So a parameter of two kinds is
 * left as the typed retry wrote it, a text at every place: [besideTwoKinds] of one run is [left] in the next. Only in a
 * sum, and in a comparison with a whole number, that text is cast to a number with decimals.
 */
internal class KindsInCase(
    private val left: Set<String> = emptySet(),
) {
    enum class Kind { NUMBER, BOOL, TEXT }

    private val kinds = mutableMapOf<String, MutableSet<Kind>>()
    private val inCase = mutableSetOf<String>()

    fun add(
        name: String,
        kind: Kind,
        isInCase: Boolean,
    ) {
        kinds.getOrPut(name, ::mutableSetOf) += kind
        if (isInCase) inCase += name
    }

    fun isLeft(name: String): Boolean = name in left

    fun besideTwoKinds(): Set<String> = kinds.filterValues { it.size > 1 }.keys intersect inCase
}
