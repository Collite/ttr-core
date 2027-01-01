// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform.rules

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.ttrp.emit.rules.RuleCandidates
import org.tatrman.ttrp.emit.rules.RuleInputBinding
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.rules.CheckedInput
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleType
import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeParseException

/**
 * Runs golden cases on a SQL engine: every case is one candidate, its inputs become rows keyed by the case, and the rule
 * set's own lowering decides them all in one statement — the statement a recipe runs, with nothing behind it.
 */
class RuleGoldenRunner(
    private val connection: Connection,
) {
    private val engine =
        if (connection.metaData.databaseProductName == "PostgreSQL") SqlDialect.POSTGRESQL else SqlDialect.DUCKDB

    data class Result(
        val case: RuleGoldenFile.Case,
        /** Empty = the case passed; else what was expected and what came, a line each. */
        val differences: List<String>,
    ) {
        val passed: Boolean get() = differences.isEmpty()
    }

    /** What the island said about one candidate. */
    private data class Row(
        val route: String?,
        val because: String?,
        val values: Map<String, Any?>,
        val refused: String?,
        val names: String?,
        val explain: String?,
    )

    fun run(
        ruleSet: CheckedRuleSet,
        cases: List<RuleGoldenFile.Case>,
    ): List<Result> {
        val unfit = cases.associateWith { unfit(ruleSet, it) }
        val sound = cases.filter { unfit.getValue(it).isEmpty() }
        val decided = if (sound.isEmpty()) emptyMap() else decide(ruleSet, sound)
        return cases.map { c -> Result(c, unfit.getValue(c).ifEmpty { decided.getValue(c) }) }
    }

    /** Differences by case. When the statement fails, each case runs alone, so that the failure has a name. */
    private fun decide(
        ruleSet: CheckedRuleSet,
        cases: List<RuleGoldenFile.Case>,
    ): Map<RuleGoldenFile.Case, List<String>> {
        val rows =
            try {
                rows(ruleSet, cases)
            } catch (e: SQLException) {
                if (cases.size ==
                    1
                ) {
                    return mapOf(cases.single() to listOf("the rule set failed: ${e.message?.lines()?.first()}"))
                }
                return cases.associateWith { decide(ruleSet, listOf(it)).getValue(it) }
            }
        return cases.withIndex().associate { (i, c) -> c to compare(ruleSet, c, rows[i.toLong()].orEmpty()) }
    }

    private fun rows(
        ruleSet: CheckedRuleSet,
        cases: List<RuleGoldenFile.Case>,
    ): Map<Long, List<Row>> {
        val tables = mutableListOf<String>()
        try {
            connection.createStatement().use { st ->
                fun table(
                    name: String,
                    columns: List<Pair<String, String>>,
                    rows: List<List<String>>,
                ) {
                    tables += name
                    st.execute(
                        "CREATE TEMPORARY TABLE $name (${columns.joinToString(", ") { "${it.first} ${it.second}" }})",
                    )
                    rows.forEach { st.execute("INSERT INTO $name VALUES (${it.joinToString(", ")})") }
                }
                table(CANDIDATES, listOf(KEY to "BIGINT"), cases.indices.map { listOf("$it") })
                val inputs =
                    ruleSet.inputs.withIndex().associate { (n, input) ->
                        val name = "ttr_input_$n"
                        val columns =
                            input.columns?.entries?.map { it.key to it.value } ?: listOf(input.name to input.type!!)
                        table(
                            name,
                            listOf(KEY to "BIGINT") +
                                columns.mapIndexed { i, (_, type) -> "v$i" to RuleSetSql.sqlType(type) },
                            cases.flatMapIndexed { at, c -> cells(input, columns, c).map { listOf("$at") + it } },
                        )
                        val names = columns.mapIndexed { i, (column, _) -> column to "v$i" }.toMap()
                        input.name to RuleInputBinding.Rows(name, listOf(KEY), names)
                    }
                val out = LinkedHashMap<Long, MutableList<Row>>()
                val sql = RuleSetSql.lower(ruleSet, RuleCandidates(CANDIDATES, listOf(KEY)), inputs, engine)
                st.executeQuery(sql).use { rs ->
                    while (rs.next()) out.getOrPut(rs.getLong(KEY)) { mutableListOf() } += row(rs, ruleSet)
                }
                return out
            }
        } finally {
            connection.createStatement().use { st -> tables.forEach { st.execute("DROP TABLE IF EXISTS $it") } }
        }
    }

    private fun cells(
        input: CheckedInput,
        columns: List<Pair<String, RuleType>>,
        case: RuleGoldenFile.Case,
    ): List<List<String>> =
        when (val given = case.inputs[input.name]) {
            null -> emptyList()
            is RuleGoldenFile.Value.One -> listOf(listOf(sql(given.text, columns.single().second)))
            is RuleGoldenFile.Value.Rows -> given.rows.map { r -> columns.map { (name, type) -> sql(r[name], type) } }
        }

    private fun sql(
        text: String?,
        type: RuleType,
    ): String =
        if (text == null) {
            "NULL"
        } else {
            "CAST('${RuleValues.read(text, type).toString().replace("'", "''")}' AS ${RuleSetSql.sqlType(type)})"
        }

    private fun row(
        rs: ResultSet,
        ruleSet: CheckedRuleSet,
    ) = Row(
        route = rs.getString("route"),
        because = rs.getString("because"),
        values = ruleSet.values.mapValues { (name, type) -> RuleValues.get(rs, name, type) },
        refused = rs.getString("ttr_refused"),
        names = rs.getString("ttr_refused_names"),
        explain = rs.getString("ttr_explain"),
    )

    // ---- the case against the rule set ----

    private fun unfit(
        ruleSet: CheckedRuleSet,
        c: RuleGoldenFile.Case,
    ): List<String> {
        val out = mutableListOf<String>()
        (
            c.inputs.keys -
                ruleSet.inputs
                    .map {
                        it.name
                    }.toSet()
        ).forEach { out += "`${ruleSet.name}` has no input `$it`" }

        fun readable(
            what: String,
            text: String?,
            type: RuleType,
        ) {
            if (text == null) return
            try {
                RuleValues.read(text, type)
            } catch (e: IllegalArgumentException) {
                out += "$what: ${e.message}"
            }
        }
        for (input in ruleSet.inputs) {
            val given = c.inputs[input.name]
            val columns = input.columns
            when {
                columns == null && given is RuleGoldenFile.Value.Rows ->
                    out +=
                        "the input `${input.name}` is one value, not a set"
                columns == null -> readable("`${input.name}`", (given as? RuleGoldenFile.Value.One)?.text, input.type!!)
                given == null -> out += "the set `${input.name}` is not given — an empty one is `[]`"
                given is RuleGoldenFile.Value.One -> out += "the input `${input.name}` is a set: a list of rows"
                given is RuleGoldenFile.Value.Rows ->
                    for (r in given.rows) {
                        (r.keys - columns.keys).forEach { out += "the set `${input.name}` has no column `$it`" }
                        columns.forEach { (name, type) -> readable("`${input.name}.$name`", r[name], type) }
                    }
            }
        }
        for (e in c.expect.filterIsInstance<RuleGoldenFile.Expect.Verdict>()) {
            for ((name, text) in e.values) {
                val type = ruleSet.values[name]
                if (type == null) out += "no row of `${ruleSet.name}` sets `$name`" else readable("`$name`", text, type)
            }
        }
        return out.distinct()
    }

    private fun compare(
        ruleSet: CheckedRuleSet,
        c: RuleGoldenFile.Case,
        actual: List<Row>,
    ): List<String> {
        if (c.expect.size != actual.size) {
            return listOf(
                "expected ${c.expect.size} verdicts: ${c.expect.joinToString { verdict(it) }}",
                "actual   ${actual.size}: ${actual.joinToString { verdict(it) }}",
            )
        }
        return c.expect.zip(actual).flatMap { (e, a) ->
            val explained = Json.parseToJsonElement(a.explain ?: "null")
            val out = compare(ruleSet, e, a).toMutableList()
            if (e.explain?.let { isIn(it, explained) } == false) out += "the explanation has not every part expected"
            if (out.isEmpty()) out else out + "explained: ${a.explain}"
        }
    }

    private fun compare(
        ruleSet: CheckedRuleSet,
        e: RuleGoldenFile.Expect,
        a: Row,
    ): List<String> {
        fun differs(
            what: String,
            expected: Any?,
            actual: Any?,
        ) = listOf("expected $what: ${shown(expected)}", "actual   $what: ${shown(actual)}")
        return when (e) {
            is RuleGoldenFile.Expect.Refused ->
                when {
                    a.refused != e.reason -> listOf("expected ${verdict(e)}", "actual   ${verdict(a)}")
                    e.names != null && e.names != a.names -> differs("names", e.names, a.names)
                    else -> emptyList()
                }
            is RuleGoldenFile.Expect.Verdict -> {
                if (a.refused != null || a.route != e.route) {
                    return listOf("expected ${verdict(e)}", "actual   ${verdict(a)}")
                }
                val out = mutableListOf<String>()
                if (e.checksBecause && e.because != a.because) out += differs("because", e.because, a.because)
                for ((name, text) in e.values) {
                    val type = ruleSet.values.getValue(name)
                    val expected = text?.let { RuleValues.read(it, type) }
                    if (!RuleValues.same(expected, a.values[name], type)) out += differs(name, expected, a.values[name])
                }
                out
            }
        }
    }

    /** Whether all that is written in [part] is in [actual]: numbers by value, a list's items in any order. */
    private fun isIn(
        part: RuleGoldenFile.Part,
        actual: JsonElement,
    ): Boolean =
        when (part) {
            is RuleGoldenFile.Part.Fields ->
                actual is JsonObject && part.fields.all { (k, v) -> actual[k]?.let { isIn(v, it) } == true }
            is RuleGoldenFile.Part.Items ->
                actual is JsonArray && part.items.all { item -> actual.any { isIn(item, it) } }
            is RuleGoldenFile.Part.One ->
                when {
                    actual !is JsonPrimitive -> false
                    actual is JsonNull || part.text == null -> actual is JsonNull && part.text == null
                    actual.isString -> actual.content == part.text
                    else ->
                        actual.content == part.text ||
                            actual.content.toBigDecimalOrNull()?.let { number ->
                                part.text.toBigDecimalOrNull()?.compareTo(number) == 0
                            } == true
                }
        }

    private fun verdict(e: RuleGoldenFile.Expect) =
        when (e) {
            is RuleGoldenFile.Expect.Verdict -> "route: ${shown(e.route)}"
            is RuleGoldenFile.Expect.Refused -> "refused: ${e.reason}${e.names?.let { " ($it)" } ?: ""}"
        }

    private fun verdict(a: Row) =
        if (a.refused != null) {
            "refused: ${a.refused} (${a.names})"
        } else {
            "route: ${shown(a.route)}" + (a.because?.let { " because \"$it\"" } ?: "")
        }

    private fun shown(v: Any?): String =
        when (v) {
            null -> "null"
            is BigDecimal -> v.toPlainString()
            else -> v.toString()
        }

    private companion object {
        const val CANDIDATES = "ttr_candidates"
        const val KEY = "ttr_case"
    }
}

