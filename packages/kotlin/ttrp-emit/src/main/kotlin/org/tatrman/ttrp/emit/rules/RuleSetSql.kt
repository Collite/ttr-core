// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.rules

import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.functions.RoundingOperators
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.rules.BecausePart
import org.tatrman.ttrp.rules.CheckedBinding
import org.tatrman.ttrp.rules.CheckedCellTest
import org.tatrman.ttrp.rules.CheckedInput
import org.tatrman.ttrp.rules.CheckedOutcome
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.CheckedTest
import org.tatrman.ttrp.rules.RuleExpr
import org.tatrman.ttrp.rules.RuleMode
import org.tatrman.ttrp.rules.RuleType
import org.tatrman.ttrp.rules.SummaryKind

/** Where the island reads the candidates: [from] is anything a FROM takes (a table's name, or a query in brackets). */
data class RuleCandidates(
    val from: String,
    val key: List<String>,
)

/** What an input of a rule set is connected to. */
sealed interface RuleInputBinding {
    /**
     * Rows keyed by the candidate: [key] names, for each key column of the candidates in turn, the column of [from] that
     * holds it; [columns] names the column of [from] behind each column of the input's schema, and behind an input
     * declared as one value under that input's own name.
     */
    data class Rows(
        val from: String,
        val key: List<String>,
        val columns: Map<String, String>,
    ) : RuleInputBinding

    /** One value for every candidate, as SQL: a bound parameter (`:tolerance`) or a constant. Null = never set. */
    data class Value(
        val sql: String,
    ) : RuleInputBinding
}

/** Why a candidate has no verdict (`ttr_refused`); `ttr_refused_names` says which input, named value or table. */
object RuleRefusal {
    /** No value for an input declared as one value. */
    const val MISSING_INPUT = "missing_input"

    /** No row of an `exclusive` table takes the candidate, and the table has no `else`. */
    const val NO_ROW = "no_row"

    /**
     * Several rows where one is meant: `the` over more than one member, several rows for an input declared as one value,
     * or two rows or more of an `exclusive` table that take the candidate. The name says which.
     */
    const val TWO_ROWS = "two_rows"
}

/**
 * A candidate gives the first of these that it has, with every name it has it for. Several rows of an input or a named
 * value come before the tables, which may only have failed because of it; the word is the same.
 */
private enum class Refusal(
    val word: String,
) {
    MISSING_INPUT(RuleRefusal.MISSING_INPUT),
    SEVERAL_GIVEN(RuleRefusal.TWO_ROWS),
    NO_ROW(RuleRefusal.NO_ROW),
    TWO_ROWS(RuleRefusal.TWO_ROWS),
}

/**
 * Lowers a rule set to one SELECT over its candidates: the key columns, `route`, `because`, the values its rows set,
 * `ttr_refused`, `ttr_refused_names` and `ttr_explain`. One row per candidate; a `mode: all` table gives one per matching row.
 *
 * The text is for DuckDB, which decides every recipe and every step of a workflow. PostgreSQL reads the same but for
 * one step, from a float to a decimal, so the text keeps to what both read alike: every declared column is cast to its
 * type, a whole number to `BIGINT`, computed decimals to a stated scale, and a quotient to six places. What SQL
 * would do with a missing value is spelled out where a rule set is stricter: a sum over a missing member is missing.
 *
 * It is a chain of CTEs. Each adds the columns that need only the ones before it, so an expression never names a column
 * of its own SELECT list. `MATERIALIZED` is what keeps a value from being computed twice: without it PostgreSQL copies
 * an expression to each place that reads it, and a chain of named values doubles the plan at every link. Generated names
 * are short, so PostgreSQL never cuts one.
 */
object RuleSetSql {
    /** The statement of [ruleSet] for [engine]: DuckDB, or PostgreSQL, which our tests ask for a second opinion. */
    fun lower(
        ruleSet: CheckedRuleSet,
        candidates: RuleCandidates,
        inputs: Map<String, RuleInputBinding>,
        engine: SqlDialect = SqlDialect.DUCKDB,
    ): String {
        require(engine == SqlDialect.DUCKDB || engine == SqlDialect.POSTGRESQL) { "no rule set is written for $engine" }
        val unbound = ruleSet.inputs.map { it.name } - inputs.keys
        require(unbound.isEmpty()) { "inputs of `${ruleSet.name}` connected to nothing: $unbound" }
        require(candidates.key.isNotEmpty()) { "the candidates of `${ruleSet.name}` have no key" }
        return Island(ruleSet, candidates, inputs, engine).sql()
    }

