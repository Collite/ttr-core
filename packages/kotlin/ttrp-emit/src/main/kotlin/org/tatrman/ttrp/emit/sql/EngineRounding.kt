// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.functions.RoundingOperators
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.expr.typed
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.recipe.RecipeTime
import org.tatrman.ttrp.resolve.ColumnType

/**
 * Rounding in a recipe means one thing: a half goes away from zero, a cast to a whole number rounds and never cuts off,
 * and the average of whole numbers is no whole number. Engines differ in all of it, so the recipe's `round`, casts and
 * `avg` are written here as [engine] needs them:
 *
 * | | DuckDB | PostgreSQL | SQL Server |
 * |---|---|---|---|
 * | a float | the step to a decimal | one cast to a decimal; [nearest] | a decimal with six digits more, then as one |
 * | a quotient, an average | a double there: as a float | a decimal | a decimal |
 * | a cast to a whole number | rounds a decimal | `ROUND` first where the number is computed | cuts off: `ROUND` first |
 * | `avg` of whole numbers | has digits | has digits | over a decimal |
 *
 * SQL Server averages whole numbers to a whole one. PostgreSQL does not, but the server that reads the statement again
 * takes the average, and what is computed of it, for a whole number and leaves a cast to one out; a `ROUND` stays. That
 * server would drop DuckDB's step too, so a float of PostgreSQL takes the one cast to its digits. That reads 15 digits
 * of the number and would change a whole one of 16, so a float becomes a whole number in a way of its own ([nearest]).
 *
 * It goes by the type that the recipe's lowering has written on the number ([Expression.type]). A number without one is
 * left to the engine, and so is everything in a program, where nobody writes any.
 */
