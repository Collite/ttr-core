// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexNode
import org.apache.calcite.rex.RexShuttle
import org.apache.calcite.rex.RexSubQuery
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.SqlFunctionCategory
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes
import org.tatrman.translator.framework.RelTreeRexShuttle

/**
 * An `x IN (SELECT …)` whose list can hold a NULL, under an operator of its own while a statement becomes a plan, and
 * from the decode until the plan is written again, as a cast is under a [KeptCast].
 *
 * Such an `IN` is unknown where `x` is not found and the list holds a NULL. Calcite's simplifier takes it for a
 * comparison, which is unknown only where one of its operands is NULL. The list is no operand, so for an `x` that is
 * never NULL it made `x NOT IN (…)` out of `(x IN (…)) IS NOT TRUE`, and every row was lost. It did the same with the
 * other three tests, and with a `CASE WHEN x IN (…)` that is a condition or is compared with a value. It knows nothing
 * of this operator and leaves the test.
 *
 * The operator has no name, so that a message that shows a piece of a plan shows the `IN` alone.
 */
internal object KeptIn : SqlFunction(
    "",
    SqlKind.OTHER_FUNCTION,
    ReturnTypes.ARG0,
    null,
    OperandTypes.ANY,
    SqlFunctionCategory.USER_DEFINED_FUNCTION,
) {
    /** [membership] under this operator, or as it is where its list holds no NULL. */
    fun of(
        rexBuilder: RexBuilder,
        membership: RexSubQuery,
    ): RexNode =
        if (membership.rel.rowType.fieldList
                .any { it.type.isNullable }
        ) {
            rexBuilder.makeCall(membership.type, KeptIn, listOf(membership))
        } else {
            membership
        }

    /** [node] with each such `IN` in it under this operator. */
    fun within(
        rexBuilder: RexBuilder,
        node: RexNode,
    ): RexNode =
        node.accept(
            object : RexShuttle() {
                override fun visitCall(call: RexCall): RexNode =
                    if (call.operator === KeptIn) call else super.visitCall(call)

                override fun visitSubQuery(subQuery: RexSubQuery): RexNode {
                    val visited = super.visitSubQuery(subQuery) as RexSubQuery
                    return if (visited.kind == SqlKind.IN) of(rexBuilder, visited) else visited
                }
            },
        )

    /** What stands under this operator, or [node] itself. */
    fun written(node: RexNode): RexNode = if (node is RexCall && node.operator === KeptIn) node.operands[0] else node

    /** [rel] as it is written, without this operator. */
    fun restore(rel: RelNode): RelNode =
        object : RelTreeRexShuttle() {
            override fun visitCall(call: RexCall): RexNode = written(super.visitCall(call))
        }.rewrite(rel)
}