    /**
     * One expression alone, over no candidates: an input that is one value is the named parameter `:<name>`, and a set
     * is a relation of its input's name with its columns. It means what it means in a rule set.
     */
    fun scalar(
        expr: RuleExpr,
        inputs: List<CheckedInput>,
    ): String {
        val nothing =
            CheckedRuleSet(
                name = "",
                inputs = inputs,
                bindings = emptyList(),
                mode = RuleMode.FIRST,
                rows = emptyList(),
                otherwise = null,
                values = emptyMap(),
                fingerprint = "",
                uses = emptySet(),
                location = org.tatrman.ttrp.ast.SourceLocation.UNKNOWN,
            )
        // An island refuses a candidate for which `the` finds several; alone, that would read as null.
        require(summaries(expr).none { it.kind == SummaryKind.THE }) { "the one value of a set is an input, not SQL" }
        val sets =
            inputs.filter { it.isSet }.associate { i ->
                i.name to
                    RuleInputBinding.Rows(
                        quote(i.name),
                        emptyList(),
                        i.columns
                            .orEmpty()
                            .keys
                            .associateWith { it },
                    )
            }
        return Island(nothing, RuleCandidates("", emptyList()), sets, SqlDialect.DUCKDB).scalar(expr, sets)
    }

    fun sqlType(t: RuleType): String =
        when (t.column.kind) {
            ColumnType.Kind.TEXT -> "TEXT"
            ColumnType.Kind.BIGINT -> "BIGINT"
            ColumnType.Kind.DECIMAL -> "DECIMAL(${t.column.precision},${t.column.scale})"
            ColumnType.Kind.FLOAT -> "DOUBLE PRECISION"
            ColumnType.Kind.BOOL -> "BOOLEAN"
            ColumnType.Kind.DATE -> "DATE"
            ColumnType.Kind.TIMESTAMP -> "TIMESTAMP"
            else -> error("no rule set has a $t")
        }

    internal fun quote(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    internal fun text(value: String) = "'" + value.replace("'", "''") + "'"
}

/** JSON text, written here and by the engines after one rule: the short forms, and a space for any other control. */
internal object RuleJson {
    val CONTROL = (1..31) - listOf(9, 10, 13)

    fun text(value: String): String =
        value
            .map { if (it.code in CONTROL) ' ' else it }
            .joinToString("")
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
            .let { "\"$it\"" }

    /** SQL of the same for the text [sql], without the quotes; [control] is SQL of the [CONTROL] characters. */
    fun escaped(
        sql: String,
        control: String,
    ): String =
        listOf("'\\'" to "'\\\\'", "'\"'" to "'\\\"'", "chr(10)" to "'\\n'", "chr(13)" to "'\\r'", "chr(9)" to "'\\t'")
            .fold(
                "translate($sql, $control, repeat(' ', ${CONTROL.size}))",
            ) { x, (from, to) -> "replace($x, $from, $to)" }
}

/** The chain of CTEs, built a column at a time. */
private class Stages(
    first: List<String>,
    private val from: String,
    others: List<String>,
) {
    /** The start of the names of the chain; none of the names it reads from may be one of them. */
    private val s =
        generateSequence("s") { "${it}_" }.first { s ->
            val own = Regex("\\b$s\\d+\\b", RegexOption.IGNORE_CASE)
            (others + from).none { own.containsMatchIn(it) }
        }
    private val done = mutableListOf<String>()
    private var open = first.toMutableList()
    private val openNames = mutableSetOf<String>()
    private var next = 0

    /** Adds the column [sql], which may name earlier columns as `p.<column>`; returns its name. */
    fun add(sql: String): String {
        if (openNames.isEmpty() &&
            done.isEmpty() &&
            open.isNotEmpty() ||
            NAMES.findAll(sql).any { it.groupValues[1] in openNames }
        ) {
            close()
        }
        val name = "c${next++}"
        open += "$sql AS $name"
        openNames += name
        return name
    }

    private fun close() {
        val source = if (done.isEmpty()) "$from p" else "$s${done.size - 1} p"
        val star = if (done.isEmpty()) emptyList() else listOf("p.*")
        done +=
            "$s${done.size} AS MATERIALIZED (\n  SELECT ${(star + open).joinToString(
                ",\n         ",
            )}\n  FROM $source\n)"
        open = mutableListOf()
        openNames.clear()
    }

    /** The finished WITH list, and the name of its last member. */
    fun finish(): Pair<String, String> {
        if (open.isNotEmpty()) close()
        return done.joinToString(",\n") to "$s${done.size - 1}"
    }

    private companion object {
        val NAMES = Regex("""\bp\.(c\d+)\b""")
    }
}