internal class EngineRounding(
    private val engine: SqlDialect,
) {
    /** [node] with its roundings written for the engine. */
    fun of(node: Node): Node = NodeExpressions.map(node, ::of)

    fun of(e: Expression): Expression = NodeExpressions.rewrite(e) { written(it)?.typed(it.type) }

    private fun written(e: Expression): Expression? =
        when (e) {
            is Cast -> cast(e)
            is FunctionCall -> if (e.function.name == "round") round(e) else null
            is AggregateCall -> if (e.function.name == "avg") average(e) else null
            else -> null
        }

    private fun round(e: FunctionCall): Expression? {
        val value = e.args.firstOrNull() ?: return null
        val held = Held.of(value.type) ?: return null
        val places = RecipeTime.places(e) ?: 0
        val isFloat = held == Held.Float
        val made =
            when (engine) {
                SqlDialect.DUCKDB -> if (held.isDoubleInDuckDb) shortest(value) else return null
                SqlDialect.POSTGRESQL ->
                    when {
                        !isFloat -> return null
                        places == 0 -> return decimal(nearest(value), 0)
                        // Rounded once: 14.5 to tens is 10, and by way of 15 it would be 20.
                        places > 0 -> return decimal(value, places)
                        else -> decimal(value, GUARD)
                    }
                SqlDialect.MSSQL ->
                    if (isFloat) decimal(value, GUARD + places.coerceAtLeast(0)) else return null
                else -> return null
            }
        return e.copy(args = listOf(made) + e.args.drop(1))
    }

    private fun cast(e: Cast): Expression? {
        val held = Held.of(e.expr.type) ?: return null
        val target = ColumnType.plain(e.target)
        val digits =
            when (target) {
                TtrpType.Integer -> 0
                is TtrpType.Decimal -> target.scale ?: 0
                else -> return null
            }
        val made =
            when (engine) {
                SqlDialect.DUCKDB -> e.expr.takeIf { held.isDoubleInDuckDb }?.let(::shortest)
                SqlDialect.POSTGRESQL ->
                    when {
                        digits != 0 -> null
                        held.isComputed -> FunctionCall(ROUND, listOf(e.expr), e.expr.location)
                        else -> e.expr.takeIf { held == Held.Float && target == TtrpType.Integer }?.let(::nearest)
                    }
                SqlDialect.MSSQL ->
                    if (target == TtrpType.Integer) whole(e.expr, held) else fewer(e.expr, held, digits)
                else -> null
            }
        return made?.let { e.copy(expr = it) }
    }

    /**
     * The whole number nearest to the float [x] on PostgreSQL. Its cast keeps every digit and takes the even one at a
     * half, so only a half is written: what lies 0.5 beside the cast, read to the twelve digits of DuckDB's step. A half
     * that is computed misses by a bit, 0.145 * 100 is 14.499999999999998.
     */
    private fun nearest(x: Expression): Expression {
        val at = x.location

        fun call(
            id: CatalogId,
            vararg of: Expression,
        ) = FunctionCall(id, of.toList(), at)
        val half = Literal(LiteralValue.Num("0.5"), at)
        val whole = Cast(x, BIGINT, at)
        val beside = call(ABS, Cast(call(CatalogId.SUB, x, whole), TtrpType.Decimal(WIDTH, STEP), at))
        val away = call(CatalogId.ADD, x, call(CatalogId.MUL, call(SIGN, x), half))
        return CaseWhen(listOf(call(CatalogId.EQ, beside, half) to Cast(away, BIGINT, at)), whole, at)
    }

    /** What SQL Server casts to a whole number, rounded; null for a number that has no digits to cut off. */
    private fun whole(
        value: Expression,
        held: Held,
    ): Expression? {
        val exact =
            when (held) {
                Held.Float -> decimal(value, GUARD)
                Held.Open -> value
                is Held.Digits ->
                    when {
                        held.after == 0 -> return null
                        // `ROUND` keeps the type of its number: 999.50 as a decimal(5,2) would have no room for 1000.
                        held.all != null && held.all < WIDTH -> decimal(value, held.after)
                        else -> value
                    }
            }
        return toWhole(exact)
    }

    private fun toWhole(value: Expression) =
        FunctionCall(ROUND, listOf(value, Literal(LiteralValue.Num("0"), value.location)), value.location)

    /**
     * SQL Server's cast of a float to a decimal goes by the double itself, 1.00499…, so it gets digits to spare. And of
     * a cast to a decimal without digits and one to a whole number the server leaves the second, which cuts off.
     */
    private fun fewer(
        value: Expression,
        held: Held,
        digits: Int,
    ): Expression? =
        when {
            held == Held.Float -> decimal(value, digits + GUARD)
            held.isComputed && digits == 0 -> toWhole(value)
            else -> null
        }

    private fun average(e: AggregateCall): Expression? {
        val value = e.args.singleOrNull()?.takeIf { Held.of(it.type) == Held.WHOLE } ?: return null
        return if (engine == SqlDialect.MSSQL) e.copy(args = listOf(decimal(value, 0))) else null
    }

    private fun decimal(
        value: Expression,
        digits: Int,
    ) = Cast(value, TtrpType.Decimal(WIDTH, digits.coerceAtMost(WIDTH)), value.location)

    private fun shortest(value: Expression) = FunctionCall(AS_DECIMAL, listOf(value), value.location)

    /** How an engine holds a number. */
    private sealed interface Held {
        val isDoubleInDuckDb: Boolean get() = false

        /** A number with digits that is no column's: what an average or a quotient gives, and what is made of it. */
        val isComputed: Boolean get() = false

        /** A decimal with [after] digits after the point, and [all] of them where the type says so. */
        data class Digits(
            val after: Int,
            val all: Int?,
        ) : Held {
            override val isComputed get() = after > 0 && all == null
        }

        /** A decimal whose digits nobody knows: a quotient and an average are ones, and doubles in DuckDB. */
        data object Open : Held {
            override val isDoubleInDuckDb get() = true
            override val isComputed get() = true
        }

        data object Float : Held {
            override val isDoubleInDuckDb get() = true
        }

        companion object {
            val WHOLE = Digits(0, 0)

            fun of(type: TtrpType?): Held? {
                val plain = type?.let { ColumnType.plain(it) } ?: return null
                return when {
                    plain == TtrpType.Integer -> WHOLE
                    RecipeTime.isFloat(plain) -> Float
                    plain is TtrpType.Decimal -> plain.scale?.let { Digits(it, plain.precision) } ?: Open
                    else -> null
                }
            }
        }
    }

    private companion object {
        private val ROUND = CatalogId("fn.round")
        private val ABS = CatalogId("fn.abs")
        private val SIGN = CatalogId("fn.sign")
        private val BIGINT = TtrpType.Named("bigint")
        private val AS_DECIMAL = CatalogId("fn.${RoundingOperators.AS_DECIMAL_CODE}")

        /** The digits of the widest decimal that a statement carries. */
        private const val WIDTH = 19

        /** The digits after the point that DuckDB's step to a decimal keeps. */
        private const val STEP = 12

        /** The digits to spare where SQL Server makes a decimal of a float. */
        private const val GUARD = 6
    }
}
