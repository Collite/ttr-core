// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.parser.TtrpParser
import kotlin.random.Random

/**
 * What the checker says of a table, against trying every value: random tables over two columns and two inputs as limits,
 * where the second column can be one of the limits. The checker must miss nothing, and must not invent anything either.
 * The values are tried on a grid that reaches past every limit, as the limits reach past every constant, a missing value
 * included.
 */
class RuleCoverageBruteForceSpec :
    StringSpec({

        /** A type, and how many [unit][Kind.unit]s lie between two of its values. */
        class Number(
            val type: String,
            val step: Int,
        )

        fun whole(step: Int) = Number("int", step)

        fun tenths(step: Int) = Number("decimal(12,1)", step)

        fun float(step: Int) = Number("float", step)

        /** What a table is made of; every number is counted in [unit]s, so many to a whole one. The ranges are whole. */
        class Kind(
            val unit: Int,
            val y: Number,
            val p: Number,
            val q: Number,
            val values: IntRange,
            val limits: IntRange,
            val constants: IntRange,
        ) {
            fun grid(
                range: IntRange,
                step: Int,
            ): List<Int?> = (range.first * unit..range.last * unit step step).toList() + null
        }

        class Table(
            val kind: Kind,
            val second: String,
            val rows: List<List<List<Tried>>>,
        ) {
            fun text(mode: String) =
                "rules r(x: int, y: ${kind.y.type}, p: ${kind.p.type}, q: ${kind.q.type}) {\n  switch x; $second {\n" +
                    "    mode: $mode\n" +
                    rows.joinToString("") { row ->
                        "    case ${row.joinToString("; ") { cell -> cell.joinToString(", ").ifEmpty { "-" } }} : a\n"
                    } + "  }\n}"
        }

        fun limit(
            random: Random,
            kind: Kind,
        ): Limit =
            when (random.nextInt(4)) {
                0 -> Limit(null, kind.constants.random(random))
                1, 2 -> Limit("p", 0)
                else -> Limit("q", 0)
            }

        fun tried(
            random: Random,
            kind: Kind,
            depth: Int = 0,
        ): Tried =
            when (random.nextInt(if (depth == 0) 10 else 8)) {
                in 0..4 -> Tried.Compare(listOf("<", "<=", ">", ">=", "=", "<>").random(random), limit(random, kind))
                5, 6 -> {
                    val a = limit(random, kind)
                    val b = limit(random, kind)
                    if (a.name == null && b.name == null) {
                        val low = kind.constants.first
                        Tried.Range(Limit(null, low), true, Limit(null, low + 1), random.nextBoolean())
                    } else {
                        Tried.Range(a, random.nextBoolean(), b, random.nextBoolean())
                    }
                }
                7 -> Tried.Missing
                else -> Tried.Not(List(random.nextInt(1, 3)) { tried(random, kind, depth + 1) })
            }

        fun table(
            random: Random,
            kind: Kind,
        ): Table {
            val second = if (random.nextBoolean()) "p" else "y"
            return Table(
                kind,
                second,
                List(random.nextInt(2, 5)) {
                    List(2) { List(random.nextInt(0, 3)) { tried(random, kind) } }
                },
            )
        }

        fun findings(
            table: Table,
            mode: String,
        ): List<TtrpDiagnostic> {
            val parsed = TtrpParser.parseString(table.text(mode), "r.ttrp")
            parsed.diagnostics.shouldBeEmpty()
            return RuleSetChecker().check(listOf(parsed.document)).diagnostics
        }

        fun passes(
            cell: List<Tried>,
            value: Int?,
            limits: Map<String, Int?>,
        ) = cell.isEmpty() || cell.any { it.holds(value, limits) == true }

        /** The rows that take a case, as bits, for every case; [seen] gets them with what is missing in it. */
        fun every(
            table: Table,
            seen: (Way) -> Unit,
        ) {
            val kind = table.kind
            val xs = kind.grid(kind.values, kind.unit)
            // An input that no cell tests against is no limit; as a column it is one like any other.
            val (usesP, usesQ) = listOf("p", "q").map { name -> name in table.rows.toString() }
            val free = kind.grid(kind.values, (if (table.second == "p") kind.p else kind.y).step)
            for (p in kind.grid(kind.limits, kind.p.step)) {
                val seconds = if (table.second == "p" && usesP) listOf(p) else free
                for (q in kind.grid(kind.limits, kind.q.step)) {
                    val at = mapOf("p" to p, "q" to q, Tried.UNIT to kind.unit)

                    fun masks(
                        column: Int,
                        values: List<Int?>,
                    ) = values
                        .map { v ->
                            var bits = 0
                            table.rows.forEachIndexed { i, row ->
                                if (passes(row[column], v, at)) {
                                    bits =
                                        bits or (1 shl i)
                                }
                            }
                            bits to (v == null)
                        }.distinct()
                    val first = masks(0, xs)
                    val second = masks(1, seconds)
                    val taken =
                        first.flatMap { (a, noA) ->
                            second.map { (b, noB) -> (a and b) to (noA || (noB && !(table.second == "p" && usesP))) }
                        }
                    seen(Way(p == null && usesP, q == null && usesQ, taken.distinct()))
                }
            }
        }

        fun wrong(table: Table): List<String> {
            val ways = mutableListOf<Way>().also { all -> every(table) { all += it } }.distinct()
            val present = ways.filter { !it.noP && !it.noQ }
            val out = mutableListOf<String>()

            fun expect(
                what: String,
                real: Boolean,
                said: Boolean,
            ) {
                if (real != said) out += if (real) "not said: $what" else "invented: $what"
            }

            val exclusive = findings(table, "exclusive")
            if (exclusive.any { "too many" in it.message || "to check it" in it.message }) return listOf("not decided")

            fun said(
                severity: Severity,
                vararg parts: String,
            ) = exclusive.any { d -> d.severity == severity && parts.all { it in d.message } }

            fun Way.gap(missing: Boolean) = taken.any { (rows, absent) -> rows == 0 && (missing || !absent) }
            val certain = present.all { it.gap(false) }
            val some = present.any { it.gap(false) }
            expect("a certain gap", certain, said(Severity.ERROR, "no row of"))
            expect("a possible gap", some && !certain, said(Severity.WARNING, "whether every case has a row"))
            if (!some) {
                // A gap for a missing limit is said for each limit alone, else once for what opens it only together.
                val column = present.any { it.gap(true) }
                val noP = ways.any { it.noP && !it.noQ && it.gap(false) }
                val noQ = ways.any { it.noQ && !it.noP && it.gap(false) }
                val neither = !noP && !noQ && ways.any { it.noP && it.noQ && it.gap(false) }
                val withColumn = !column && !noP && !noQ && !neither && ways.any { it.gap(true) }

                fun said(
                    part: String,
                    withColumn: Boolean,
                ) = exclusive.any { d ->
                    "no row of" in d.message && part in d.message && ("a missing" in d.message) == withColumn
                }
                expect("a missing column", column, said(Severity.WARNING, "for a missing value"))
                expect("a missing p", noP, said("when `p` is missing", withColumn = false))
                expect("a missing q", noQ, said("when `q` is missing", withColumn = false))
                expect("both missing", neither, said("are missing", withColumn = false))
                expect(
                    "a limit and a column missing",
                    withColumn,
                    exclusive.any { NEEDS_COLUMN.containsMatchIn(it.message) },
                )
            }
            for (b in table.rows.indices) {
                for (a in 0 until b) {
                    val both = (1 shl a) or (1 shl b)
                    val rows = "rows ${a + 1} and ${b + 1} of"

                    fun Way.overlap() = taken.any { (rows, _) -> rows and both == both }
                    val always = present.all { it.overlap() }
                    expect("$rows always", always, said(Severity.ERROR, rows))
                    expect("$rows sometimes", !always && ways.any { it.overlap() }, said(Severity.WARNING, rows))
                }
            }
            val first = findings(table, "first")
            for (i in table.rows.indices) {
                val fires = ways.any { w -> w.taken.any { (rows, _) -> rows.countTrailingZeroBits() == i } }
                expect("row ${i + 1} never fires", !fires, first.any { "row ${i + 1} of `r` can never" in it.message })
            }
            return out
        }

        for (
        (name, kind, tables) in listOf(
            Triple("whole numbers", Kind(1, whole(1), whole(1), whole(1), -6..15, -2..11, 3..6), 1500),
            Triple("finer limits", Kind(10, whole(10), tenths(1), tenths(1), -4..7, -2..5, 1..2), 150),
            // Limits of two types, each placed first once; a number without a step is tried between two tenths too.
            Triple("a float and a whole limit", Kind(20, tenths(2), float(1), whole(20), -4..7, -2..5, 1..2), 150),
            Triple("a whole and a float limit", Kind(20, tenths(2), whole(20), float(1), -4..7, -2..5, 1..2), 150),
        )
        ) {
            "random tables: $name" {
                // Fixed, and chosen: with this seed the tables of each kind meet the cases that were once missed.
                val random = Random(16)
                var undecided = 0
                repeat(tables) { n ->
                    val table = table(random, kind)
                    val wrong = wrong(table)
                    if (wrong == listOf("not decided")) {
                        undecided++
                    } else {
                        withClue("table $n\n${table.text("exclusive")}") { wrong.shouldBeEmpty() }
                    }
                }
                undecided shouldBe 0
            }
        }
    })

