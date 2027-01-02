// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.translator.functions.RoundingOperators
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.DateText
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

    /** The helpers for a file, for a cast to a number and for decimals, where the [statements] of the script call them. */
    fun forCalls(statements: List<String>): List<String> =
        CALLED.flatMap { (calls, helper) ->
            if (statements.any { line -> calls.any { it in line } }) helper else emptyList()
        }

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

        /** [value] as [type], a number with [digits] after the point, by the helper [name]. */
        fun toNumber(
            value: String,
            type: String,
            digits: Int,
            name: String = TO_NUMBER,
        ): String = "$value.map_batches(lambda s: $name(s, $type, $digits), return_dtype=$type, is_elementwise=True)"

        /** A cast to a date or a timestamp. */
        const val TO_DATE = "_to_date"

        /** A text of the program that stands beside a column. */
        const val BESIDE = "_beside"

        /** A list of such texts behind an `in`. */
        const val ONE_OF = "_one_of"

        /** A product. */
        const val TIMES = "_times"

        /** A sum over groups. */
        const val SUM = "_sum"

        /** The tables of a union, one below the other. */
        const val UNION = "_union"

        /** A join with keys. */
        const val JOIN = "_join"

        private const val ONE_TYPE = "_one_type"

        /** A recipe's step from a number to a decimal, with the digits that it is rounded to next. */
        const val AS_DECIMAL = "_ttrp_as_decimal"

        /** The digits after the point that the step gives. */
        const val DECIMAL_DIGITS = 12

        /** The type that the step gives. */
        const val DECIMAL = "pl.Decimal(38, $DECIMAL_DIGITS)"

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
        private val NUMBER = helper(TO_NUMBER, "s.round(digits, mode=\"half_to_even\" if to == pl.Int64 else away)")

        /**
         * Polars casts no text to a date. It reads one by its form, and a text that has another one ends the script,
         * without the text in the message. A number would become the days since 1970. [DateText] has the forms.
         */
        private val DATES =
            """
            def $TO_DATE(s, to):
                if s.dtype.is_numeric():
                    raise ValueError(f"{s.name}: a number stands where a date is asked for, and a number is not a date")
                if s.dtype != pl.String:
                    return s.cast(to)
                text, day = s.str.strip_chars(" \t\n\r\x0c\x0b"), to == pl.Date
                form = r"^${DateText.DAY}" + ("$" if day else r"(${DateText.TIME})?$")
                text = text.set(~text.str.contains(form), None)
                found = text.str.to_date("%Y-%m-%d", strict=False).cast(pl.Date if day else pl.Datetime("us", "UTC"))
                if not day:
                    text = text.str.replace("T", " ").str.strip_suffix("Z")
                    for time in ("%H:%M", "%H:%M:%S%.f"):
                        more = text.str.to_datetime(f"%Y-%m-%d {time}", time_unit="us", time_zone="UTC", strict=False)
                        found = found.fill_null(more)
                bad = found.null_count() - s.null_count()
                if bad:
                    form = "date. Write 2026-09-18" if day else "timestamp. Write 2026-09-18, or 2026-09-18 10:30:00"
                    raise ValueError(f"{s.name}: {bad} of {len(s)} texts are no {form}")
                return found.cast(to)
            """.trimIndent().lines()

        /** Polars compares no date with a text. The text of a program is a date where the other side is one. */
        private val TEXT_BESIDE =
            """
            def $BESIDE(df, x, text):
                kind = df.head(0).select(x.alias("")).dtypes[0]
                if kind not in (pl.Date, pl.Datetime):
                    return pl.lit(text)
                return pl.lit($TO_DATE(pl.Series("the program", [text]), kind)[0]).cast(kind)
            """.trimIndent().lines()

        /** The same for a list of texts: the table is asked once, and one of them that is no date ends the script. */
        private val TEXTS =
            """
            def $ONE_OF(df, x, texts):
                kind = df.head(0).select(x.alias("")).dtypes[0]
                if kind not in (pl.Date, pl.Datetime):
                    return x.is_in(texts)
                return x.is_in(pl.lit($TO_DATE(pl.Series("the program", texts), kind)).implode())
            """.trimIndent().lines()

        /**
         * Polars keeps the digits of one side and rounds away the rest. A database keeps them all, so one side gets
         * the digits of both before. The table is asked for the types, for the text of a program does not have them.
         */
        private val PRODUCT =
            """
            def $TIMES(df, a, b):
                left, right = df.head(0).select(a.alias("a"), b.alias("b")).dtypes
                if left == pl.Decimal and right == pl.Decimal:
                    digits = left.scale + right.scale
                    if digits > 38:
                        raise ValueError(f"{a} * {b} has {digits} digits after the point, and a decimal has room for 38: "
                                         "give one of them fewer digits before, CAST(x AS decimal(38, 6)), here or in "
                                         "the SQL text that reads it")
                    a = a.cast(pl.Decimal(38, digits))
                return a * b
            """.trimIndent().lines()

        /**
         * Past 38 digits a sum of decimals turns over in Polars, and by a key no version of it says so. So the script
         * adds them up as floats beside it, and ends where that sum has more digits. A float does not tell 38 nines
         * from the next number, so it ends one part in a hundred before the limit: a little early and never late.
         */
        private val TOTAL =
            """
            def $SUM(df, keys, values):
                kind = df.head(0).select(values.alias("")).dtypes[0]
                if kind == pl.Decimal:
                    about = values.cast(pl.Float64).sum().abs().alias("")
                    found = df.group_by(keys).agg(about) if keys else df.select(about)
                    if (found[""].max() or 0) >= 0.99 * 10.0 ** (38 - kind.scale):
                        raise ValueError(f"the sum of {values} has more than 38 digits, and a decimal has no room for "
                                         "them: give it fewer digits after the point before, CAST(x AS decimal(38, 6)), "
                                         "or make it a float, CAST(x AS float), here or in the SQL text that reads it")
                return pl.when(values.count() > 0).then(values.sum()).otherwise(None)
            """.trimIndent().lines()

        /**
         * The type that a database gives to numbers of different [types]: a float where one of them is a float, else a
         * decimal with the most digits after the point. `None` where they are to stay as they are.
         */
        private val TYPE =
            """
            def $ONE_TYPE(types):
                types = {t for t in types if t != pl.Null}
                if len(types) < 2 or any(t is None or not t.is_numeric() for t in types):
                    return None
                digits = [t.scale for t in types if t == pl.Decimal]
                if any(t.is_float() for t in types):
                    return pl.Float64
                return pl.Decimal(38, max(digits)) if digits else None
            """.trimIndent().lines()

        /**
         * Polars gives a decimal the type of the first table. It rounds what has more digits after the point and makes
         * a value empty that has more of them before it. Any two other types of numbers end the script.
         */
        private val TABLES =
            """
            def $UNION(tables):
                for name in tables[0].columns:
                    one = $ONE_TYPE([t.schema.get(name) for t in tables])
                    if one is not None:
                        tables = [t.with_columns(pl.col(name).cast(one)) for t in tables]
                return pl.concat(tables)
            """.trimIndent().lines()

        /**
         * Polars joins only keys of one type. They are compared in it and stay what they are, for a decimal that became
         * a float would lose digits in the next step. So the join goes by copies of the keys. The key that Polars by
         * itself leaves out is taken out before, for its name in the result can belong to another column.
         */
        private val KEYS =
            """
            def $JOIN(left, right, left_on, right_on, how, suffix="_right"):
                one = [$ONE_TYPE([left.schema[a], right.schema[b]]) for a, b in zip(left_on, right_on)]
                if all(t is None for t in one):
                    return left.join(right, left_on=left_on, right_on=right_on, how=how, suffix=suffix)
                by = [f"_ttrp_key{i}" for i in range(len(one))]
                copies = lambda names: [(pl.col(n) if t is None else pl.col(n).cast(t)).alias(k) for n, t, k in zip(names, one, by)]
                left, right = left.with_columns(copies(left_on)), right.with_columns(copies(right_on))
                if how in ("inner", "left"):
                    right = right.drop(set(right_on))
                if how == "right":
                    left = left.drop(set(left_on))
                found = left.join(right, on=by, how=how, suffix=suffix)
                return found.drop([c for c in found.columns if c.startswith("_ttrp_key")])
            """.trimIndent().lines()

        private val CALLED =
            listOf(
                listOf(" = ${PolarsCsv.CHECKED}(") to PolarsCsv.HELPER,
                listOf("lambda s: $TO_NUMBER(s, ") to NUMBER,
                listOf("lambda s: $TO_DATE(s, ", "$BESIDE(", "$ONE_OF(") to DATES,
                listOf("$BESIDE(") to TEXT_BESIDE,
                listOf("$ONE_OF(") to TEXTS,
                listOf("$TIMES(") to PRODUCT,
                listOf("$SUM(") to TOTAL,
                listOf(" = $UNION([", " = $JOIN(") to TYPE,
                listOf(" = $UNION([") to TABLES,
                listOf(" = $JOIN(") to KEYS,
            )

        /** The helper of a recipe's script. */
        val NUMBER_OF_RECIPE = helper(TO_NUMBER_OF_RECIPE, "$AS_DECIMAL(s, digits).round(digits, mode=away)")

        /** The helper [name], which rounds a float by [float]. A text that is no number ends the script with Polars' error. */
        private fun helper(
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