/** A golden value in the type the rule set declares. */
internal object RuleValues {
    /** @throws IllegalArgumentException when [text] is no value of [type]. */
    fun read(
        text: String,
        type: RuleType,
    ): Any =
        try {
            when (type.column.kind) {
                ColumnType.Kind.TEXT -> text
                ColumnType.Kind.BOOL ->
                    requireNotNull(
                        text.toBooleanStrictOrNull(),
                    ) { "`$text` is not `true` or `false`" }
                ColumnType.Kind.DATE -> LocalDate.parse(text)
                ColumnType.Kind.TIMESTAMP ->
                    if (text.length <=
                        DATE_LENGTH
                    ) {
                        LocalDate.parse(text).atStartOfDay()
                    } else {
                        LocalDateTime.parse(text.replace(' ', 'T'))
                    }
                ColumnType.Kind.BIGINT ->
                    BigDecimal(text)
                        .also {
                            require(it.stripTrailingZeros().scale() <= 0) { "`$text` is not ${type.article()}" }
                        }.toBigInteger()
                        .toBigDecimal()
                ColumnType.Kind.DECIMAL -> {
                    val scale = type.column.scale ?: 0
                    val number = BigDecimal(text)
                    require(
                        number.stripTrailingZeros().scale() <= scale,
                    ) { "`$text` has more than $scale decimal places" }
                    number
                }
                else -> BigDecimal(text)
            }
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("`$text` is not ${type.article()}", e)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("`$text` is not ${type.article()}", e)
        }

