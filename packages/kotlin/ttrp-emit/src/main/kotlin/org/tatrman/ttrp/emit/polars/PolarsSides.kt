// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.ttrp.dialect.sql.SqlOperands
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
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
 * `email_right`, and leaves out the second key. Which of these happens depends on columns that are often known only
 * when the script runs. So a column of the second table that is read later gets a copy with a name of its own before
 * the join ([PolarsStep.copies]), and whoever reads it reads the copy. The copies go no further than the island's own
 * frames ([PolarsStep.bare]).
 *
 * The words mean what they mean in a statement ([org.tatrman.ttrp.graph.recipe.columnsOfTable]): `left` and `right` are
 * the sides of the last join, a variable or a table of a SQL text is what came in with it. A reference that this does
 * not find is read by its name alone. Where that is a column of another table, the script is refused.
 *
 * [known] has, by the variable of a load, the columns that a schema says it reads.
 */
internal class PolarsSides(
    private val graph: TtrpGraph,
    private val steps: List<PolarsStep>,
    private val known: Map<String, Set<String>> = emptyMap(),
) {
    /** Where a column is. */
    private sealed interface Place

    /** In the frame, by its own name. */
    private data class Own(
        val column: String,
    ) : Place

    /** Among those that the join [join] took from one of its inputs: read by a copy that was made there. */
    private data class Taken(
        val join: String,
        val input: Int,
        val of: Place,
    ) : Place

    /** Nowhere any more, and a column of another table has its name. */
    private data object Other : Place

    private val byVar = steps.filter { it.sinkPath == null }.associateBy { it.varName }
    private val operands = JoinOperands(graph)

    /** By the variable of a join and the position of its input: the columns that are read later, each with its copy. */
    private val copies = mutableMapOf<String, MutableMap<Int, MutableMap<String, String>>>()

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
            val third =
                node is Join &&
                    again &&
                    !keepsLeftOnly(node) &&
                    (made.isNotEmpty() || held.isNotEmpty() || nameTakenTwice(step) != false)
            step.copy(
                copies = made,
                bare = if (needsBare(node)) held else emptySet(),
                suffix = "_right_${step.varName}".takeIf { third },
                names = if (node is Union) asTheFirst(step) else emptyMap(),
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
            if (ref.column == "*" && ref.port != null && inSql(node) && joinsBefore(input)) refuse(ref, node)
            val place = place(ref, node, input) ?: return ref
            if (place == Other) refuse(ref, node)
            val name = nameOf(place)
            return if (name == ref.column) ref else ref.copy(column = name)
        }

        fun all(e: Expression) = NodeExpressions.rewrite(e) { (it as? ColumnRef)?.let(::read) }
        return when (node) {
            is Join -> node.copy(on = node.on?.let { on -> NodeExpressions.rewrite(on) { key(it, node, step) } })
            is Project -> {
                val read = node.columns.map(::all)
                // Under another name in the frame a column still comes out by its own, and a value without a name by
                // that of its first column.
                val names =
                    read.indices.map { i ->
                        node.aliases.getOrNull(i) ?: nameIn(node.columns[i]).takeIf { it != nameIn(read[i]) }
                    }
                node.copy(columns = read, aliases = if (names.all { it == null }) node.aliases else names)
            }
            is Aggregate ->
                (NodeExpressions.map(node, ::all) as Aggregate)
                    .copy(sources = node.sources.mapValues { read(it.value) })
            is Sort -> {
                val keys =
                    node.keys.mapIndexed { i, key ->
                        (node.sources[i] ?: node.written[i])?.let { read(it).column } ?: key
                    }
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
                else -> {
                    // The first one of the text, where a variable is on both sides.
                    val both = (if (join.exchanged) listOf(1, 0) else listOf(0, 1)).filter { at(it) != null }
                    both.firstOrNull { at(it) != Other } ?: both.firstOrNull() ?: return null
                }
            }
        val table = graph.refOperands[ref.location]?.let { find(it, ref.column, step.inputVars[input], operand = true) }
        val place = table ?: at(input).takeIf { !isSide(word) }
        if (place == Other) refuse(ref, join)
        return ref.copy(
            port = if (input == 1) PortNames.RIGHT else PortNames.LEFT,
            column = place?.let { nameOf(it) } ?: ref.column,
        )
    }

    /** The name of [place] in its frame; a column that a join took gets a copy with a name that no other can have. */
    private fun nameOf(place: Place): String =
        when (place) {
            is Own -> place.column
            is Taken -> {
                val made = copies.getOrPut(place.join) { linkedMapOf() }
                made.getOrPut(place.input) { linkedMapOf() }.getOrPut(nameOf(place.of)) {
                    // A variable has no dot in it, so two joins never give one name.
                    var name = "$COPY${place.join}.${columnOf(place)}"
                    while (made.values.any { name in it.values }) name += "_"
                    name
                }
            }
            Other -> error("a column that is not there has no name")
        }

    private fun columnOf(place: Place): String =
        when (place) {
            is Own -> place.column
            is Taken -> columnOf(place.of)
            Other -> error("a column that is not there has no name")
        }

    /**
     * Stops the script: [ref] names a column by its table, and by its name alone the script would read the column of
     * another table.
     */
    private fun refuse(
        ref: ColumnRef,
        node: Node,
    ): Nothing {
        val word = ref.port?.takeIf { !(isSide(it) && inSql(node)) }
        // A step that the decomposition made has no name in the text.
        val operand = graph.refOperands[ref.location]?.let { SqlOperands.variable(it) }
        val table = operand?.takeIf { !SqlOperands.isInner(it) }
        val written =
            when {
                word != null -> "`$word.${ref.column}`"
                table != null -> "`${ref.column}` of `$table`"
                else -> "`${ref.column}`"
            }
        val place = "line ${ref.location.line}, column ${ref.location.column}"
        val star = ref.column == "*"
        throw TtrpEmitException(
            EmitDiagnosticId.OTHER_TABLE,
            detail =
                "$written ($place): " +
                    if (star) {
                        "after a join a Polars script cannot tell the columns of one table from the others"
                    } else {
                        "the step before gives out a column `${ref.column}` of another table, and not this one"
                    },
            location = ref.location,
            suggestedAlternative =
                if (star) {
                    "write the columns that you want, each with its table"
                } else {
                    "give the column a name of its own right after the join, and read that name: " +
                        "`select(…, own = right.${ref.column})`, in SQL `SELECT …, b.${ref.column} AS own`"
                },
        )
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
     * else by a side of the last join, a variable or an entity that it went through. With [everyCopy] also the first
     * input of an exchanged join gives a copy, for the name of the column itself has another value by then.
     */
    private fun find(
        word: String,
        column: String,
        at: String,
        operand: Boolean,
        everyCopy: Boolean = false,
    ): Place? {
        val step = byVar[at] ?: return null
        val node = step.node
        if (!operand && word in namesOf(node)) return Own(column)

        fun before() = find(word, column, step.inputVars[0], operand, everyCopy)
        return when (node) {
            is Filter, is Sort, is Limit -> before()
            is Join -> findJoined(word, column, step, node, operand, everyCopy)
            is Aggregate ->
                if (node.distinctAllColumns) {
                    before()
                } else {
                    kept(word, column, step, operand, node.groupBy.map { it to node.source(it) })
                }
            is Project ->
                when {
                    !passesAll(node) -> kept(word, column, step, operand, plainOf(node))
                    column in node.aliases -> overwritten(word, column, step, node, operand)
                    else -> before()
                }
            is Union -> united(step.inputVars.map { it to find(word, column, it, operand) }, column)
            else -> null
        }
    }

    /** The columns that [node] gives out as they are, by the names that it gives them. */
    private fun plainOf(node: Project): List<Pair<String?, ColumnRef>> =
        node.columns.withIndex().mapNotNull { (i, c) -> (c as? ColumnRef)?.let { node.aliasOf(i) to it } }

    /** A column that a grouping or a selection has under its own name keeps its table there. */
    private fun kept(
        word: String,
        column: String,
        step: PolarsStep,
        operand: Boolean,
        columns: List<Pair<String?, ColumnRef>>,
    ): Place? {
        val wanted = find(word, column, step.inputVars[0], operand) ?: return null
        if (wanted == Other) return Other
        return under(column, wanted, step, columns.filter { it.first == column }.map { it.second })
    }

    /**
     * What stands under the name [column] behind [step], which gives it out from [reads]: the [wanted] column, or that
     * of another table. Null where it is a computed value, or where nobody knows whose it is: then the name says it.
     */
    private fun under(
        column: String,
        wanted: Place,
        step: PolarsStep,
        reads: List<ColumnRef>,
    ): Place? {
        val input = step.inputVars[0]
        val places = reads.map { it to (place(it, step.node, input) ?: alone(it.column, input)) }
        return when {
            places.any { (_, place) -> place == wanted } -> Own(column)
            places.any { (_, place) -> place != null } -> Other
            wanted == Own(column) && places.any { (read, _) -> read.column == column } -> Own(column)
            else -> null
        }
    }

    /**
     * [column] of the table [word] behind a [node] that gives this name a value anew. The name alone meant the first
     * table's column, so for that one it is the new value. The column of a later table is still there as a copy, if it
     * is not the new value itself.
     */
    private fun overwritten(
        word: String,
        column: String,
        step: PolarsStep,
        node: Project,
        operand: Boolean,
    ): Place? {
        val input = step.inputVars[0]
        val copy = find(word, column, input, operand, everyCopy = true) ?: return null
        if (copy == Other) return Other
        if (has(column, input) == false) return null
        val wanted = find(word, column, input, operand) ?: return copy
        val now = under(column, wanted, step, plainOf(node).filter { it.first == column }.map { it.second })
        return if (now == Own(column) || isFirst(copy, column)) now else copy
    }

    /** Whether [place] is of the first table, in the order of the text, that has the [column]. */
    private fun isFirst(
        place: Place,
        column: String,
    ): Boolean {
        if (place !is Taken) return true
        val step = byVar.getValue(place.join)
        val ofRight = (place.input == 1) != (step.node as Join).exchanged
        if (ofRight && has(column, step.inputVars[1 - place.input]) != false) return false
        return isFirst(place.of, column)
    }

    /** The inputs of a `union` come without their copies, so a column is the one that its name alone means there. */
    private fun united(
        places: List<Pair<String, Place?>>,
        column: String,
    ): Place? {
        val there = places.filter { it.second != null }
        val meant = there.map { (input, place) -> if (place is Own) place else alone(column, input) }
        return when {
            there.any { it.second == Other } -> Other
            there.isEmpty() || null in meant -> null
            there.map { it.second } == meant -> Own(column)
            else -> Other
        }
    }

    private fun findJoined(
        word: String,
        column: String,
        step: PolarsStep,
        join: Join,
        operand: Boolean,
        everyCopy: Boolean,
    ): Place? {
        val names = operands.of(join)
        val first = names.first().takeIf { names.size == 2 }

        fun side(right: Boolean): Place? {
            val at = if (right != join.exchanged) 1 else 0
            val name = if (right) names.last() else first
            val own =
                when {
                    operand && name != null -> name == word
                    !operand && isSide(word) -> word == if (right) PortNames.RIGHT else PortNames.LEFT
                    else -> null
                }
            // Only the left side's columns are left. A name that the right side never had is no column of it.
            if (right && keepsLeftOnly(join)) {
                val named = own ?: (find(word, column, step.inputVars[at], operand) != null)
                return Other.takeIf { named && (column == "*" || has(column, step.inputVars[at]) != false) }
            }
            val place =
                when (own) {
                    true -> Own(column)
                    false -> null
                    null -> find(word, column, step.inputVars[at], operand, everyCopy)
                }
            val taken = at == 1 || (everyCopy && join.exchanged)
            return if (taken && place != null && place != Other) Taken(step.varName, at, place) else place
        }
        val sides = (if (operand) listOf(true, false) else listOf(false, true)).mapNotNull { side(it) }
        return sides.firstOrNull { it != Other } ?: sides.firstOrNull()
    }

    // ---- what a name alone reads --------------------------------------------------------------------------------

    /** Whether the frame [at] has a column that is called [column], or null where nobody knows that here. */
    private fun has(
        column: String,
        at: String,
    ): Boolean? {
        val step = byVar[at] ?: return null

        fun input(i: Int) = has(column, step.inputVars[i])
        return when (val node = step.node) {
            is Load -> known[at]?.contains(column)
            is Filter, is Sort, is Limit, is Union -> input(0)
            is Join ->
                when {
                    keepsLeftOnly(node) || input(0) == true -> input(0)
                    input(1) == true -> true
                    input(0) == null || input(1) == null -> null
                    else -> false
                }
            is Aggregate ->
                if (node.distinctAllColumns) {
                    input(0)
                } else {
                    column in node.groupBy || node.aggregations.any { it.name == column }
                }
            is Project ->
                when {
                    node.columns.indices.any { node.aliasOf(it) == column } -> true
                    passesAll(node) -> input(0)
                    else -> false
                }
            else -> null
        }
    }

    /** The columns of the inputs of a `union` that have other names than those of its first input, by position. */
    private fun asTheFirst(step: PolarsStep): Map<Int, List<Pair<String, String>>> {
        val inputs = step.inputVars.map { inOrder(it) }
        val first = inputs.firstOrNull() ?: return emptyMap()
        return inputs
            .withIndex()
            .filter { (_, own) -> own != null && own != first && own.size == first.size }
            .associate { (i, own) -> i to own.orEmpty().zip(first) }
    }

    /** The columns of the frame [at] in their order, or null where nobody knows them here. */
    private fun inOrder(at: String): List<String>? {
        val step = byVar[at] ?: return null
        return when (val node = step.node) {
            is Filter, is Sort, is Limit, is Union -> inOrder(step.inputVars[0])
            is Aggregate ->
                if (node.distinctAllColumns) {
                    inOrder(step.inputVars[0])
                } else {
                    node.groupBy + node.aggregations.map { it.name }
                }
            is Project ->
                if (passesAll(node)) {
                    null
                } else {
                    node.columns.indices.map { i ->
                        node.aliases.getOrNull(i) ?: nameIn(node.columns[i]) ?: return null
                    }
                }
            else -> null
        }
    }

    /** Whether the join [step] would give out two columns of one name, or null where nobody knows that here. */
    private fun nameTakenTwice(step: PolarsStep): Boolean? {
        val (left, right) = step.inputVars.map { names(it) ?: return null }
        return (left intersect right).any { "${it}_right" in left || "${it}_right" in right }
    }

    /** The names that the frame [at] can have, or null where nobody knows them here. */
    private fun names(at: String): Set<String>? {
        val step = byVar[at] ?: return null

        fun input(i: Int) = names(step.inputVars[i])
        return when (val node = step.node) {
            is Load -> known[at]
            is Filter, is Sort, is Limit, is Union -> input(0)
            is Join -> {
                val left = input(0) ?: return null
                if (keepsLeftOnly(node)) return left
                val right = input(1) ?: return null
                left + right + (left intersect right).map { "${it}_right" }
            }
            is Aggregate ->
                if (node.distinctAllColumns) input(0) else (node.groupBy + node.aggregations.map { it.name }).toSet()
            is Project -> {
                val own = node.columns.indices.mapNotNull { node.aliases.getOrNull(it) ?: nameIn(node.columns[it]) }
                if (passesAll(node)) input(0)?.plus(own) else own.toSet()
            }
            else -> null
        }
    }

    /** The column that [column] alone reads in the frame [at], or null where nobody knows here which one that is. */
    private fun alone(
        column: String,
        at: String,
    ): Place? {
        val step = byVar[at] ?: return null
        if (has(column, at) != true) return null
        return when (val node = step.node) {
            is Filter, is Sort, is Limit -> alone(column, step.inputVars[0])
            is Join ->
                when (has(column, step.inputVars[0])) {
                    true -> alone(column, step.inputVars[0])
                    false -> alone(column, step.inputVars[1])?.let { Taken(step.varName, 1, it) }
                    null -> null
                }
            is Aggregate -> if (node.distinctAllColumns) alone(column, step.inputVars[0]) else Own(column)
            is Project ->
                if (node.columns.indices.any { node.aliasOf(it) == column }) {
                    Own(column)
                } else {
                    alone(column, step.inputVars[0])
                }
            else -> Own(column)
        }
    }

    /** Whether the frame [at] is a join's, before a SELECT has chosen its columns. */
    private fun joinsBefore(at: String): Boolean {
        val step = byVar[at] ?: return false
        return when (val node = step.node) {
            is Filter, is Sort, is Limit -> joinsBefore(step.inputVars[0])
            is Join -> !keepsLeftOnly(node) || joinsBefore(step.inputVars[0])
            else -> false
        }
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

        /** What Polars calls the column of [e] without an alias: as the first column in it, if it begins with one. */
        fun nameIn(e: Expression): String? =
            when (e) {
                is ColumnRef -> e.column
                is FunctionCall -> if (e.function.name == "nullif") null else e.args.firstOrNull()?.let { nameIn(it) }
                is CaseWhen -> e.branches.firstOrNull()?.let { nameIn(it.second) }
                is Cast -> nameIn(e.expr)
                is InList -> nameIn(e.expr)
                is IsNull -> nameIn(e.expr)
                else -> null
            }
    }
}
