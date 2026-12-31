// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

/**
 * The names of a join's operands in a decomposed TTR-SQL text, for whoever reads
 * [org.tatrman.ttrp.ast.FragmentDecomposition.refOperands]: the variable or the IN port that a table is read from. A
 * loaded table has a variable of its own each time. A `WITH` or a port that one FROM names twice (`FROM a p JOIN a s`)
 * is `a` first and then `a#2`, in the order of the text.
 */
object SqlOperands {
    /** The start of a variable that the decomposition makes: a loaded table, or a join that another one follows. */
    const val SYNTHETIC = "_sq"

    /** True for the [variable] of a join inside a chain, whose columns still belong to the operands before it. */
    fun isInner(variable: String?): Boolean = variable?.startsWith(SYNTHETIC) == true

    /** The operand that reads [name] after those [before] it. */
    fun next(
        name: String,
        before: List<String?>,
    ): String {
        val uses = before.count { it != null && variable(it) == name }
        return if (uses == 0) name else "$name#${uses + 1}"
    }

    /** The variable or port that [operand] is read from. */
    fun variable(operand: String): String = operand.substringBefore('#')
}
