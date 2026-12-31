// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttrp.dialect.sql.SqlOperands
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.Load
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

    /** The operand of the last join that it came in with ([JoinOperands]). */
    val operand: String?

    /** The join that gave it its [operand]: one variable can be joined more than once. */
    val joined: String?

    /** The name alone reads this one: the first of its name, or one that was computed since. */
    val plain: Boolean

    fun cameWith(name: String): Boolean = operand?.let { it == name } ?: (name in qualifiers)
}

/**
 * The columns of [cols] that [ref] names by its table: none where the table has no such column, more than one where
 * its word fits two. One rule for the statement and for the checks of a recipe, which refuse both.
 *  - A reference of a TTR-SQL text means an operand ([TtrpGraph.refOperands]): `l.state` and `r.state` may both be
 *    spelled `left.state`.
 *  - A variable that was joined means the columns that came in with it, never those of a variable made from it, and
 *    after a second join of the same variable those of the last one.
 *  - Any other word means each column that has it among its [NamedColumn.qualifiers].
 */
fun <C : NamedColumn> TtrpGraph.columnsOfTable(
    ref: ColumnRef,
    cols: List<C>,
): List<C> {
    val named = cols.filter { it.base == ref.column }
    refOperands[ref.location]?.let { operand ->
        if (cols.any { it.cameWith(operand) }) return named.filter { it.cameWith(operand) }
    }
    val word = ref.port ?: return emptyList()
    val last = cols.lastOrNull { it.operand == word } ?: return named.filter { word in it.qualifiers }
    val own = named.filter { it.operand == word }
    return own.filter { it.joined == last.joined }.ifEmpty { own }
}

/** The one of [columnsOfTable] that is read, or null: the one of the name alone where it is among them. */
fun <C : NamedColumn> TtrpGraph.columnOfTable(
    ref: ColumnRef,
    cols: List<C>,
): C? = columnsOfTable(ref, cols).let { fits -> fits.firstOrNull { it.plain } ?: fits.lastOrNull() }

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
     * the left side is a join of the same chain, whose columns have their operands. Exchanged inputs ([Join.exchanged])
     * are given as the text has them. So a caller that pairs them with the join's ports has to turn them round. No
     * recipe has such a join: only the capability rewrites of a program exchange inputs.
     */
    fun of(join: Join): List<String?> {
        val ports = listOf(PortNames.LEFT, PortNames.RIGHT)
        val (left, right) =
            (if (join.exchanged) ports.reversed() else ports).map { port ->
                graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == PortRef(join.id, port) }?.from
            }
        val chain = left?.let { graph.nodes[it.nodeId] as? Join }?.takeIf { SqlOperands.isInner(variableOf(it)) }
        val before = chain?.let { of(it) } ?: listOf(left?.let { nameOf(it) })
        return before + right?.let { nameOf(it) }?.let { SqlOperands.next(it, before) }
    }

    private fun nameOf(from: PortRef): String? =
        when (val node = graph.nodes[from.nodeId]) {
            null -> null
            is Container -> from.port
            // Without a variable of its own a loaded entity is called by its name (`customer.center`).
            is Load -> variableOf(node) ?: node.source.substringAfterLast('.')
            // A variable that the decomposition made for a step between names no table of the text.
            else -> variableOf(node)?.takeIf { !SqlOperands.isInner(it) }
        }

    companion object {
        /** The variable a node's output is bound to (`out_#2` → `out_`), when it has one. */
        fun variableOf(n: Node): String? =
            n.label
                .substringBefore('#', "")
                .takeIf { it.isNotEmpty() && !it.startsWith("~") && '~' !in it }
    }
}
