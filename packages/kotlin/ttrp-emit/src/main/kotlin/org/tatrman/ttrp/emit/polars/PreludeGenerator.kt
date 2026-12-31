// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.translator.functions.RoundingOperators
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.Project

/**
 * Generates the inline Polars prelude — **only** the enforcement helpers the island actually
 * references (Q9 items 4–6, E-c). Needs-analysis scans the island's expression IR for explicit
 * [Cast]s to decimal / datetime types (the emit-boundary enforcement points); nothing special →
 * zero prelude lines. Helpers are pure Python over `polars` only (dependency-free), emitted in a
 * deterministic (name-sorted) order.
 */
class PreludeGenerator {
    private enum class Helper(
        val fnName: String,
        val body: List<String>,
    ) {
        DECIMAL(
            "_ttrp_decimal",
            listOf(
                "def _ttrp_decimal(df, col, precision, scale):",
                "    return df.with_columns(pl.col(col).cast(pl.Decimal(precision, scale)))",
            ),
        ),
        DT_UTC_US(
            "_ttrp_dt_utc_us",
            listOf(
                "def _ttrp_dt_utc_us(df, cols):",
                "    return df.with_columns([pl.col(c).cast(pl.Datetime(\"us\", \"UTC\")) for c in cols])",
            ),
        ),
    }

    /** The helper for a cast to a number, where the [statements] of the script call it. */
    fun forCalls(statements: List<String>): List<String> =
        if (statements.any { "lambda s: $TO_NUMBER(s, " in it }) NUMBER else emptyList()

    fun forSteps(steps: List<PolarsStep>): List<String> {
        val needed = sortedSetOf<Helper>(compareBy { it.fnName })
        steps.forEach { step -> expressionsOf(step.node).forEach { scan(it, needed) } }
        return needed.flatMap { it.body }
    }

    private fun scan(
        e: Expression,
        acc: MutableSet<Helper>,
    ) {
        when (e) {
            is Cast -> {
                when (e.target) {
                    is TtrpType.Decimal -> acc += Helper.DECIMAL
                    TtrpType.Datetime, TtrpType.Timestamp -> acc += Helper.DT_UTC_US
                    else -> {}
                }
                scan(e.expr, acc)
            }
            is FunctionCall -> e.args.forEach { scan(it, acc) }
            is AggregateCall -> e.args.forEach { scan(it, acc) }
            is IsNull -> scan(e.expr, acc)
            is InList -> {
                scan(e.expr, acc)
                e.items.forEach { scan(it, acc) }
            }
            is CaseWhen -> {
                e.branches.forEach {
                    scan(it.first, acc)
                    scan(it.second, acc)
                }
                e.elseExpr?.let { scan(it, acc) }
            }
            else -> {}
        }
    }

    private fun expressionsOf(node: org.tatrman.ttrp.graph.model.Node): List<Expression> =
        when (node) {
            is Filter -> listOfNotNull(node.predicate)
            is Project -> node.columns
            is Aggregate -> node.aggregations.map { it.value } + listOfNotNull(node.having)
            is Join -> listOfNotNull(node.on)
            else -> emptyList()
        }

    companion object {
        const val TO_NUMBER = "_to_number"

        /** The same for a recipe, which has one way to round for all its engines. */
        const val TO_NUMBER_OF_RECIPE = "_ttrp_to_number"

        /** A recipe's step from a number to a decimal, with the digits that it is rounded to next. */
        const val AS_DECIMAL = "_ttrp_as_decimal"

        /** The type that the step gives. */
        const val DECIMAL = "pl.Decimal(38, 12)"

        /** A float is read by its 15 digits, as in DuckDB ([RoundingOperators]), and any other number by its text. */
        val AS_DECIMAL_OF_RECIPE =
            """
            def $AS_DECIMAL(s, digits):
                if s.dtype != pl.Float64:
                    return s.cast(pl.String).cast($DECIMAL)
                exact = ${RoundingOperators.exactFrom(1)} if digits > 0 else ${RoundingOperators.exactFrom(0)}
                read = lambda v: "%.15g" % v if abs(v) < exact else "%.6f" % v
                return s.map_elements(read, return_dtype=pl.String).cast($DECIMAL)
            """.trimIndent().lines()

        /** A database rounds a half away from zero, and a float to the even number where the number is a whole one. */
        private val NUMBER = toNumber(TO_NUMBER, "s.round(digits, mode=\"half_to_even\" if to == pl.Int64 else away)")

        /** The helper of a recipe's script. */
        val NUMBER_OF_RECIPE = toNumber(TO_NUMBER_OF_RECIPE, "$AS_DECIMAL(s, digits).round(digits, mode=away)")

        /** The helper [name], which rounds a float by [float]. A text that is no number ends the script with Polars' error. */
        private fun toNumber(
            name: String,
            float: String,
        ) = """
            def $name(s, to, digits):
                away = "half_away_from_zero"
                if s.dtype == pl.String:
                    text = s.str.strip_chars()
                    rounded = text.cast(pl.Decimal(38, max(18, digits)), strict=False).round(digits, mode=away)
                    found = pl.select(pl.coalesce(rounded.cast(to, strict=False), text.cast(to, strict=False))).to_series()
                    return found if found.null_count() == s.null_count() else text.cast(to)
                if s.dtype == pl.Decimal:
                    s = s.round(digits, mode=away)
                elif s.dtype.is_float():
                    s = $float
                return s.cast(to)
            """.trimIndent().lines()
    }
}
