// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.parser

import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.RelationArg
import org.tatrman.ttrp.ast.SchemaLiteralArg
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue

/**
 * An argument that an operation does not read is refused. It would be left out without a word, and the rows would be
 * others than the text says: `filter(a > 1, b > 2)` kept what the first condition keeps.
 *
 * This is for the flow form. The fragments have their own texts, and TTR-pandas says the same of its methods.
 */
internal object OpArguments {
    /**
     * What an operation reads: [bare] arguments without a name beside the table at the head of a chain, those that are
     * [named], and of its braces the [values] and the [groups]. [way] shows its form.
     */
    private class Reads(
        val way: String,
        val bare: Int = 0,
        val named: Set<String> = emptySet(),
        val values: Boolean = false,
        val groups: Boolean = false,
    )

    private const val ANY = Int.MAX_VALUE
    private val JOINS = listOf("inner", "left", "right", "full", "cross", "semi", "anti")

    /** A `distinct` has an error of its own. */
    private val OPERATIONS =
        mapOf(
            "load" to Reads("write `load(t)`, or `load(t, schema: s)`", bare = 1, named = setOf("schema")),
            "store" to Reads("write `store(t)`", bare = 1),
            "display" to Reads("write `display(t)`", bare = 1),
            "filter" to Reads("write one condition, `filter(a > 1 and b > 2)`", bare = 1),
            "branch" to Reads("write one condition, `branch(a > 1 and b > 2)`", bare = 1),
            "join" to
                Reads(
                    "write `join(right: t, kind: left, on: left.a = right.b)`",
                    named = setOf("left", "right", "on", "kind", "type"),
                ),
            "aggregate" to Reads("write `aggregate { group by a  n = sum(b) }`", values = true, groups = true),
            "calc" to Reads("write `calc(n = a + b)`; groups are for an `aggregate`", bare = ANY, values = true),
            "union" to Reads("write `union(a, b)`", bare = ANY),
            "intersect" to Reads("write `intersect(left: a, right: b)`", bare = ANY, named = setOf("left", "right")),
            "except" to Reads("write `except(left: a, right: b)`", bare = ANY, named = setOf("left", "right")),
            "sort" to
                Reads(
                    "write `sort(a, b)`; downwards it goes in SQL, `ORDER BY a DESC`",
                    bare = ANY,
                    named = setOf("by"),
                ),
            "select" to Reads("write `select(a, n = b)`", bare = ANY),
            "project" to Reads("write `project(a, b)`", bare = ANY),
            "limit" to Reads("write a whole number, `limit(5)`", bare = 1),
            "latest" to Reads("write `latest(by: day, per: item)`", bare = ANY, named = setOf("by", "per")),
            "within" to Reads("write `within(day, last: days(30))`, or with `from:` and `to:`", bare = 1),
        )

    /** The operations whose arguments are looked at elsewhere, or that have none. */
    private val OTHERS = setOf("distinct", "switch", "values", "pivot")

    /** Those whose names are told elsewhere, or name a column. */
    private val OTHER_NAMES = setOf("calc", "union", "within", "project")

    /** Those whose repeated name is told elsewhere, or is no mistake. */
    private val REPEATED = setOf("load", "calc", "union", "project", "sort")

    /** They name what they read themselves, so their first argument is no table of the chain. A join has `left:`. */
    private val SOURCES = setOf("load", "store", "display", "join")

    /** A step, and in a condition a function: `within(day, last: days(30))` says whether a day lies in a span. */
    private val FUNCTIONS_TOO = setOf("within")

    /** Each argument of these is a table. */
    private val OF_TABLES = setOf("union", "intersect", "except")

    fun check(
        op: OpCall,
        isFirst: Boolean,
        inRecipe: Boolean = false,
    ): List<TtrpDiagnostic> {
        if (op.name !in OPERATIONS && op.name !in OTHERS) return listOf(unknown(op))
        val reads = OPERATIONS[op.name] ?: return emptyList()
        val table = op.args.firstOrNull { it.name == null }?.takeIf { isFirst && op.name !in SOURCES }
        val args = op.args.filter { it !== table }
        val within = stepsWithin(op, table)
        if (within.isNotEmpty()) return within
        return arguments(op, reads, args) + twice(op) + braces(op, reads, inRecipe) +
            listOfNotNull(word(op, args), missing(op, table, args))
    }