/** A gap for which a column has to be missing beside a limit. */
private val NEEDS_COLUMN = Regex("no row of .*a missing .* when .* missing")

/** One set of limits: which are missing, and the rows that take each case of the columns, with whether one is missing. */
private data class Way(
    val noP: Boolean,
    val noQ: Boolean,
    val taken: List<Pair<Int, Boolean>>,
)

/** A constant, in whole numbers, or an input by name. */
private class Limit(
    val name: String?,
    val constant: Int,
) {
    override fun toString() = name ?: "$constant"
}

/** A test of a cell, decided the plain way: null = neither true nor false. */
private sealed interface Tried {
    fun holds(
        value: Int?,
        limits: Map<String, Int?>,
    ): Boolean?

    class Compare(
        val op: String,
        val limit: Limit,
    ) : Tried {
        override fun holds(
            value: Int?,
            limits: Map<String, Int?>,
        ): Boolean? {
            val other =
                (if (limit.name == null) limit.constant * limits.getValue(UNIT)!! else limits[limit.name])
                    ?: return null
            if (value == null) return null
            return when (op) {
                "<" -> value < other
                "<=" -> value <= other
                ">" -> value > other
                ">=" -> value >= other
                "=" -> value == other
                else -> value != other
            }
        }

        override fun toString() = if (op == "=") "$limit" else "$op $limit"
    }

