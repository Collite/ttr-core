// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.resolve.ColumnType
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.BitSet

/** What is known of a column's values beyond its type. */
internal data class RuleDomain(
    /** Every value a text can have; null = any. */
    val members: Set<String>? = null,
    val least: BigDecimal? = null,
    val canBeMissing: Boolean = true,
)

/**
 * Looks at the rows of a table together: a case that no row takes, a case that two rows take, a row that never fires.
 *
 * The tests of a column cut its values into finitely many pieces, and one value of each piece stands for all of it: the
 * constants themselves, their neighbours (the next whole number, the next day, the next decimal place) and, for a text,
 * one that no cell names. Columns are taken as independent of each other. A limit that is not a constant is an unknown:
 * the check runs once for each way it can lie among the constants and the other limits. What holds every time is
 * certain; what holds only sometimes depends on the data, and is a warning.
 */
internal class RuleCoverage(
    private val table: String,
    private val columns: List<Column>,
    private val rows: List<CheckedRow>,
    private val mode: RuleMode,
    private val hasElse: Boolean,
    private val at: SourceLocation,
) {
    class Column(
        val name: String,
        val expr: RuleExpr,
        val domain: RuleDomain,
    )

    data class Finding(
        val id: TtrpDiagnosticId,
        val severity: Severity,
        val message: String,
        val at: SourceLocation,
    )

    /** One value of a column that stands for its piece; a null [value] is a missing one. */
    private class Point(
        val value: Any?,
        val label: String,
    )

    /** One way the unknown limits can lie. */
    private inner class Case(
        val unknowns: Map<RuleExpr, Any?>,
    ) {
        val points = columns.map { points(it, unknowns) }
        private val passes =
            rows.map { row ->
                columns.mapIndexed { c, column ->
                    val cell = cell(row, column)
                    BooleanArray(points[c].size) { p ->
                        cell == null || any(cell.any, points[c][p].value, unknowns) == true
                    }
                }
            }

        fun neverPasses(row: Int) = passes[row].any { cell -> cell.none { it } }

        /** A value of every column that both rows take. */
        fun shared(
            a: Int,
            b: Int,
        ): List<Point>? =
            columns.indices.map { c ->
                val both = points[c].indices.filter { passes[a][c][it] && passes[b][c][it] }
                points[c][both.firstOrNull { points[c][it].value != null } ?: both.firstOrNull() ?: return null]
            }

        /** Values that none of [by] takes, among those [inside] takes when it is given. */
        fun uncovered(
            by: IntRange,
            missing: Boolean,
            inside: Int? = null,
        ): List<Point>? {
            val seen = mutableSetOf<Pair<Int, BitSet>>()
            val path = ArrayDeque<Point>()

            fun walk(
                c: Int,
                alive: BitSet,
            ): Boolean {
                if (c == columns.size) return alive.isEmpty
                if (!seen.add(c to alive)) return false
                for ((p, point) in points[c].withIndex()) {
                    if (point.value == null && !missing) continue
                    if (inside != null && !passes[inside][c][p]) continue
                    val left = BitSet().apply { by.forEach { if (alive[it] && passes[it][c][p]) set(it) } }
                    path.addLast(point)
                    if (walk(c + 1, left)) return true
                    path.removeLast()
                }
                return false
            }
            return if (walk(0, BitSet().apply { by.forEach { set(it) } })) path.toList() else null
        }
    }

    private val limits: Map<RuleExpr, Set<Column>> =
        buildMap<RuleExpr, MutableSet<Column>> {
            for (row in rows) {
                for (column in columns) {
                    for (limit in cell(row, column)?.any.orEmpty().flatMap { limits(it) }) {
                        if (limit !is RuleExpr.Const) getOrPut(limit) { linkedSetOf() } += column
                    }
                }
            }
        }
    private val constants: Map<Column, List<Any>> =
        columns.associateWith { column ->
            rows
                .flatMap { cell(it, column)?.any.orEmpty() }
                .flatMap { limits(it) }
                .filterIsInstance<RuleExpr.Const>()
                .mapNotNull { value(it) }
                .distinct()
        }

    fun findings(): List<Finding> {
        val cases =
            cases() ?: return listOf(
                undecided("`$table` tests against too many inputs to check it for gaps and overlaps", at),
            )
        return neverFire(cases) + if (mode == RuleMode.EXCLUSIVE) overlaps(cases) + gaps(cases) else emptyList()
    }

    private fun neverFire(cases: List<Case>) =
        rows.indices.mapNotNull { i ->
            val why =
                when {
                    cases.all { it.neverPasses(i) } -> "no value passes its cells"
                    mode == RuleMode.FIRST &&
                        cases.all { it.uncovered(0 until i, missing = true, inside = i) == null } ->
                        "the rows above it take every case it matches"
                    else -> return@mapNotNull null
                }
            Finding(
                TtrpDiagnosticId.RUL_022,
                Severity.WARNING,
                "row ${i + 1} of `$table` can never fire: $why",
                rows[i].location,
            )
        }

    private fun overlaps(cases: List<Case>) =
        rows.indices.flatMap { b -> (0 until b).map { a -> a to b } }.mapNotNull { (a, b) ->
            val shared = cases.map { it.shared(a, b) }
            val both = "rows ${a + 1} and ${b + 1} of `$table`"
            when {
                shared.all { it != null } ->
                    Finding(
                        TtrpDiagnosticId.RUL_021,
                        Severity.ERROR,
                        "$both both take ${shown(shared.first()!!)}",
                        rows[b].location,
                    )
                shared.any { it != null } ->
                    undecided("whether $both overlap depends on the inputs they test against", rows[b].location)
                else -> null
            }
        }

    private fun gaps(cases: List<Case>): List<Finding> {
        if (hasElse) return emptyList()
        val gaps = cases.map { it.uncovered(rows.indices, missing = false) }
        if (gaps.all { it != null }) {
            val example = shown(gaps.first()!!)
            return listOf(Finding(TtrpDiagnosticId.RUL_020, Severity.ERROR, "no row of `$table` takes $example", at))
        }
        if (gaps.any { it != null }) {
            val depending =
                rows.indices.filter { i ->
                    columns.any { c ->
                        cell(rows[i], c)
                            ?.any
                            .orEmpty()
                            .flatMap { limits(it) }
                            .any { it in limits }
                    }
                }
            val named = depending.map { "${it + 1}" }
            val which =
                if (named.size == 1) {
                    "row ${named.single()} tests"
                } else {
                    "rows ${named.dropLast(1).joinToString(", ")} and ${named.last()} test"
                }
            return listOf(
                undecided("whether every case has a row in `$table` depends on the inputs $which against", at),
            )
        }
        val missing = cases.firstNotNullOfOrNull { it.uncovered(rows.indices, missing = true) } ?: return emptyList()
        return listOf(
            undecided("no row of `$table` takes ${shown(missing)}: write `null` for a missing value, or an `else`", at),
        )
    }

    private fun undecided(
        message: String,
        at: SourceLocation,
    ) = Finding(TtrpDiagnosticId.RUL_024, Severity.WARNING, message, at)

    private fun shown(example: List<Point>) = example.joinToString(", ") { it.label }

    // ---- the unknown limits ----

    /** Every way the unknown limits can lie; null when there are too many to look at. */
    private fun cases(): List<Case>? {
        var ways: List<Map<RuleExpr, Any?>> = listOf(emptyMap())
        for ((limit, tested) in limits) {
            val own = columns.filter { it.expr == limit }
            ways = ways.flatMap { way -> candidates(limit, tested + own, way).map { way + (limit to it) } }
            if (ways.size > MOST_CASES) return null
        }
        return ways.map { Case(it) }
    }

    private fun candidates(
        limit: RuleExpr,
        tested: Set<Column>,
        way: Map<RuleExpr, Any?>,
    ): List<Any?> {
        val type = tested.first().expr.type
        val beside = limits.filter { (other, columns) -> other in way && columns.any { it in tested } }.keys
        val known = (tested.flatMap { constants.getValue(it) } + beside.mapNotNull { way[it] }).distinct()
        val values: List<Any> =
            when {
                type?.column?.kind == ColumnType.Kind.BOOL -> listOf(true, false)
                type == null || isText(type) ->
                    tested.firstNotNullOfOrNull { it.domain.members }?.toList() ?: (known + Unnamed(limit))
                known.isEmpty() -> listOf(ANYWHERE)
                else -> {
                    val step = tested.mapNotNull { step(it.expr.type) }.minOrNull() ?: BigDecimal.ONE
                    known
                        .filterIsInstance<BigDecimal>()
                        .flatMap { k ->
                            NEAR.map { (k + it * step).plain() }
                        }.distinct()
                }
            }
        // An input is never missing here, or its candidate has been refused; a computed limit can be.
        return if (limit is RuleExpr.Input) values else values + null
    }

    /** A text that no cell names. */
    private data class Unnamed(
        val of: RuleExpr?,
    )

    // ---- the values of a column ----

    private fun points(
        column: Column,
        unknowns: Map<RuleExpr, Any?>,
    ): List<Point> {
        if (column.expr in unknowns) {
            val value = unknowns.getValue(column.expr)
            return listOf(Point(value, label(column, value, unknowns)))
        }
        val type = column.expr.type
        val against = limits.filterValues { column in it }.keys.mapNotNull { unknowns[it] }
        val known = (constants.getValue(column) + against).distinct()
        val values: Collection<Any> =
            when {
                type?.column?.kind == ColumnType.Kind.BOOL -> listOf(true, false)
                type == null || isText(type) -> column.domain.members ?: (known + Unnamed(null))
                else -> ordered(known.filterIsInstance<BigDecimal>().sorted(), type, column.domain.least)
            }
        // A value that a cell names makes the plainest example, so it is looked at first.
        return values.sortedBy { it !in known }.map { Point(it, label(column, it, unknowns)) } +
            listOfNotNull(Point(null, "a missing `${column.name}`").takeIf { column.domain.canBeMissing })
    }

    private fun ordered(
        known: List<BigDecimal>,
        type: RuleType,
        least: BigDecimal?,
    ): List<BigDecimal> {
        if (known.isEmpty()) return listOf(least ?: BigDecimal.ZERO)
        val step = step(type)
        val values =
            if (step == null) {
                listOf(known.first() - BigDecimal.ONE) + known + (known.last() + BigDecimal.ONE) +
                    known.zipWithNext { a, b -> (a + b).divide(BigDecimal(2)) }
            } else {
                known.flatMap { k ->
                    val below = k.divide(step, 0, RoundingMode.FLOOR) * step
                    val above = k.divide(step, 0, RoundingMode.CEILING) * step
                    if (below.compareTo(above) == 0) listOf(k - step, k, k + step) else listOf(below, above)
                }
            }
        return values
            .map { it.plain() }
            .distinct()
            .filter { least == null || it >= least }
            .sorted()
    }

    private fun label(
        column: Column,
        value: Any?,
        unknowns: Map<RuleExpr, Any?>,
    ): String {
        val name = column.name
        val limits = limits.filterValues { column in it }.keys
        val constant = value in constants.getValue(column)
        val equal = limits.firstOrNull { value != null && unknowns[it] == value }
        val only = limits.singleOrNull()?.takeIf { constants.getValue(column).isEmpty() }
        val beside = only?.let { unknowns[it] }
        return when {
            value == null -> "a missing `$name`"
            equal != null && !constant -> "$name = ${text(equal)}"
            value is Unnamed -> "$name = any other text"
            only != null && beside is BigDecimal && value is BigDecimal ->
                "$name ${if (value < beside) "<" else ">"} ${text(only)}"
            value is BigDecimal && column.expr.type?.isTemporal == true -> "$name = ${moment(value, column.expr.type)}"
            value is BigDecimal -> "$name = ${value.toPlainString()}"
            value is String -> "$name = \"$value\""
            else -> "$name = $value"
        }
    }

    private fun text(limit: RuleExpr) =
        when (limit) {
            is RuleExpr.Input -> limit.name
            is RuleExpr.Binding -> limit.name
            is RuleExpr.Used -> "${limit.binding}.${limit.output}"
            else -> "its limit"
        }

    private fun moment(
        seconds: BigDecimal,
        type: RuleType?,
    ): String {
        val at = LocalDateTime.ofEpochSecond(seconds.setScale(0, RoundingMode.FLOOR).toLong(), 0, ZoneOffset.UTC)
        return if (type == RuleType.DATE) at.toLocalDate().toString() else at.toString()
    }

    // ---- a cell against a value: three-valued, as the engines decide it ----

    private fun any(
        tests: List<CheckedCellTest>,
        value: Any?,
        unknowns: Map<RuleExpr, Any?>,
    ): Boolean? {
        val each = tests.map { test(it, value, unknowns) }
        return if (each.any { it == true }) {
            true
        } else if (each.any { it == null }) {
            null
        } else {
            false
        }
    }

    private fun test(
        t: CheckedCellTest,
        value: Any?,
        unknowns: Map<RuleExpr, Any?>,
    ): Boolean? {
        fun holds(
            op: String,
            limit: RuleExpr,
        ): Boolean? {
            val other = (if (limit is RuleExpr.Const) value(limit) else unknowns[limit]) ?: return null
            if (value == null) return null
            if (op == "=") return value == other
            if (op == "<>") return value != other
            val order = (value as BigDecimal).compareTo(other as BigDecimal)
            return when (op) {
                "<" -> order < 0
                "<=" -> order <= 0
                ">" -> order > 0
                ">=" -> order >= 0
                else -> error("no cell tests with $op")
            }
        }
        return when (t) {
            is CheckedCellTest.Missing -> value == null
            is CheckedCellTest.Compare -> holds(t.op, t.value)
            is CheckedCellTest.Range -> {
                val from = holds(if (t.fromIncluded) ">=" else ">", t.from)
                val to = holds(if (t.toIncluded) "<=" else "<", t.to)
                if (from == false || to == false) {
                    false
                } else if (from == null || to == null) {
                    null
                } else {
                    true
                }
            }
            is CheckedCellTest.Not -> if (value == null) false else any(t.any, value, unknowns)?.not()
        }
    }

    companion object {
        private const val MOST_CASES = 5000

        /** Where an unknown limit lies when no constant is beside it. */
        private val ANYWHERE = BigDecimal(1000).stripTrailingZeros()
        private val NEAR = listOf(-2, -1, 0, 1, 2).map { BigDecimal(it) }
        private val A_DAY = BigDecimal(86_400)

        private fun cell(
            row: CheckedRow,
            column: Column,
        ) = row.tests.filterIsInstance<CheckedTest.Cell>().firstOrNull { it.column == column.expr }

        private fun limits(t: CheckedCellTest): List<RuleExpr> =
            when (t) {
                is CheckedCellTest.Missing -> emptyList()
                is CheckedCellTest.Compare -> listOf(t.value)
                is CheckedCellTest.Range -> listOf(t.from, t.to)
                is CheckedCellTest.Not -> t.any.flatMap { limits(it) }
            }

        private fun isText(t: RuleType) = t.column.kind == ColumnType.Kind.TEXT

        /** The distance to the next value; null when there is always one in between. */
        private fun step(t: RuleType?): BigDecimal? =
            when (t?.column?.kind) {
                ColumnType.Kind.BIGINT -> BigDecimal.ONE
                ColumnType.Kind.DECIMAL -> BigDecimal.ONE.movePointLeft(t.column.scale ?: 0)
                ColumnType.Kind.DATE -> A_DAY
                else -> null
            }

        private fun BigDecimal.plain() = if (signum() == 0) BigDecimal.ZERO else stripTrailingZeros()

        /** A constant as the checks compare it: a number, a moment in seconds, a text or a boolean. */
        internal fun value(c: RuleExpr.Const): Any? {
            val text = c.text ?: return null
            val type = c.type ?: return null
            return when {
                type.isNumeric -> BigDecimal(text).plain()
                type.isTemporal -> {
                    val at = text.replace(' ', 'T')
                    val moment = if ('T' in at) LocalDateTime.parse(at) else LocalDate.parse(at).atStartOfDay()
                    (
                        BigDecimal(
                            moment.toEpochSecond(ZoneOffset.UTC),
                        ) + BigDecimal(moment.nano).movePointLeft(9)
                    ).plain()
                }
                type.column.kind == ColumnType.Kind.BOOL -> text.toBoolean()
                else -> text
            }
        }
    }
}
