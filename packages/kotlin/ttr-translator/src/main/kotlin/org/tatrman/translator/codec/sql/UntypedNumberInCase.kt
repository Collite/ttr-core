// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexDynamicParam
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.SqlFunctionCategory
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.SqlWriter
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.tatrman.translator.framework.RelTreeRexShuttle

/**
 * For PostgreSQL alone: a parameter without a declared type that is a value of a `CASE` beside an amount or a float.
 *
 *     CASE WHEN ? IS NOT NULL THEN CAST(CAST(? AS VARCHAR) AS NUMERIC) ELSE "amount" END
 *
 * PostgreSQL takes its type from what the client sends, and refuses a text beside a number in one `CASE`. An empty
 * value or a number may be sent as a text. A NUMERIC without digits takes every number as it is, and beside a float it
 * is one. From a float itself PostgreSQL makes a NUMERIC of 15 digits, and from its text one of all of them.
 *
 * Beside whole numbers alone it stays as it is: with a NUMERIC among them `COALESCE(quantity, {p}) / 2` would be 3.5 for
 * a 7, where whole numbers give 3, and the column would be no whole number any more. In `amount - COALESCE({p}, 0)` the
 * amount stands beside the whole `CASE`, and a float in there would take its digits.
 *
 * In `NULLIF({p}, amount)` the amount is compared alone, so the parameter is a NUMERIC in the condition and not the value.
 */
internal object UntypedNumberInCase {
    fun apply(rel: RelNode): RelNode {
        val rexBuilder = rel.cluster.rexBuilder
        return object : RelTreeRexShuttle() {
            override fun visitCall(call: RexCall): RexNode {
                val visited = super.visitCall(call)
                return when {
                    visited !is RexCall -> visited
                    visited.kind == SqlKind.CASE -> ofCase(rexBuilder, visited, valuesOf(visited).any(::isFraction))
                    isRoundedToPlaces(visited) ||
                        (visited.kind in CALCULATED && visited.operands.any(::isFraction)) ->
                        visited.clone(
                            visited.type,
                            visited.operands.map {
                                if (it is RexCall && it.kind == SqlKind.CASE) ofCase(rexBuilder, it, true) else it
                            },
                        )
                    else -> visited
                }
            }
        }.rewrite(rel)
    }

    /** [besideFractions] if the values are mixed or calculated with an amount or a float. */
    private fun ofCase(
        rexBuilder: RexBuilder,
        case: RexCall,
        besideFractions: Boolean,
    ): RexNode {
        val values = if (besideFractions) valuesOf(case).mapNotNull(::untyped).toSet() else emptySet()

        fun numeric(node: RexNode) = rexBuilder.makeCall(NumberOfAnyKind, node)

        fun compared(node: RexCall): RexNode =
            node.clone(
                node.type,
                node.operands.map {
                    when {
                        it is RexCall && node.kind in LINKS && it.kind in LINKS + COMPARED -> compared(it)
                        node.kind in COMPARED &&
                            untyped(it) != null &&
                            (untyped(it) in values || isComparisonOfFractions(node)) -> numeric(it)
                        else -> it
                    }
                },
            )
        return case.clone(
            case.type,
            case.operands.mapIndexed { at, operand ->
                when {
                    operand is RexCall && operand.kind in LINKS + COMPARED -> compared(operand)
                    isValue(case, at) && untyped(operand) in values -> numeric(operand)
                    else -> operand
                }
            },
        )
    }

    /** `CASE` has its conditions and values in turn, and the one of `ELSE` last. */
    private fun isValue(
        case: RexCall,
        at: Int,
    ) = at % 2 == 1 || at == case.operands.size - 1

    private fun valuesOf(case: RexCall) = case.operands.filterIndexed { at, _ -> isValue(case, at) }

    /** In a condition, and in a value too: the simplifier makes `THEN "amount" = ?` of `amount = COALESCE({p}, …)`. */
    private fun isComparisonOfFractions(node: RexNode) =
        node is RexCall && node.kind in COMPARED && node.operands.any(::isFraction)

    /** A number that is no whole one for the plan. A `CASE` beside an amount has such a type, whatever its values are. */
    private fun isFraction(node: RexNode): Boolean =
        (SqlTypeUtil.isNumeric(node.type) && !SqlTypeUtil.isIntType(node.type)) ||
            (node is RexCall && node.kind == SqlKind.CASE && valuesOf(node).any(::isFraction))

    /** PostgreSQL has no `ROUND` of a float to a number of places, and that of a whole number is a NUMERIC anyway. */
    private fun isRoundedToPlaces(call: RexCall) = call.operator.name == "ROUND" && call.operands.size > 1

    private fun untyped(node: RexNode): Int? =
        (node as? RexDynamicParam)?.takeIf { it.type.sqlTypeName == SqlTypeName.ANY }?.index

    private val CALCULATED = setOf(SqlKind.PLUS, SqlKind.MINUS, SqlKind.TIMES, SqlKind.DIVIDE) + SqlKind.COMPARISON

    /** Two conditions on one value are one `SEARCH` for Calcite. */
    private val COMPARED = SqlKind.COMPARISON + SqlKind.SEARCH

    private val LINKS = setOf(SqlKind.AND, SqlKind.OR, SqlKind.NOT)

    private object NumberOfAnyKind : SqlFunction(
        "NUMBER_OF_ANY_KIND",
        SqlKind.OTHER_FUNCTION,
        ReturnTypes.DOUBLE_NULLABLE,
        null,
        OperandTypes.ANY,
        SqlFunctionCategory.USER_DEFINED_FUNCTION,
    ) {
        override fun unparse(
            writer: SqlWriter,
            call: SqlCall,
            leftPrec: Int,
            rightPrec: Int,
        ) {
            val number = writer.startFunCall("CAST")
            val text = writer.startFunCall("CAST")
            call.operand<SqlNode>(0).unparse(writer, 0, 0)
            writer.keyword("AS VARCHAR")
            writer.endFunCall(text)
            writer.keyword("AS NUMERIC")
            writer.endFunCall(number)
        }
    }
}