    fun get(
        rs: ResultSet,
        column: String,
        type: RuleType,
    ): Any? {
        val value: Any =
            when (type.column.kind) {
                ColumnType.Kind.TEXT -> rs.getString(column)
                ColumnType.Kind.BOOL -> rs.getBoolean(column)
                ColumnType.Kind.DATE -> rs.getDate(column)?.toLocalDate()
                ColumnType.Kind.TIMESTAMP -> rs.getTimestamp(column)?.toLocalDateTime()
                ColumnType.Kind.FLOAT -> BigDecimal.valueOf(rs.getDouble(column))
                else -> rs.getBigDecimal(column)
            } ?: return null
        return if (rs.wasNull()) null else value
    }

    fun same(
        expected: Any?,
        actual: Any?,
        type: RuleType,
    ): Boolean =
        when {
            expected !is BigDecimal || actual !is BigDecimal -> expected == actual
            type == RuleType.FLOAT -> (expected - actual).abs() <= CLOSE * expected.abs().max(BigDecimal.ONE)
            else -> expected.compareTo(actual) == 0
        }

    private fun RuleType.article() = (if (toString().first() in "aeiou") "an " else "a ") + this

    private const val DATE_LENGTH = 10

    /** Computed floats differ in their last digits; whole numbers and decimals are exact, and compared so. */
    private val CLOSE = BigDecimal("1e-12")
}
