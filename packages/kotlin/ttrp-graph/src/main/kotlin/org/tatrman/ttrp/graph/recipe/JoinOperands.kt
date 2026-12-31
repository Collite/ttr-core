// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttrp.dialect.sql.SqlOperands
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.TtrpGraph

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