    /**
     * A step in the brackets or the braces of another. The graph makes a step of a `load` where a table stands, and of
     * nothing else, so the rows of any other would be read by nobody: `union(filter(b, n > 1))` gave no row of `b`.
     */
    private fun stepsWithin(
        op: OpCall,
        table: Arg?,
    ): List<TtrpDiagnostic> {
        val braces = op.config?.entries.orEmpty()
        val values = braces.filterIsInstance<AssignEntry>().map { it.value }
        return op.args.flatMap { arg ->
            val expr = (arg.value as? ExprArg)?.expr ?: return@flatMap emptyList()
            val isTable = arg === table || isTableOf(op, arg)
            val load = loadIn(expr)?.takeIf { isTable }
            when {
                load != null -> loadWithin(load)
                isTable && expr is FunctionCall && expr.function.value in FUNCTIONS_TOO ->
                    listOf(inner(op.name, expr, isTable = true))
                else -> stepsIn(expr).map { inner(op.name, it, isTable) }
            }
        } + values.flatMap { stepsIn(it) }.map { inner(op.name, it, isTable = false) }
    }

    private fun isTableOf(
        op: OpCall,
        arg: Arg,
    ): Boolean = op.name in OF_TABLES || (op.name == "join" && (arg.name == "left" || arg.name == "right"))

    private fun loadIn(expr: Expression?): FunctionCall? =
        (expr as? FunctionCall)?.takeIf { it.function.value == "load" }

    /** A `load` that is a table reads what one at the head of a chain reads. Its names are told already. */
    private fun loadWithin(load: FunctionCall): List<TtrpDiagnostic> {
        val steps = load.args.flatMap { stepsIn(it) }.map { inner("load", it, isTable = false) }
        val bare = load.args.filterIndexed { i, _ -> load.argNames.getOrNull(i) == null }
        val way = OPERATIONS.getValue("load").way
        return steps.ifEmpty { bare.drop(1).map { error("`load` does not read this", it.location, way) } }
    }

    /** The outermost steps in [expr]. A function of the catalogue has an id of another form, `fn.lower`. */
    private fun stepsIn(expr: Expression): List<FunctionCall> =
        when (expr) {
            is FunctionCall -> if (isStep(expr)) listOf(expr) else expr.args.flatMap { stepsIn(it) }
            is AggregateCall -> expr.args.flatMap { stepsIn(it) }
            is Cast -> stepsIn(expr.expr)
            is CaseWhen ->
                (expr.branches.flatMap { listOf(it.first, it.second) } + listOfNotNull(expr.elseExpr))
                    .flatMap { stepsIn(it) }
            is InList -> (listOf(expr.expr) + expr.items).flatMap { stepsIn(it) }
            is IsNull -> stepsIn(expr.expr)
            else -> emptyList()
        }

    private fun isStep(call: FunctionCall): Boolean {
        val name = call.function.value
        return (name in OPERATIONS || name in OTHERS) && name !in FUNCTIONS_TOO
    }

    private fun inner(
        outer: String,
        step: FunctionCall,
        isTable: Boolean,
    ): TtrpDiagnostic {
        val name = step.function.value
        val then = if (isTable) "write `x` here" else "bring it in with a `join` or a `union`"
        return error(
            "`$name` stands inside `$outer`",
            step.location,
            "give it a line of its own, `x = $name(…)`, and $then",
        )
    }

    /**
     * A word that is no operation, `fliter(…)`. The rows before it would go on as they are. A recipe whose header is
     * written with `=` reads as one too, and nothing of it would be a recipe.
     */
    private fun unknown(op: OpCall): TtrpDiagnostic {
        val setting = op.config?.entries?.firstOrNull()
        if (op.name == "recipe" && setting != null) {
            val way = "write its header with a colon, `key: order.order_number`"
            return error("`recipe` does not read this", setting.location, way)
        }
        val words = (OPERATIONS.keys + OTHERS).sorted().joinToString { "`$it`" }
        return error("`${op.name}` is no operation", op.location, "write one of $words")
    }

    /** Without a number every row would go on, and without `on:` each with each. */
    private fun missing(
        op: OpCall,
        table: Arg?,
        args: List<Arg>,
    ): TtrpDiagnostic? {
        val way = OPERATIONS.getValue(op.name).way
        return when (op.name) {
            "filter", "branch" ->
                error("`${op.name}` has no condition", op.location, way).takeIf { nothing(op, table, args) }
            "limit" -> error("`limit` has no number", op.location, way).takeIf { nothing(op, table, args) }
            "select", "project", "sort" ->
                error("`${op.name}` has no column", op.location, way).takeIf { nothing(op, table, args) }
            "aggregate", "calc" ->
                error("`${op.name}` has no value", op.location, way).takeIf { nothing(op, table, args) }
            "join" ->
                error("`join` has no `on:`", op.location, "write `on: left.a = right.b`, or `kind: cross`")
                    .takeIf { args.none { it.name == "on" || isCross(it) } }
            else -> null
        }
    }

    /** At the head of a chain a lone value is not taken for the table, whose own error comes then. */
    private fun nothing(
        op: OpCall,
        table: Arg?,
        args: List<Arg>,
    ): Boolean {
        val expr = (table?.value as? ExprArg)?.expr
        val isTable = table == null || expr is ColumnRef || (expr is FunctionCall && expr.function.value == "load")
        return args.isEmpty() && op.config?.entries.isNullOrEmpty() && isTable
    }