private class Island(
    private val ruleSet: CheckedRuleSet,
    private val candidates: RuleCandidates,
    private val bindings: Map<String, RuleInputBinding>,
    private val engine: SqlDialect,
) {
    private val keys = candidates.key.indices.map { "k$it" }
    private val stages =
        Stages(
            candidates.key.mapIndexed { i, k -> "p.${RuleSetSql.quote(k)} AS k$i" },
            candidates.from,
            bindings.values.filterIsInstance<RuleInputBinding.Rows>().map { it.from },
        )

    /** (the column that says so, the reason, the name) for each way a candidate can be refused. */
    private val refusals = mutableListOf<Triple<String, Refusal, String>>()

    /** The named values and the tables of the explanation so far, each as SQL of its JSON text. */
    private val named = mutableListOf<String>()
    private val tables = mutableListOf<String>()

    /** A set input as an inner rule set or this one sees it: the rows behind it. */
    private inner class Scope(
        val ruleSet: CheckedRuleSet,
        val sets: Map<String, RuleInputBinding.Rows>,
        /** `` or `risk.`: how a refusal names what is inside a used rule set. */
        val prefix: String,
    ) {
        /** The SQL of every input declared as one value, and of every named value so far. */
        val columns = mutableMapOf<String, String>()
        val used = mutableMapOf<String, Verdict>()

        /** The SQL of an input that is no column of the candidates. */
        val given = mutableMapOf<String, String>()
        var set: CheckedInput? = null

        fun input(name: String) = ruleSet.inputs.single { it.name == name }
    }

    /** The columns of a decided rule set. */
    private class Verdict(
        val route: String,
        val because: String,
        val values: Map<String, String>,
    )

    fun scalar(
        e: RuleExpr,
        sets: Map<String, RuleInputBinding.Rows>,
    ): String {
        val scope = Scope(ruleSet, sets, prefix = "")
        ruleSet.inputs.filterNot { it.isSet }.forEach { scope.given[it.name] = declared(it.type!!, ":${it.name}") }
        return shared(e.type, expr(e, scope))
    }

    fun sql(): String {
        val scope =
            Scope(
                ruleSet,
                ruleSet.inputs.filter { it.isSet }.associate { it.name to rowsOf(it) },
                prefix = "",
            )
        ruleSet.inputs.filterNot { it.isSet }.forEach { scope.columns[it.name] = value(it) }
        bind(scope)
        val fired = matches(scope)
        guard(scope, fired)
        tables += table(scope, fired)
        val groups =
            Refusal.entries
                .map { reason ->
                    refusals.filter { it.second == reason }
                }.filter { it.isNotEmpty() }

        fun refusal(then: (List<Triple<String, Refusal, String>>) -> String) =
            if (groups.isEmpty()) {
                "CAST(NULL AS TEXT)"
            } else {
                groups.joinToString(" ", "CASE ", " END") { group ->
                    "WHEN ${group.joinToString(" OR ") { "p.${it.first}" }} THEN ${then(group)}"
                }
            }
        val refused = refusal { RuleSetSql.text(it.first().second.word) }
        val names =
            refusal { group ->
                val each = group.joinToString(", ") { "CASE WHEN p.${it.first} THEN ${RuleSetSql.text(it.third)} END" }
                "concat_ws(', ', $each)"
            }
        val refusedColumn = stages.add(refused)
        val namesColumn = stages.add(names)
        val explained = stages.add(explanation())
        return if (ruleSet.mode == RuleMode.ALL) {
            every(scope, fired, refusedColumn, namesColumn, explained)
        } else {
            one(scope, fired, refusedColumn, namesColumn, explained)
        }
    }

    private fun one(
        scope: Scope,
        fired: List<String>,
        refused: String,
        names: String,
        explained: String,
    ): String {
        val row = stages.add("CASE WHEN p.$refused IS NULL THEN ${firstOf(fired)} END")
        val (with, last) = stages.finish()
        return "WITH $with\nSELECT ${verdictColumns(
            scope,
            "p.$row",
            refused,
            names,
            explained,
        )}\nFROM $last p\nORDER BY ${order()}"
    }

    /** `mode: all`: a row of the output per row that matches; the `else`, or nothing, when none does. */
    private fun every(
        scope: Scope,
        fired: List<String>,
        refused: String,
        names: String,
        explained: String,
    ): String {
        val any = if (fired.isEmpty()) "FALSE" else fired.joinToString(" OR ") { "p.$it" }
        val (with, last) = stages.finish()
        val numbers = (0..fired.size).joinToString(", ") { "($it)" }
        val matching = fired.mapIndexed { i, c -> "WHEN ${i + 1} THEN p.$c" }.joinToString(" ")
        val otherwise = "WHEN 0 THEN NOT ($any)"
        val on = "CASE WHEN p.$refused IS NOT NULL THEN r.n = 0 ELSE CASE r.n $otherwise $matching END END"
        val row = "CASE WHEN p.$refused IS NOT NULL THEN NULL WHEN r.n = 0 THEN ${fired.size + 1} ELSE r.n END"
        return "WITH $with\nSELECT ${verdictColumns(scope, row, refused, names, explained)}\n" +
            "FROM $last p JOIN (VALUES $numbers) AS r(n) ON $on\nORDER BY ${order()}, r.n"
    }

    private fun order() = keys.joinToString(", ") { "p.$it" }

    private fun verdictColumns(
        scope: Scope,
        row: String,
        refused: String,
        names: String,
        explained: String,
    ): String {
        val columns = mutableListOf<String>()
        candidates.key.forEachIndexed { i, k -> columns += "p.k$i AS ${RuleSetSql.quote(k)}" }
        columns += "${pick(scope, row, RuleType.TEXT) { RuleSetSql.text(it.route) }} AS route"
        columns += "${pick(scope, row, RuleType.TEXT) { because(it, scope) }} AS because"
        for ((name, type) in scope.ruleSet.values) {
            columns +=
                "${pick(
                    scope,
                    row,
                    type,
                ) { o -> o.values[name]?.let { expr(it, scope) } }} AS ${RuleSetSql.quote(name)}"
        }
        columns += "p.$refused AS ttr_refused"
        columns += "p.$names AS ttr_refused_names"
        columns += "p.$explained AS ttr_explain"
        return columns.joinToString(",\n       ")
    }

    // ---- inputs ----

    private fun rowsOf(input: CheckedInput): RuleInputBinding.Rows {
        val b = bindings.getValue(input.name)
        require(
            b is RuleInputBinding.Rows,
        ) { "`${input.name}` of `${ruleSet.name}` is a set and is connected to one value" }
        val columns = input.columns.orEmpty().keys - b.columns.keys
        require(columns.isEmpty()) { "columns of `${input.name}` of `${ruleSet.name}` connected to nothing: $columns" }
        require(
            b.key.size == candidates.key.size,
        ) { "`${input.name}` of `${ruleSet.name}` is not keyed like the candidates" }
        return b
    }

    private fun value(input: CheckedInput): String {
        val type = requireNotNull(input.type)
        val declared = RuleSetSql.sqlType(type)
        return when (val b = bindings.getValue(input.name)) {
            is RuleInputBinding.Value -> {
                val column = stages.add("CAST(${b.sql} AS $declared)")
                refuse("p.$column IS NULL", Refusal.MISSING_INPUT, input.name)
                column
            }
            is RuleInputBinding.Rows -> {
                val source = "${b.from} r WHERE ${keyed(b)}"
                val count = stages.add("(SELECT count(*) FROM $source)")
                val column =
                    RuleSetSql.quote(
                        requireNotNull(b.columns[input.name]) { "`${input.name}` names no column" },
                    )
                val read = declared(type, "r.$column")
                val value = stages.add("CASE WHEN p.$count = 1 THEN (SELECT $read FROM $source LIMIT 1) END")
                refuse("p.$count = 0", Refusal.MISSING_INPUT, input.name)
                refuse("p.$count > 1", Refusal.SEVERAL_GIVEN, input.name)
                value
            }
        }
    }

    private fun refuse(
        sql: String,
        reason: Refusal,
        name: String,
    ) {
        refusals += Triple(stages.add("($sql)"), reason, name)
    }

    private fun keyed(b: RuleInputBinding.Rows) =
        b.key
            .mapIndexed { i, k -> "r.${RuleSetSql.quote(k)} = p.k$i" }
            .joinToString(" AND ")
            .ifEmpty { "TRUE" }

    /** A column of the data in its declared type; a closed list's missing value is its member `unknown`. */
    private fun declared(
        type: RuleType,
        column: String,
    ): String {
        val cast = "CAST($column AS ${RuleSetSql.sqlType(type)})"
        return if (type.closedList == null) cast else "COALESCE($cast, 'unknown')"
    }

    // ---- named values ----

    private fun bind(scope: Scope) {
        for (b in scope.ruleSet.bindings) {
            when (b) {
                is CheckedBinding.Value -> {
                    onlyOne(b.expr, scope, b.name)
                    val column = stages.add(expr(b.expr, scope))
                    scope.columns[b.name] = column
                    explain(scope.prefix + b.name, "p.$column", b.expr.type)
                }
                is CheckedBinding.Use -> {
                    val inner =
                        Scope(
                            b.ruleSet,
                            b.sets.mapValues { (_, own) -> scope.sets.getValue(own) },
                            "${scope.prefix}${b.name}.",
                        )
                    for ((name, value) in b.values) {
                        val type = requireNotNull(inner.input(name).type)
                        inner.columns[name] = stages.add(declared(type, expr(value, scope)))
                    }
                    bind(inner)
                    val verdict = verdict(inner)
                    scope.used[b.name] = verdict
                    explain(scope.prefix + b.name, "p.${verdict.route}", RuleType.TEXT)
                }
            }
        }
    }

    /** A candidate is refused where `the` meets more than one member; the reason names the named value. */
    private fun onlyOne(
        e: RuleExpr,
        scope: Scope,
        name: String,
    ) {
        val over = summaries(e).filter { it.kind == SummaryKind.THE }.map { it.set }.distinct()
        if (over.isEmpty()) return
        val several =
            over.joinToString(" OR ") { set ->
                val rows = scope.sets.getValue(set)
                "(SELECT count(*) FROM ${rows.from} r WHERE ${keyed(rows)}) > 1"
            }
        refuse(several, Refusal.SEVERAL_GIVEN, scope.prefix + name)
    }

    private fun verdict(scope: Scope): Verdict {
        val fired = matches(scope)
        guard(scope, fired)
        tables += table(scope, fired)
        val row = "p." + stages.add(firstOf(fired))
        return Verdict(
            route = stages.add(pick(scope, row, RuleType.TEXT) { RuleSetSql.text(it.route) }),
            because = stages.add(pick(scope, row, RuleType.TEXT) { because(it, scope) }),
            values =
                scope.ruleSet.values.mapValues { (name, type) ->
                    stages.add(pick(scope, row, type) { o -> o.values[name]?.let { expr(it, scope) } })
                },
        )
    }

    // ---- the table ----

    /** One column per row: whether the row matches. Never null. */
    private fun matches(scope: Scope): List<String> =
        scope.ruleSet.rows.map { row ->
            val tests = row.tests.map { holds(it, scope) }
            stages.add(if (tests.isEmpty()) "TRUE" else tests.joinToString(" AND ") { "($it)" })
        }

    private fun holds(
        t: CheckedTest,
        scope: Scope,
    ): String =
        when (t) {
            is CheckedTest.Condition -> "(${expr(t.expr, scope)}) IS TRUE"
            is CheckedTest.Cell -> "(${any(t.any, expr(t.column, scope), scope)}) IS TRUE"
        }

    /** How a refusal and the explanation name the table of [scope]: a used rule set's by the named value. */
    private fun nameOf(scope: Scope) = scope.prefix.removeSuffix(".").ifEmpty { scope.ruleSet.name }

    /**
     * An `exclusive` table decides only when exactly one row matches; every table that has not is named, one that uses
     * another as well as the one it uses.
     */
    private fun guard(
        scope: Scope,
        fired: List<String>,
    ) {
        if (scope.ruleSet.mode != RuleMode.EXCLUSIVE) return
        val count = stages.add("(${fired.joinToString(" + ") { "CASE WHEN p.$it THEN 1 ELSE 0 END" }})")
        if (scope.ruleSet.otherwise == null) {
            refuse("p.$count = 0", Refusal.NO_ROW, nameOf(scope))
        }
        refuse("p.$count > 1", Refusal.TWO_ROWS, nameOf(scope))
    }

    // ---- the explanation ----

    private fun explain(
        name: String,
        sql: String,
        type: RuleType?,
    ) {
        named += "${RuleSetSql.text("{\"name\":${RuleJson.text(name)},\"value\":")} || ${json(sql, type)} || '}'"
    }

    private fun explanation(): String {
        fun list(items: List<String>) = items.joinToString(" || ',' || ").ifEmpty { "''" }
        return "'{\"bindings\":[' || ${list(named)} || '],\"tables\":[' || ${list(tables)} || ']}'"
    }

    /** Every row of a table: whether it fired and, when it did not match, its first cell that failed and the value met. */
    private fun table(
        scope: Scope,
        fired: List<String>,
    ): String {
        val rows =
            scope.ruleSet.rows.mapIndexed { i, row ->
                fun said(rest: String) = "{\"row\":${i + 1},\"fired\":$rest"
                val no = RuleSetSql.text(said("false}"))
                val above = if (scope.ruleSet.mode == RuleMode.FIRST) fired.take(i) else emptyList()
                val arms = mutableListOf<String>()
                // A row that matches below the one that fired has no cell to show.
                if (above.isNotEmpty()) {
                    arms +=
                        "WHEN p.${fired[i]} AND (${above.joinToString(" OR ") { "p.$it" }}) THEN $no"
                }
                arms += "WHEN p.${fired[i]} THEN ${RuleSetSql.text(said("true}"))}"
                val cells =
                    row.tests.map { t ->
                        val (name, text) =
                            when (t) {
                                is CheckedTest.Condition -> t.text to "true"
                                is CheckedTest.Cell -> t.name to t.text
                            }
                        val value = if (t is CheckedTest.Cell) t.column else (t as CheckedTest.Condition).expr
                        val failed = ",\"failed\":{\"column\":${RuleJson.text(
                            name,
                        )},\"test\":${RuleJson.text(text)},\"actual\":"
                        "${RuleSetSql.text(said("false$failed"))} || ${json(expr(value, scope), value.type)} || '}}'"
                    }
                row.tests.dropLast(1).forEachIndexed {
                    c,
                    t,
                    ->
                    arms += "WHEN NOT (${holds(t, scope)}) THEN ${cells[c]}"
                }
                "CASE ${arms.joinToString(" ")} ELSE ${cells.lastOrNull() ?: no} END"
            }
        val head =
            "{\"table\":${RuleJson.text(
                nameOf(scope),
            )},\"mode\":${RuleJson.text(scope.ruleSet.mode.spelling)},\"rows\":["
        return "${RuleSetSql.text(head)} || ${rows.joinToString(" || ',' || ")} || ']}'"
    }

    /** A value as JSON text, the same on both engines: numbers as a reason prints them, dates and texts in quotes. */
    private fun json(
        sql: String,
        type: RuleType?,
    ): String {
        val text = shown(sql, type)
        return when (type?.column?.kind) {
            ColumnType.Kind.TEXT -> "COALESCE('\"' || ${RuleJson.escaped(text, control)} || '\"', 'null')"
            ColumnType.Kind.DATE, ColumnType.Kind.TIMESTAMP -> "COALESCE('\"' || $text || '\"', 'null')"
            // A reason with such a number ends the statement; an explanation must not.
            ColumnType.Kind.FLOAT ->
                "CASE WHEN $sql IS NULL THEN 'null' WHEN abs($sql) < 1e25 THEN $text ELSE '\"out of range\"' END"
            else -> "COALESCE($text, 'null')"
        }
    }

    /** The control characters that JSON has no short form for. */
    private val control by lazy {
        "p." + stages.add("(${RuleJson.CONTROL.joinToString(" || ") { "chr($it)" }})")
    }

    private fun any(
        tests: List<CheckedCellTest>,
        column: String,
        scope: Scope,
    ): String =
        tests.joinToString(" OR ") { t ->
            when (t) {
                is CheckedCellTest.Missing -> "$column IS NULL"
                is CheckedCellTest.Compare -> "$column ${t.op} ${expr(t.value, scope)}"
                is CheckedCellTest.Range ->
                    "($column ${if (t.fromIncluded) ">=" else ">"} ${expr(t.from, scope)} AND " +
                        "$column ${if (t.toIncluded) "<=" else "<"} ${expr(t.to, scope)})"
                is CheckedCellTest.Not -> {
                    // Under two nots a missing value would come out as a match, so it is kept out by name.
                    val present = if (t.any.any { it is CheckedCellTest.Not }) "$column IS NOT NULL AND " else ""
                    "(${present}NOT (${any(t.any, column, scope)}))"
                }
            }
        }

    /** The number of the first matching row; one more than the last is the `else`, also when there is none. */
    private fun firstOf(fired: List<String>): String =
        if (fired.isEmpty()) {
            "1"
        } else {
            "CASE " + fired.mapIndexed { i, c -> "WHEN p.$c THEN ${i + 1}" }.joinToString(" ") +
                " ELSE ${fired.size + 1} END"
        }

    /** [of] the outcome whose row number is [row], in the type every row shares. */
    private fun pick(
        scope: Scope,
        row: String,
        type: RuleType,
        of: (CheckedOutcome) -> String?,
    ): String {
        val outcomes = scope.ruleSet.rows.map { it.outcome } + listOfNotNull(scope.ruleSet.otherwise)
        val declared = RuleSetSql.sqlType(type)
        val arms = outcomes.mapIndexedNotNull { i, o -> of(o)?.let { "WHEN ${i + 1} THEN CAST($it AS $declared)" } }
        return if (arms.isEmpty()) "CAST(NULL AS $declared)" else "CASE $row ${arms.joinToString(" ")} END"
    }

    private fun because(
        o: CheckedOutcome,
        scope: Scope,
    ): String? =
        o.because.takeIf { it.isNotEmpty() }?.joinToString(" || ") { part ->
            when (part) {
                is BecausePart.Text -> RuleSetSql.text(part.text)
                is BecausePart.Fill -> "COALESCE(${shown(expr(part.value, scope), part.value.type)}, '')"
            }
        }

    /** A value inside a reason: a decimal with its declared places, a float with four, a missing value as nothing. */
    private fun shown(
        sql: String,
        type: RuleType?,
    ): String =
        when (type?.column?.kind) {
            ColumnType.Kind.TEXT -> sql
            ColumnType.Kind.FLOAT -> "CAST(${toDecimal(sql, "DECIMAL(38,$FLOAT_PLACES)", FLOAT_PLACES)} AS TEXT)"
            else -> "CAST($sql AS TEXT)"
        }

    // ---- expressions ----

    private fun expr(
        e: RuleExpr,
        scope: Scope,
    ): String =
        when (e) {
            is RuleExpr.Const -> constant(e)
            is RuleExpr.Input -> scope.given[e.name] ?: "p.${scope.columns.getValue(e.name)}"
            is RuleExpr.Binding -> "p.${scope.columns.getValue(e.name)}"
            is RuleExpr.Used -> {
                val v = scope.used.getValue(e.binding)
                "p." +
                    when (e.output) {
                        "route" -> v.route
                        "because" -> v.because
                        else -> v.values.getValue(e.output)
                    }
            }
            is RuleExpr.Member -> {
                val set = requireNotNull(scope.set) { "a member outside a set" }
                declared(
                    e.type,
                    "r.${RuleSetSql.quote(
                        scope.sets
                            .getValue(set.name)
                            .columns
                            .getValue(e.column),
                    )}",
                )
            }
            is RuleExpr.Op -> operator(e, scope)
            is RuleExpr.Call -> call(e, scope)
            is RuleExpr.Case ->
                shared(
                    e.type,
                    "CASE " +
                        e.branches.joinToString(" ") { (w, t) -> "WHEN ${expr(w, scope)} THEN ${expr(t, scope)}" } +
                        (e.otherwise?.let { " ELSE ${expr(it, scope)}" } ?: "") + " END",
                )
            is RuleExpr.In ->
                "(${expr(
                    e.value,
                    scope,
                )} ${if (e.negated) "NOT IN" else "IN"} (${e.items.joinToString(", ") { expr(it, scope) }}))"
            is RuleExpr.IsNull -> "(${expr(e.value, scope)} IS ${if (e.negated) "NOT " else ""}NULL)"
            is RuleExpr.Summary -> summary(e, scope)
        }

    /** Branches of several scales in the one type they share, so that a reason shows the same places on both engines. */
    private fun shared(
        type: RuleType?,
        sql: String,
    ): String = if (type == null) sql else "CAST($sql AS ${RuleSetSql.sqlType(type)})"

    /**
     * A float as a number of the type [type] with [digits] after the point. It is read by its first 15 digits, as in a
     * recipe: 2050.70 * 1.15 is 2358.305 and not 2358.3049999999994. DuckDB has a step of its own for that, and
     * PostgreSQL's cast reads no more of them.
     */
    private fun toDecimal(
        sql: String,
        type: String,
        digits: Int,
    ): String {
        val number =
            if (engine == SqlDialect.DUCKDB) {
                RoundingOperators.asDecimal(sql, digits)
            } else {
                "CASE WHEN ABS($sql) < ${RoundingOperators.exactFrom(digits)} THEN CAST($sql AS DECIMAL(38,12)) " +
                    "ELSE ${byItsText(sql)} END"
            }
        return "CAST($number AS $type)"
    }

    /**
     * Every digit of a float. The quotient of two decimals takes them for its six places, and not the 15 of
     * [toDecimal]: those are for a float, and this is a decimal with an exact value behind it. Both engines give the
     * same for it by this text.
     */
    private fun byItsText(sql: String) = "CAST(CAST($sql AS TEXT) AS DECIMAL(38,12))"

    /** A decimal operand in full width: DuckDB computes up to 18 digits in 64 bits, and an overflow ends the statement. */
    private fun wide(
        e: RuleExpr,
        sql: String,
    ): String {
        val column = e.type?.column
        return if (column?.kind == ColumnType.Kind.DECIMAL) "CAST($sql AS DECIMAL(38,${column.scale ?: 0}))" else sql
    }

    private fun constant(e: RuleExpr.Const): String {
        val value = e.text ?: return "NULL"
        return when (e.type?.column?.kind) {
            ColumnType.Kind.TEXT -> RuleSetSql.text(value)
            ColumnType.Kind.BOOL -> value.uppercase()
            ColumnType.Kind.DATE -> "DATE ${RuleSetSql.text(value)}"
            ColumnType.Kind.TIMESTAMP -> "TIMESTAMP ${RuleSetSql.text(value)}"
            ColumnType.Kind.BIGINT -> "CAST($value AS BIGINT)"
            else -> value
        }
    }

    private fun operator(
        e: RuleExpr.Op,
        scope: Scope,
    ): String {
        val args = e.args.map { expr(it, scope) }
        return when (e.op) {
            "not" -> "(NOT ${args[0]})"
            "neg" -> "(- ${args[0]})"
            "and", "or" -> "(${args[0]} ${e.op.uppercase()} ${args[1]})"
            "+", "-", "*" -> {
                val (a, b) = e.args.zip(args) { x, sql -> wide(x, sql) }
                "CAST($a ${e.op} $b AS ${RuleSetSql.sqlType(e.type)})"
            }
            // Division is where the two engines part (whole numbers, decimals, zero): one spelling for all of it.
            "/" ->
                "CAST(${args[0]} AS DOUBLE PRECISION) / NULLIF(CAST(${args[1]} AS DOUBLE PRECISION), 0)".let {
                    if (e.type == RuleType.FLOAT) "($it)" else "CAST(${byItsText(it)} AS ${RuleSetSql.sqlType(e.type)})"
                }
            else -> "(${args[0]} ${e.op} ${args[1]})"
        }
    }

    private fun call(
        e: RuleExpr.Call,
        scope: Scope,
    ): String {
        val args = e.args.map { expr(it, scope) }
        return when (e.function) {
            "concat" -> "(${args.joinToString(" || ")})" // a missing part makes the text missing, as any operation does
            "coalesce" -> shared(e.type, "COALESCE(${args.joinToString(", ")})")
            "ceil" -> "CAST(CEIL(${args[0]}) AS BIGINT)"
            "round" -> {
                val type = requireNotNull(e.type)
                if (e.args[0].type == RuleType.FLOAT) {
                    toDecimal(args[0], RuleSetSql.sqlType(type), type.column.scale ?: 0)
                } else {
                    "CAST(${args[0]} AS ${RuleSetSql.sqlType(type)})"
                }
            }
            "length" -> "CAST(LENGTH(${args[0]}) AS BIGINT)"
            // DuckDB counts a start below 1 from the end and PostgreSQL from before the text; a length below 0 fails there.
            "substring" -> {
                val from = atLeast(1, e.args[1], args[1])
                val length = e.args.getOrNull(2)?.let { ", " + atLeast(0, it, args[2]) } ?: ""
                "SUBSTRING(${args[0]}, $from$length)"
            }
            else -> "${e.function.uppercase()}(${args.joinToString(", ")})"
        }
    }

    /** The checker has refused a constant below [least]; a computed value is raised to it, and a missing one stays so. */
    private fun atLeast(
        least: Int,
        e: RuleExpr,
        sql: String,
    ): String =
        if (e is RuleExpr.Const) {
            "CAST($sql AS INTEGER)"
        } else {
            "CAST(CASE WHEN $sql < $least THEN $least ELSE $sql END AS INTEGER)"
        }

    // ---- sets ----

    /**
     * One value out of the candidate's rows of a set. No rows: `count` 0, `sum` 0, `exists` false, `every` true, the others
     * missing. A missing member makes `sum`, `min` and `max` missing, where SQL would pass over it, and so does one that
     * leaves the condition of `exists` or `every` open: both have three values, where SQL's EXISTS has two.
     */
    private fun summary(
        e: RuleExpr.Summary,
        scope: Scope,
    ): String {
        val input = scope.input(e.set)
        val rows = scope.sets.getValue(e.set)
        val source = "${rows.from} r WHERE ${keyed(rows)}"
        val condition =
            e.condition?.let {
                scope.set = input
                try {
                    expr(it, scope)
                } finally {
                    scope.set = null
                }
            }
        val member =
            e.column?.let { c ->
                declared(input.columns.orEmpty().getValue(c), "r.${RuleSetSql.quote(rows.columns.getValue(c))}")
            }
        val type = RuleSetSql.sqlType(e.type)
        val strict = "CASE WHEN count(*) FILTER (WHERE $member IS NULL) > 0 THEN NULL ELSE"
        return when (e.kind) {
            SummaryKind.COUNT -> "(SELECT count(*) FROM $source)"
            SummaryKind.SUM -> "(SELECT $strict CAST(COALESCE(sum($member), 0) AS $type) END FROM $source)"
            SummaryKind.MIN -> "(SELECT $strict min($member) END FROM $source)"
            SummaryKind.MAX -> "(SELECT $strict max($member) END FROM $source)"
            SummaryKind.THE ->
                "CASE WHEN (SELECT count(*) FROM $source) = 1 THEN (SELECT $member FROM $source LIMIT 1) END"
            SummaryKind.EXISTS ->
                if (condition ==
                    null
                ) {
                    "EXISTS (SELECT 1 FROM $source)"
                } else {
                    tested(condition, source, "m.t", "TRUE", "FALSE")
                }
            SummaryKind.EVERY -> tested(requireNotNull(condition), source, "NOT m.t", "FALSE", "TRUE")
        }
    }

    /**
     * [found] when [decisive] holds for a member, else missing when the condition is missing for one, else [otherwise].
     * The condition is a column of its own query: inside an aggregate, one that names only this candidate's columns would
     * make PostgreSQL take the aggregate for the outer query's.
     */
    private fun tested(
        condition: String,
        source: String,
        decisive: String,
        found: String,
        otherwise: String,
    ) = "(SELECT CASE WHEN count(*) FILTER (WHERE $decisive) > 0 THEN $found " +
        "WHEN count(*) FILTER (WHERE m.t IS NULL) > 0 THEN NULL ELSE $otherwise END " +
        "FROM (SELECT CAST($condition AS BOOLEAN) AS t FROM $source) m)"

    private companion object {
        const val FLOAT_PLACES = 4
    }
}

private fun summaries(e: RuleExpr): List<RuleExpr.Summary> =
    when (e) {
        is RuleExpr.Summary -> listOf(e)
        is RuleExpr.Op -> e.args.flatMap { summaries(it) }
        is RuleExpr.Call -> e.args.flatMap { summaries(it) }
        is RuleExpr.Case ->
            e.branches.flatMap { summaries(it.first) + summaries(it.second) } +
                (e.otherwise?.let { summaries(it) } ?: emptyList())
        is RuleExpr.In -> summaries(e.value) + e.items.flatMap { summaries(it) }
        is RuleExpr.IsNull -> summaries(e.value)
        is RuleExpr.Const, is RuleExpr.Input, is RuleExpr.Binding -> emptyList()
        is RuleExpr.Used, is RuleExpr.Member -> emptyList()
    }
