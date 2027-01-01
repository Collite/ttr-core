// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.SqlFunctionCategory
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes
import org.apache.calcite.sql.util.SqlShuttle

/**
 * A number in the type that Calcite gives it, written without a cast to that type. It stands in place of a cast that
 * nobody wrote, where the tree needs the type: Calcite holds that a node and its expressions have the same types.
 */
internal class UnwrittenCast private constructor(
    target: RelDataType,
) : SqlFunction(
        // The name holds the type, as for a [KeptCast].
        "NUMBER AS ${target.fullTypeString}",
        SqlKind.OTHER_FUNCTION,
        ReturnTypes.explicit(target),
        null,
        OperandTypes.ANY,
        SqlFunctionCategory.USER_DEFINED_FUNCTION,
    ) {
    companion object {
        fun of(
            rexBuilder: RexBuilder,
            target: RelDataType,
            value: RexNode,
        ): RexNode = rexBuilder.makeCall(target, UnwrittenCast(target), listOf(value))

        /** [statement] with the numbers alone. */
        fun leaveOut(statement: SqlNode): SqlNode =
            statement.accept(
                object : SqlShuttle() {
                    override fun visit(call: SqlCall): SqlNode? =
                        if (call.operator is UnwrittenCast) call.operand<SqlNode>(0).accept(this) else super.visit(call)
                },
            ) ?: statement
    }
}
