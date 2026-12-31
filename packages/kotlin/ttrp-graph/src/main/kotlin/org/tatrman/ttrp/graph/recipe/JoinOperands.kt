// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttrp.dialect.sql.SqlOperands
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.TtrpGraph

/** A column of a row, as the references of a text can name it. */
interface NamedColumn {
    /** What the text calls it. */
    val base: String

    /** What names its table: an entity, a variable or a port that it came through, the side of the last join. */
    val qualifiers: Set<String>

    /** The operand of a join in SQL that it came in with ([JoinOperands]). */
    val operand: String?

    fun cameWith(name: String): Boolean = operand?.let { it == name } ?: (name in qualifiers)
}

/**
 * The column of [cols] that [ref] names by its table, or null where it names none: the last one that came in with the
 * operand its text means ([TtrpGraph.refOperands]: `l.state` and `r.state` may both be spelled `left.state`), else the
 * last one with its qualifier. One rule for the statement and for the checks of a recipe.
 */
fun <C : NamedColumn> TtrpGraph.columnOfTable(
    ref: ColumnRef,
    cols: List<C>,
): C? {
    val named = cols.filter { it.base == ref.column }
    return refOperands[ref.location]?.let { operand -> named.lastOrNull { it.cameWith(operand) } }
        ?: ref.port?.let { q -> named.lastOrNull { q in it.qualifiers } }
}

/**
 * What a text calls the two sides of a join, one for the checks ([RecipeRows]) and for the statement: a column that
 * passes a join belongs to the operand it came in with, and [TtrpGraph.refOperands] says which one a reference means.
 */
class JoinOperands(
    private val graph: TtrpGraph,
) {
    /**
     * The operands of the chain of joins that ends in [join], in the order of the text, as the decomposition of a
     * TTR-SQL text names them ([SqlOperands]): the variable or the IN port that each is read from. More than two where
     * the left side is a join of the same chain, whose columns have their operands.
     */
    fun of(join: Join): List<String?> {
        val (left, right) =
            listOf(PortNames.LEFT, PortNames.RIGHT).map { port ->
                graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == PortRef(join.id, port) }?.from
            }
        val chain = left?.let { graph.nodes[it.nodeId] as? Join }?.takeIf { SqlOperands.isInner(variableOf(it)) }
        val before = chain?.let { of(it) } ?: listOf(left?.let { nameOf(it) })
        return before + right?.let { nameOf(it) }?.let { SqlOperands.next(it, before) }
    }

    private fun nameOf(from: PortRef): String? =
        when (val node = graph.nodes[from.nodeId]) {
            is Container -> from.port
            else -> node?.let { variableOf(it) }
        }

    companion object {
        /** The variable a node's output is bound to (`out_#2` → `out_`), when it has one. */
        fun variableOf(n: Node): String? =
            n.label
                .substringBefore('#', "")
                .takeIf { it.isNotEmpty() && !it.startsWith("~") && '~' !in it }
    }
}