    private fun isCross(arg: Arg): Boolean =
        (arg.name == "kind" || arg.name == "type") &&
            ((arg.value as? ExprArg)?.expr as? ColumnRef)?.column?.lowercase() == "cross"

    private fun arguments(
        op: OpCall,
        reads: Reads,
        args: List<Arg>,
    ): List<TtrpDiagnostic> {
        val names = args.filter { it.name != null && it.name !in reads.named }.takeIf { op.name !in OTHER_NAMES }
        val bare = args.filter { it.name == null }
        val extra =
            when (op.name) {
                // Of two it is told already.
                "join" -> bare.takeIf { it.size == 1 }.orEmpty()
                // One without a name goes on with the name before it, `per: item, warehouse`.
                "latest" -> args.takeWhile { it.name == null }
                // Without a span it is told already.
                "within" -> bare.drop(reads.bare).takeIf { bare.size < args.size }.orEmpty()
                in OF_TABLES ->
                    (bare + args.filter { it.name in reads.named }).filterNot { isName(it) || isLoaded(it) }
                else -> bare.drop(reads.bare)
            }
        val other = args.filter { it.name == null || it.name in reads.named }.filterNot { isOfItsKind(op, it) }
        return (names.orEmpty() + extra + other).distinct().map { unread(op, it, reads) }
    }

    private fun isName(arg: Arg): Boolean = (arg.value as? ExprArg)?.expr is ColumnRef

    private fun isLoaded(arg: Arg): Boolean = loadIn((arg.value as? ExprArg)?.expr) != null

    /** A relation is a condition of a `join`, and a list of columns with their types the schema of a `load`. */
    private fun isOfItsKind(
        op: OpCall,
        arg: Arg,
    ): Boolean =
        when (arg.value) {
            is RelationArg -> op.name == "join" && arg.name == "on"
            is SchemaLiteralArg -> op.name == "load" && arg.name == "schema"
            else -> true
        }

    private fun unread(
        op: OpCall,
        arg: Arg,
        reads: Reads,
    ): TtrpDiagnostic {
        // It reads an argument of this name, but not this value of it.
        val what = arg.name?.takeIf { it !in reads.named }?.let { "`$it:`" } ?: "this"
        return error("`${op.name}` does not read $what", arg.location, reads.way)
    }

    /** Only the first of two was read. */
    private fun twice(op: OpCall): List<TtrpDiagnostic> {
        if (op.name in REPEATED) return emptyList()
        return op.args
            .filter { it.name != null }
            .groupBy { it.name }
            .values
            .filter { it.size > 1 }
            .map { error("`${op.name}` has `${it[1].name}:` twice", it[1].location, "write it once") }
    }

    /** In a program an aggregate where none is allowed is told already. */
    private fun braces(
        op: OpCall,
        reads: Reads,
        inRecipe: Boolean,
    ): List<TtrpDiagnostic> =
        op.config
            ?.entries
            .orEmpty()
            .filterNot { if (it is GroupByEntry) reads.groups else reads.values }
            .filterNot { !inRecipe && it is AssignEntry && it.value is AggregateCall }
            .map { error("`${op.name}` does not read this", it.location, reads.way) }

    /** A word or a value of an argument that the graph does not know: it would take none, or another. */
    private fun word(
        op: OpCall,
        args: List<Arg>,
    ): TtrpDiagnostic? =
        when (op.name) {
            "join" -> args.firstOrNull { it.name == "kind" || it.name == "type" }?.let { kind(it) }
            "limit" -> args.firstOrNull { it.name == null }?.takeIf { !isWhole(it) }?.let { count(it) }
            else -> null
        }

    private fun kind(arg: Arg): TtrpDiagnostic? {
        val word = ((arg.value as? ExprArg)?.expr as? ColumnRef)?.takeIf { it.port == null }?.column
        if (word?.lowercase() in JOINS) return null
        val said = word?.let { "`$it`" } ?: "this"
        return error("a join has no kind $said", arg.location, "write one of ${JOINS.joinToString { "`$it`" }}")
    }

    private fun count(arg: Arg): TtrpDiagnostic =
        error("`limit` does not read this", arg.location, OPERATIONS.getValue("limit").way)

    private fun isWhole(arg: Arg): Boolean {
        val number = ((arg.value as? ExprArg)?.expr as? Literal)?.value as? LiteralValue.Num
        return number?.raw?.toLongOrNull() != null
    }

    private fun error(
        message: String,
        location: SourceLocation,
        way: String,
    ) = TtrpDiagnostic(TtrpDiagnosticId.PRS_014, Severity.ERROR, message, location, way)
}
