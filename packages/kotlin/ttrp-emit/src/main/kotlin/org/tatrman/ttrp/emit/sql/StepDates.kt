// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.resolve.ColumnType

/**
 * The dates among the values of a `case` and a `coalesce`. What writes the statement takes every column with a date for
 * a timestamp and only a cast to a date for a date, and it finds no type for the two together. So there each value is
 * cast to the type that the database gives them: a date where all are dates, and else a timestamp. Values of which one
 * has a type that nobody says are left as they are, and so is every statement that could be written before.
 */
internal object StepDates {
    fun written(
        e: Expression,
        typeOf: (ColumnRef) -> String?,
    ): Expression =
        NodeExpressions.rewrite(e) { x ->
            when {
                x is FunctionCall && x.function.name == "coalesce" ->
                    ofOneType(
                        x.args,
                        typeOf,
                    )?.let { x.copy(args = it) }
                x is CaseWhen -> {
                    val values = x.branches.map { it.second } + listOfNotNull(x.elseExpr)
                    ofOneType(values, typeOf)?.let { cast ->
                        x.copy(
                            branches = x.branches.zip(cast) { (condition, _), value -> condition to value },
                            elseExpr = x.elseExpr?.let { cast.last() },
                        )
                    }
                }
                else -> null
            }
        }

    /** The type of values that have the [types] of the statement: the first one, but a timestamp beside a date wins. */
    fun typeOf(types: List<String>): String? =
        types.firstOrNull()?.let { first ->
            if (kindOf(first) == Kind.DATE) types.firstOrNull { kindOf(it) == Kind.TIMESTAMP } ?: first else first
        }

    private enum class Kind { DATE, TIMESTAMP }

    private fun ofOneType(
        values: List<Expression>,
        typeOf: (ColumnRef) -> String?,
    ): List<Expression>? {
        val given = values.filterNot(::isNull)
        val asDate = given.filter(::isWrittenAsDate)
        if (asDate.isEmpty() || asDate.size == given.size) return null
        val kinds = given.map { kindOf(it, typeOf) ?: return null }
        val isDate = Kind.TIMESTAMP !in kinds
        return values.map { value ->
            when {
                isNull(value) || isWrittenAsDate(value) == isDate -> value
                else -> Cast(value, if (isDate) TtrpType.Date else TtrpType.Timestamp, value.location)
            }
        }
    }

    /** Whether the writer of the statement takes [e] for a date. */
    private fun isWrittenAsDate(e: Expression): Boolean =
        when (e) {
            is Cast -> ColumnType.plain(e.target) == TtrpType.Date
            is AggregateCall -> e.function.name in SAME && e.args.all(::isWrittenAsDate)
            else -> valuesOf(e).filterNot(::isNull).let { it.isNotEmpty() && it.all(::isWrittenAsDate) }
        }

    private fun kindOf(
        e: Expression,
        typeOf: (ColumnRef) -> String?,
    ): Kind? =
        when (e) {
            is ColumnRef -> typeOf(e)?.let(::kindOf)
            is Cast -> kindOf(e.target.canonical)
            is AggregateCall ->
                e.args
                    .singleOrNull()
                    ?.takeIf { e.function.name in SAME }
                    ?.let { kindOf(it, typeOf) }
            else -> {
                val kinds = valuesOf(e).filterNot(::isNull).map { kindOf(it, typeOf) }
                if (kinds.isEmpty() || null in kinds) null else kinds.filterNotNull().max()
            }
        }

    private fun valuesOf(e: Expression): List<Expression> =
        when {
            e is FunctionCall && e.function.name == "coalesce" -> e.args
            e is CaseWhen -> e.branches.map { it.second } + listOfNotNull(e.elseExpr)
            else -> emptyList()
        }

    private fun kindOf(spelling: String): Kind? =
        ColumnType.parse(spelling)?.let {
            when {
                it.kind == ColumnType.Kind.DATE -> Kind.DATE
                it.isTimestamp -> Kind.TIMESTAMP
                else -> null
            }
        }

    private fun isNull(e: Expression) = (e as? Literal)?.value == LiteralValue.Null

    private val SAME = setOf("min", "max")
}
