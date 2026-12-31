// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.parser

import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.FunctionCall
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

    fun check(
        op: OpCall,
        isFirst: Boolean,
    ): List<TtrpDiagnostic> {
        if (op.name !in OPERATIONS && op.name !in OTHERS) return listOf(unknown(op))
        val reads = OPERATIONS[op.name] ?: return emptyList()
        val table = op.args.firstOrNull { it.name == null }?.takeIf { isFirst && op.name !in SOURCES }
        val args = op.args.filter { it !== table }
        return arguments(op, reads, args) + twice(op) + braces(op, reads) +
            listOfNotNull(word(op, args), missing(op, table, args))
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
                else -> bare.drop(reads.bare)
            }
        return (names.orEmpty() + extra).map { unread(op, it, reads.way) }
    }

    private fun unread(
        op: OpCall,
        arg: Arg,
        way: String,
    ): TtrpDiagnostic {
        val what = arg.name?.let { "`$it:`" } ?: "this"
        return error("`${op.name}` does not read $what", arg.location, way)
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

    /** An aggregate where none is allowed is told already. */
    private fun braces(
        op: OpCall,
        reads: Reads,
    ): List<TtrpDiagnostic> =
        op.config
            ?.entries
            .orEmpty()
            .filterNot { if (it is GroupByEntry) reads.groups else reads.values }
            .filterNot { it is AssignEntry && it.value is AggregateCall }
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
