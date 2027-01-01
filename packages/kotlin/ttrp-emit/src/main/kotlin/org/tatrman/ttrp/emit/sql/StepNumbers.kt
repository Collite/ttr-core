// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.NodeExpressions

/**
 * The numbers of a program's step on PostgreSQL. A step means the same on every engine, and PostgreSQL has two rules of
 * its own: it cuts off what follows the point where two whole numbers are divided, and it rounds a float on a half to
 * the even number, and to no digits at all. So a quotient of whole numbers is written over a float here, and the
 * rounding of a float as Polars computes it.
 *
 * An SQL text is not written here: it goes to the database as its author wrote it. Nor is a recipe ([EngineRounding]).
 */
internal class StepNumbers(
    /** The type of each parameter, as the program declares it. */
    private val parameters: Map<String, String>,
) {
    /** What PostgreSQL holds a number as. */
    enum class Kind(
        val spelling: String,
    ) {
        WHOLE("int"),
        DECIMAL("decimal"),
        FLOAT("float"),
    }

    /** [e] with its quotients and roundings written for PostgreSQL; [typeOf] says the type of a column. */
    fun written(
        e: Expression,
        typeOf: (ColumnRef) -> String?,
    ): Expression =
        NodeExpressions.rewrite(e) { x ->
            val call = x as? FunctionCall ?: return@rewrite null
            when {
                call.function == CatalogId.DIV -> divided(call, typeOf)
                call.function.name == "round" && kindOf(call.args.first(), typeOf) == Kind.FLOAT -> rounded(call)
                else -> null
            }
        }

    /** Two whole numbers divided, written over a float; null where a side has a point and nothing is to be done. */
    private fun divided(
        e: FunctionCall,
        typeOf: (ColumnRef) -> String?,
    ): Expression? {
        val (above, below) = e.args
        val kinds = e.args.map { kindOf(it, typeOf) }
        if (Kind.DECIMAL in kinds || Kind.FLOAT in kinds) return null
        e.args.firstNotNullOfOrNull { untyped(it, typeOf) }?.let { column ->
            throw TtrpEmitException(
                EmitDiagnosticId.UNTYPED_QUOTIENT,
                detail =
                    "nothing says the type of `${column.column}`, and PostgreSQL cuts off what follows the point " +
                        "where two whole numbers are divided",
                location = column.location,
                suggestedAlternative = TtrpDiagnosticId.EXP_010.suggestedAlternative,
            )
        }
        if (null in kinds) return null
        return e.copy(args = listOf(Cast(above, TtrpType.Double, above.location), below))
    }

    /** The column that leaves the kind of [e] unknown. */
    private fun untyped(
        e: Expression,
        typeOf: (ColumnRef) -> String?,
    ): ColumnRef? {
        if (kindOf(e, typeOf) != null) return null
        return when (e) {
            is ColumnRef -> e
            is FunctionCall -> e.args.firstNotNullOfOrNull { untyped(it, typeOf) }
            is AggregateCall -> e.args.firstNotNullOfOrNull { untyped(it, typeOf) }
            is CaseWhen ->
                (e.branches.map { it.second } + listOfNotNull(e.elseExpr)).firstNotNullOfOrNull { untyped(it, typeOf) }
            else -> null
        }
    }

    /**
     * `round(x, 2)` of a float as Polars has it: a hundred times the number, without its sign, goes to the nearest whole
     * one, a half upwards, and is divided again. Twice the number loses what follows its point, and the half of that
     * goes up: so nothing is added that a float would swallow, and infinity stays what it is. By way of a decimal the
     * last digit would be another where the product lies beside the half: 130.325 * 100 is 13032.499999999998.
     *
     * A number whose product is past the largest float, from about 10^303 on, ends the statement with an error.
     */
    private fun rounded(e: FunctionCall): Expression? {
        val digits = digits(e) ?: return null
        val at = e.location
        val x = e.args.first()

        fun call(
            id: CatalogId,
            vararg of: Expression,
        ) = FunctionCall(id, of.toList(), at)

        fun number(raw: String) = Literal(LiteralValue.Num(raw), at)
        val scale = number("1" + "0".repeat(digits))
        val size = call(ABS, x).let { if (digits == 0) it else call(CatalogId.MUL, it, scale) }
        val halves = call(FLOOR, call(CatalogId.MUL, number("2"), size))
        val signed = call(CatalogId.MUL, call(SIGN, x), call(CEIL, call(CatalogId.DIV, halves, number("2"))))
        return if (digits == 0) signed else call(CatalogId.DIV, signed, scale)
    }

    /** The digits that a `round` keeps; null where the text says none that a whole number of 64 bits can scale by. */
    private fun digits(e: FunctionCall): Int? {
        val given = e.args.getOrNull(1) ?: return 0
        val raw = ((given as? Literal)?.value as? LiteralValue.Num)?.raw
        return raw?.toIntOrNull()?.takeIf { it in 0..MAX_DIGITS }
    }

    /** What PostgreSQL holds [e] as, or null for what is no number or has no type that anybody says. */
    fun kindOf(
        e: Expression,
        typeOf: (ColumnRef) -> String?,
    ): Kind? {
        fun of(x: Expression) = kindOf(x, typeOf)

        fun first(args: List<Expression>) = args.firstOrNull()?.let(::of)

        // A NULL says nothing of the type.
        fun all(values: List<Expression>) = together(values.filterNot(::isNull).map(::of))
        return when (e) {
            is ColumnRef -> kindOf(typeOf(e))
            is ParamRef -> kindOf(parameters[e.name])
            is Cast -> kindOf(e.target.canonical)
            is Literal -> (e.value as? LiteralValue.Num)?.let { if (isWhole(it)) Kind.WHOLE else Kind.DECIMAL }
            is CaseWhen -> all(e.branches.map { it.second } + listOfNotNull(e.elseExpr))
            is AggregateCall ->
                when (e.function.name) {
                    "count" -> Kind.WHOLE
                    "avg" -> first(e.args).let { if (it == Kind.WHOLE) Kind.DECIMAL else it }
                    else -> first(e.args)
                }
            is FunctionCall ->
                when (e.function.name) {
                    "add", "sub", "mul", "coalesce" -> all(e.args)
                    "div" -> all(e.args).let { if (it == Kind.WHOLE) Kind.FLOAT else it }
                    "neg", "abs", "ceil", "floor", "sign", "nullif" -> first(e.args)
                    // Of a whole number too PostgreSQL makes a decimal; to no digits it is the number itself.
                    "round" -> first(e.args).let { if (it == Kind.WHOLE && digits(e) == null) Kind.DECIMAL else it }
                    "length" -> Kind.WHOLE
                    "geo_distance_m" -> Kind.FLOAT
                    else -> null
                }
            else -> null
        }
    }

    /** What PostgreSQL makes of numbers that stand together: a float beside anything is one, else a decimal is. */
    private fun together(kinds: List<Kind?>): Kind? =
        when {
            Kind.FLOAT in kinds -> Kind.FLOAT
            kinds.isEmpty() || null in kinds -> null
            else -> kinds.filterNotNull().max()
        }

    private fun isNull(e: Expression) = (e as? Literal)?.value == LiteralValue.Null

    private fun isWhole(n: LiteralValue.Num) = n.raw.none { it == '.' || it == 'e' || it == 'E' }

    companion object {
        private val ABS = CatalogId("fn.abs")
        private val SIGN = CatalogId("fn.sign")
        private val FLOOR = CatalogId("fn.floor")
        private val CEIL = CatalogId("fn.ceil")

        private const val MAX_DIGITS = 18

        /** The kind of a type's [spelling], `bigint` or `decimal(19, 4)`; null for one that is no number. */
        fun kindOf(spelling: String?): Kind? =
            when (spelling?.substringBefore('(')?.trim()?.lowercase()) {
                "int", "integer", "bigint", "smallint", "tinyint", "long", "int2", "int4", "int8" -> Kind.WHOLE
                "decimal", "numeric", "number", "money" -> Kind.DECIMAL
                "float", "double", "double precision", "real", "float4", "float8" -> Kind.FLOAT
                else -> null
            }
    }
}
