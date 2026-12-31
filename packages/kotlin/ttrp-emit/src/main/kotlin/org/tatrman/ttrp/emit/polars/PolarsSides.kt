// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Limit
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.Sort
import org.tatrman.ttrp.graph.model.Store
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.model.Union
import org.tatrman.ttrp.graph.recipe.JoinOperands

/**
 * Lets a script read the column that the text names by its table after a join (`right.email`, `b.email`,
 * `GROUP BY c.region`). A frame holds a name once: Polars keeps the first table's `email`, calls the other one
 * `email_right`, and leaves out the second key. Which of these happens depends on columns that are known only when the
 * script runs. So a column of the second table that is read later gets a copy with a name of its own before the join
 * ([PolarsStep.copies]), and whoever reads it reads the copy. The copies go no further than the island's own frames
 * ([PolarsStep.bare]).
 *
 * The words mean what they mean in a statement ([org.tatrman.ttrp.graph.recipe.columnsOfTable]): `left` and `right` are
 * the sides of the last join, a variable or a table of a SQL text is what came in with it. A reference that this does
 * not find is read by its name alone.
 */
internal class PolarsSides(
    private val graph: TtrpGraph,
    private val steps: List<PolarsStep>,
) {
    /** Where a column is: in the frame by its own name, or among those that a join took from its second input. */
    private sealed interface Place

    private data class Own(
        val column: String,
    ) : Place

    private data class Second(
        val join: String,
        val of: Place,
    ) : Place

    private val byVar = steps.filter { it.sinkPath == null }.associateBy { it.varName }
    private val operands = JoinOperands(graph)

    /** By the variable of a join: the columns of its second input that are read later, each with its copy's name. */
    private val copies = mutableMapOf<String, MutableMap<String, String>>()

    fun read(): List<PolarsStep> {
        val named = steps.map { it.copy(node = named(it)) }
        val holding = mutableSetOf<String>()
        val joined = mutableSetOf<String>()
        return named.map { step ->
            val node = step.node
            val made = if (node is Join) copies[step.varName].orEmpty() else emptyMap()
            val held = step.inputVars.indices.filterTo(mutableSetOf()) { step.inputVars[it] in holding }
            val again = step.inputVars.any { it in joined }
            if (made.isNotEmpty() || passesCopies(node, held)) holding += step.varName
            if (node is Join || again) joined += step.varName
            // The first join has given `email_right`; a third `email` would have that name too, and Polars refuses it.
            val third = node is Join && again && !keepsLeftOnly(node) && (made.isNotEmpty() || held.isNotEmpty())
            step.copy(
                copies = made,
                bare = if (needsBare(node)) held else emptySet(),
                suffix = "_right_${step.varName}".takeIf { third },
            )
        }
    }

    /** Whether the frame of [node] still has the copies that its inputs [held] have. */
    private fun passesCopies(
        node: Node,
        held: Set<Int>,
    ): Boolean =
        when (node) {
            is Join -> 0 in held || (1 in held && !keepsLeftOnly(node))
            is Project -> 0 in held && passesAll(node)
            is Aggregate -> 0 in held && node.distinctAllColumns
            is Filter, is Sort, is Limit -> 0 in held
            else -> false
        }

    /** A result shows what the text has, and the inputs of a `union` must have the same columns. */
    private fun needsBare(node: Node): Boolean =
        node is Union || node is Store || (node is Display && node.schema == null)

    // ---- what a node reads ------------------------------------------------------------------------------------

    /** The node of [step] with the names of the frame in the place of the columns that it names by their table. */
    private fun named(step: PolarsStep): Node {
        val node = step.node
        val input = step.inputVars.firstOrNull() ?: return node

        fun read(ref: ColumnRef): ColumnRef {
            val name = place(ref, node, input)?.let { nameOf(it) } ?: return ref
            return if (name == ref.column) ref else ref.copy(column = name)
        }

        fun all(e: Expression) = NodeExpressions.rewrite(e) { (it as? ColumnRef)?.let(::read) }
        return when (node) {
            is Join -> node.copy(on = node.on?.let { on -> NodeExpressions.rewrite(on) { key(it, node, step) } })
            is Project -> {
                val read = node.columns.map(::all)
                // Under another name in the frame a column still comes out by its own.
                val names =
                    read.indices.map { i ->
                        val own = (node.columns[i] as? ColumnRef)?.column
                        node.aliases.getOrNull(i) ?: own.takeIf { it != (read[i] as? ColumnRef)?.column }
                    }
                node.copy(columns = read, aliases = if (names.all { it == null }) node.aliases else names)
            }
            is Aggregate ->
                (NodeExpressions.map(node, ::all) as Aggregate)
                    .copy(sources = node.sources.mapValues { read(it.value) })
            is Sort -> {
                val keys = node.keys.mapIndexed { i, key -> node.sources[i]?.let { read(it).column } ?: key }
                node.copy(keys = keys)
            }
            else -> NodeExpressions.map(node, ::all)
        }
    }

    /** A key of [join]'s condition by the name that its input has for it; the word says which input, as before. */
    private fun key(
        e: Expression,
        join: Join,
        step: PolarsStep,
    ): Expression? {
        val ref = e as? ColumnRef ?: return null
        val word = ref.port ?: return null
        val names = operands.of(join)

        // An input that is the table itself has the column by its own name.
        fun at(input: Int): Place? = find(word, ref.column, step.inputVars[input])
        // The condition has the inputs' own sides, also where they were exchanged.
        val input =
            when {
                word == PortNames.LEFT -> 0
                word == PortNames.RIGHT -> 1
                names.last() == word -> if (join.exchanged) 0 else 1
                names.size == 2 && names.first() == word -> if (join.exchanged) 1 else 0
                else -> listOf(0, 1).firstOrNull { at(it) != null } ?: return null
            }
        val table = graph.refOperands[ref.location]?.let { find(it, ref.column, step.inputVars[input], operand = true) }
        val place = table ?: at(input).takeIf { !isSide(word) }
        return ref.copy(
            port = if (input == 1) PortNames.RIGHT else PortNames.LEFT,
            column = place?.let { nameOf(it) } ?: ref.column,
        )
    }

    /** The name of [place] in its frame; a column of a second input gets a copy with a name that no other can have. */
    private fun nameOf(place: Place): String =
        when (place) {
            is Own -> place.column
            is Second -> {
                val made = copies.getOrPut(place.join) { linkedMapOf() }
                made.getOrPut(nameOf(place.of)) {
                    // A variable has no dot in it, so two joins never give one name.
                    var name = "$COPY${place.join}.${columnOf(place)}"
                    while (name in made.values) name += "_"
                    name
                }
            }
        }

    private fun columnOf(place: Place): String =
        when (place) {
            is Own -> place.column
            is Second -> columnOf(place.of)
        }

    // ---- which column a reference means -----------------------------------------------------------------------

    /** The column that [ref] in [node] names by its table in the frame [input], or null where it names none. */
    private fun place(
        ref: ColumnRef,
        node: Node,
        input: String,
    ): Place? {
        graph.refOperands[ref.location]?.let { operand -> find(operand, ref.column, input, true)?.let { return it } }
        val word = ref.port ?: return null
        // A SELECT over one table spells its alias `left` too, whatever joins that table is made of.
        if (isSide(word) && ref.location !in graph.refOperands && inSql(node)) return null
        return find(word, ref.column, input)
    }

    private fun find(
        word: String,
        column: String,
        at: String,
    ): Place? = find(word, column, at, operand = true) ?: find(word, column, at, operand = false)

    /**
     * [column] of the table [word] in the frame [at]: as an [operand] what came in with the last join of that name,
     * else by a side of the last join, a variable or an entity that it went through.
     */
    private fun find(
        word: String,
        column: String,
        at: String,
        operand: Boolean,
    ): Place? {
        val step = byVar[at] ?: return null
        val node = step.node
        if (!operand && word in namesOf(node)) return Own(column)
        return when (node) {
            is Filter, is Sort, is Limit -> find(word, column, step.inputVars[0], operand)
            is Join -> findJoined(word, column, step, node, operand)
            is Aggregate ->
                if (node.distinctAllColumns) {
                    find(word, column, step.inputVars[0], operand)
                } else {
                    kept(word, column, step, operand, node.groupBy.map { it to node.source(it) })
                }
            is Project ->
                if (passesAll(node)) {
                    // A name that is computed anew is the computed column.
                    val place = find(word, column, step.inputVars[0], operand)
                    place.takeIf { it != Own(column) || column !in node.aliases }
                } else {
                    val plain = node.columns.withIndex().filter { it.value is ColumnRef }
                    kept(word, column, step, operand, plain.map { (i, c) -> node.aliasOf(i) to c as ColumnRef })
                }
            else -> null
        }
    }

    /** A column that a grouping or a selection has under its own name keeps its table there. */
    private fun kept(
        word: String,
        column: String,
        step: PolarsStep,
        operand: Boolean,
        columns: List<Pair<String?, ColumnRef>>,
    ): Place? {
        val input = step.inputVars[0]
        val wanted = find(word, column, input, operand) ?: return null
        val there =
            columns.any { (name, read) ->
                name == column && read.column == column && (place(read, step.node, input) ?: Own(column)) == wanted
            }
        return Own(column).takeIf { there }
    }

    private fun findJoined(
        word: String,
        column: String,
        step: PolarsStep,
        join: Join,
        operand: Boolean,
    ): Place? {
        val names = operands.of(join)
        val first = names.first().takeIf { names.size == 2 }

        fun side(right: Boolean): Place? {
            if (right && keepsLeftOnly(join)) return null
            val second = right != join.exchanged
            val name = if (right) names.last() else first
            val input = step.inputVars[if (second) 1 else 0]
            val own =
                when {
                    operand && name != null -> name == word
                    !operand && isSide(word) -> word == if (right) PortNames.RIGHT else PortNames.LEFT
                    else -> null
                }
            val place =
                when (own) {
                    true -> Own(column)
                    false -> null
                    null -> find(word, column, input, operand)
                }
            return if (second) place?.let { Second(step.varName, it) } else place
        }
        return if (operand) side(right = true) ?: side(right = false) else side(right = false) ?: side(right = true)
    }

    private fun namesOf(node: Node): List<String> =
        listOfNotNull((node as? Load)?.source?.substringAfterLast('.'), JoinOperands.variableOf(node))

    private fun inSql(node: Node): Boolean = graph.containerOf(node.id)?.fragment?.tag == "sql"

    private fun isSide(word: String) = word == PortNames.LEFT || word == PortNames.RIGHT

    private fun keepsLeftOnly(join: Join) = join.type == JoinType.SEMI || join.type == JoinType.ANTI

    /** Every column of the input is in the output too. */
    private fun passesAll(node: Project) = node.passthrough || node.columns.any { (it as? ColumnRef)?.column == "*" }

    companion object {
        /** What the name of a copy starts with. */
        const val COPY = "_ttrp_of_"
    }
}
