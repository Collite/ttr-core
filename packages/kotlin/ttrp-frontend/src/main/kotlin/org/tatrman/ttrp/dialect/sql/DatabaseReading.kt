// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.ParseTree
import org.antlr.v4.runtime.tree.TerminalNode
import org.tatrman.ttrp.ast.ColumnOfTables
import org.tatrman.ttrp.ast.ReadOtherwise
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TableInText
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.parser.generated.TTRSqlLexer
import org.tatrman.ttrp.parser.generated.TTRSqlParser as P

/**
 * Where a database reads an SQL text otherwise than this dialect. A program's text goes to its database as it is
 * written. Most of these places are words that PostgreSQL has for itself and that are names here: the author gets what
 * PostgreSQL says, and the ports and the origin of the columns say something else.
 *
 * A name is found as PostgreSQL finds it: without quotes it is in lower case, and the SELECTs around a query give their
 * tables to it.
 */
internal class DatabaseReading(
    private val loc: TtrSqlLoc,
    private val reject: (TtrpDiagnosticId, SourceLocation) -> TtrpDiagnostic,
) {
    /** The columns of a table: the [names] that the text gives them, in lower case, and every column of [tables]. */
    private class Columns(
        val names: Set<String>,
        val tables: List<TableInText>,
    )

    /** The tables of a SELECT by the name that it gives them, and the SELECT around it. */
    private class Scope(
        val tables: Map<String, Columns>,
        val outer: Scope?,
    )

    private val ctes = mutableMapOf<String, Columns>()
    private val found = mutableListOf<ReadOtherwise>()

    fun of(
        program: P.FragmentProgramContext,
        tokens: List<Token>,
    ): List<ReadOtherwise> {
        for ((word, next) in tokens.zipWithNext()) {
            val adjacent = next.startIndex == word.stopIndex + 1
            if (word.type == TTRSqlLexer.NEQ2 && next.type == TTRSqlLexer.MINUS && adjacent) {
                say(TtrpDiagnosticId.SQL_033, loc.of(word, next))
            }
        }
        program.withClause()?.cte()?.forEach { cte ->
            query(cte.queryExpression(), null)
            ctes[nameOf(cte.name.text)] = columnsOf(cte.queryExpression())
        }
        query(program.queryExpression(), null)
        return found.sortedBy { it.diagnostic.location.offsetStart }
    }

    private fun query(
        query: P.QueryExpressionContext,
        outer: Scope?,
    ) {
        val scopes =
            query.selectCore().map { core ->
                if (core is P.SelectQueryContext) {
                    select(core, outer)
                } else {
                    walk(core, outer)
                    null
                }
            }
        val given = columnsOf(query).names
        // The rows of a set operation have no table, only the names that the first SELECT gives out.
        query.orderByClause()?.sortKey()?.forEach { key(it.expr(), given, scopes.singleOrNull()) }
    }

    private fun select(
        select: P.SelectQueryContext,
        outer: Scope?,
    ): Scope {
        val items = itemsOf(select)
        items.forEach { table(it) }
        val scope = Scope(items.associate { nameOf(it) to columnsOf(it) }, outer)
        for (item in select.selectList().selectItem().filterIsInstance<P.ExprItemContext>()) {
            walk(item.expr(), scope)
            val alias = item.alias ?: continue
            if (item.AS() == null && isWord(alias, CONDITIONS)) say(TtrpDiagnosticId.SQL_030, loc.of(alias))
        }
        select.fromClause()?.joinClause()?.forEach { walk(it.expr(), scope) }
        select.whereClause()?.let { walk(it, scope) }
        select.groupByClause()?.let { group ->
            val given = columnsOf(select).names
            for (item in group.groupItem()) {
                val call = single(item.expr()) as? P.NamedCallContext
                if (call != null && isWord(call.name, SUBTOTALS)) {
                    say(TtrpDiagnosticId.SQL_034, loc.of(item), postgresOnly = false)
                }
                key(item.expr(), given, scope)
            }
            group.having?.let { walk(it, scope) }
        }
        return scope
    }

    private fun table(item: P.FromItemContext) {
        val ref = item.tableRef()
        if (ref.namePart().isNotEmpty()) return
        val word = ref.identifier()
        if (isWord(word, VALUES)) say(TtrpDiagnosticId.SQL_028, loc.of(word))
        val behind = item.alias != null && item.AS() == null
        if (behind && isWord(word, ONLY)) say(TtrpDiagnosticId.SQL_029, loc.of(word))
    }

    /** An item of `GROUP BY` and `ORDER BY`: a name that the SELECT gives out, in [given], is that column. */
    private fun key(
        key: P.ExprContext,
        given: Set<String>,
        scope: Scope?,
    ) {
        val word = (single(key) as? P.ColumnRefContext)?.takeIf { it.namePart().isEmpty() }?.identifier()
        if (word != null && !isWord(word, VALUES) && nameOf(word.text).lowercase() in given) return
        walk(key, scope)
    }

    private fun walk(
        tree: ParseTree,
        scope: Scope?,
        inCall: Boolean = false,
    ) {
        when (tree) {
            is P.QueryExpressionContext -> query(tree, scope)
            is P.NamedCallContext -> tree.expr().forEach { walk(it, scope, inCall || !isWord(tree.name, GIVES_BACK)) }
            is P.ColumnRefContext -> column(tree, scope.takeUnless { inCall })
            is P.ParamPrimaryContext ->
                say(TtrpDiagnosticId.SQL_032, loc.of(tree), postgresOnly = false, parameter = tree.text.drop(1))
            else -> for (i in 0 until tree.childCount) walk(tree.getChild(i), scope, inCall)
        }
    }

    /** A name alone: a value of PostgreSQL, a column, or else a table of a SELECT and so its whole row. */
    private fun column(
        ref: P.ColumnRefContext,
        scope: Scope?,
    ) {
        if (ref.namePart().isNotEmpty()) return
        val word = ref.identifier()
        if (isWord(word, VALUES)) {
            say(TtrpDiagnosticId.SQL_028, loc.of(word))
            return
        }
        val name = nameOf(word.text)
        val scopes = generateSequence(scope) { it.outer }.toList()
        if (scopes.none { name in it.tables }) return
        val columns = scopes.flatMap { it.tables.values }
        if (columns.any { name.lowercase() in it.names }) return
        val tables = columns.flatMap { it.tables }.distinct()
        say(TtrpDiagnosticId.SQL_031, loc.of(word), column = ColumnOfTables(name.lowercase(), tables))
    }

    private fun say(
        id: TtrpDiagnosticId,
        at: SourceLocation,
        postgresOnly: Boolean = true,
        parameter: String? = null,
        column: ColumnOfTables? = null,
    ) {
        found += ReadOtherwise(reject(id, at), postgresOnly, parameter, column)
    }

    private fun itemsOf(select: P.SelectQueryContext): List<P.FromItemContext> =
        select.fromClause()?.let { from -> listOf(from.fromItem()) + from.joinClause().map { it.fromItem() } }.orEmpty()

    private fun nameOf(item: P.FromItemContext): String {
        val ref = item.tableRef()
        return nameOf((item.alias ?: ref.namePart().lastOrNull() ?: ref.identifier()).text)
    }

    private fun columnsOf(item: P.FromItemContext): Columns {
        val ref = item.tableRef()
        if (ref.namePart().isEmpty()) ctes[nameOf(ref.identifier().text)]?.let { return it }
        val name = (listOf(ref.identifier().text) + ref.namePart().map { it.text }).joinToString(".") { sqlName(it) }
        return Columns(emptySet(), listOf(TableInText(name, loc.of(item))))
    }

    /** What [query] gives out. The first SELECT of a set operation names the columns. */
    private fun columnsOf(query: P.QueryExpressionContext): Columns =
        when (val first = query.selectCore(0)) {
            is P.SelectQueryContext -> columnsOf(first)
            is P.ValuesQueryContext ->
                Columns(
                    first
                        .rowValue(0)
                        .expr()
                        .indices
                        .map { "column${it + 1}" }
                        .toSet(),
                    emptyList(),
                )
            else -> Columns(emptySet(), emptyList())
        }

    private fun columnsOf(select: P.SelectQueryContext): Columns {
        val items = itemsOf(select)
        val names = mutableSetOf<String>()
        val tables = mutableListOf<TableInText>()
        for (item in select.selectList().selectItem()) {
            if (item is P.ExprItemContext) {
                names += givenNames(item)
                continue
            }
            val of = (item as? P.StarQualifiedContext)?.let { nameOf(it.qualifier.text) }
            for (columns in items.filter { of == null || nameOf(it) == of }.map { columnsOf(it) }) {
                names += columns.names
                tables += columns.tables
            }
        }
        return Columns(names, tables)
    }

    /** The name of a column; for an expression without an alias each word of it, for PostgreSQL takes one of them. */
    private fun givenNames(item: P.ExprItemContext): Set<String> {
        item.alias?.let { return setOf(nameOf(it.text).lowercase()) }
        return words(item.expr()) + "case"
    }

    private fun words(tree: ParseTree): Set<String> =
        if (tree is TerminalNode) {
            setOf(nameOf(tree.text).lowercase())
        } else {
            (0 until tree.childCount).flatMap { words(tree.getChild(it)) }.toSet()
        }

    /** A reference or a call that is the whole of [tree]. */
    private fun single(tree: ParseTree): ParseTree? {
        var at = tree
        while (at !is P.ColumnRefContext &&
            at !is P.FunctionCallContext
        ) {
            at = at.takeIf { it.childCount == 1 }?.getChild(0) ?: return null
        }
        return at
    }

    /** The name that PostgreSQL reads in [text]: as it is in double quotes, else in lower case. */
    private fun nameOf(text: String): String = if (text.startsWith('"')) sqlName(text) else text.lowercase()

    /** Whether [name] stands without quotes and is one of [words]. */
    private fun isWord(
        name: P.IdentifierContext,
        words: Set<String>,
    ): Boolean = name.IDENT()?.text?.lowercase() in words

    private companion object {
        /** From PostgreSQL's list of key words: those that are a value without brackets. */
        val VALUES =
            setOf(
                "current_catalog",
                "current_date",
                "current_role",
                "current_schema",
                "current_time",
                "current_timestamp",
                "current_user",
                "localtime",
                "localtimestamp",
                "session_user",
                "system_user",
                "user",
            )

        /** And those that are a condition behind a value. */
        val CONDITIONS = setOf("isnull", "notnull")
        val ONLY = setOf("only")
        val SUBTOTALS = setOf("rollup", "cube")

        /** Functions that take any value and give it back or write it out. Others, as `count`, mean the row they get. */
        val GIVES_BACK =
            setOf("any_value", "coalesce", "concat", "concat_ws", "greatest", "least", "max", "min", "nullif")
    }
}