    class Range(
        val from: Limit,
        val fromIncluded: Boolean,
        val to: Limit,
        val toIncluded: Boolean,
    ) : Tried {
        override fun holds(
            value: Int?,
            limits: Map<String, Int?>,
        ): Boolean? {
            val low = Compare(if (fromIncluded) ">=" else ">", from).holds(value, limits)
            val high = Compare(if (toIncluded) "<=" else "<", to).holds(value, limits)
            return if (low == false || high == false) {
                false
            } else if (low == null || high == null) {
                null
            } else {
                true
            }
        }

        override fun toString() = (if (fromIncluded) "[" else "(") + "$from..$to" + (if (toIncluded) "]" else ")")
    }

    data object Missing : Tried {
        override fun holds(
            value: Int?,
            limits: Map<String, Int?>,
        ) = value == null

        override fun toString() = "null"
    }

    class Not(
        val tests: List<Tried>,
    ) : Tried {
        override fun holds(
            value: Int?,
            limits: Map<String, Int?>,
        ): Boolean? {
            if (value == null) return false
            val each = tests.map { it.holds(value, limits) }
            return if (true in each) {
                false
            } else if (null in each) {
                null
            } else {
                true
            }
        }

        override fun toString() = "not(${tests.joinToString(", ")})"
    }

    companion object {
        /** The name under which the limits carry how many steps a whole number has. */
        const val UNIT = "unit"
    }
}
