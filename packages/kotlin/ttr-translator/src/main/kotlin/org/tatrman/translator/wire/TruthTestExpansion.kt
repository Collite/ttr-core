// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexNode
import org.apache.calcite.rex.RexShuttle
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable

/**
 * `x IS TRUE`, `IS NOT TRUE`, `IS FALSE` and `IS NOT FALSE` as the `CASE` that says the same, for `plan.v1` has no word
 * for them. An author writes them seldom; Calcite does, for `IS DISTINCT FROM` and for a `CASE` with conditions in its
 * branches. When the plan is read again the simplifier makes the short form of it, so the text has that.
 *
 * It works on one expression, as [SearchExpansion] does and for the same reason.
 */
internal object TruthTestExpansion {
    private val OF_FALSE = setOf(SqlKind.IS_FALSE, SqlKind.IS_NOT_FALSE)
    private val MET = setOf(SqlKind.IS_TRUE, SqlKind.IS_FALSE)
    private val TESTS = OF_FALSE + MET + SqlKind.IS_NOT_TRUE

    fun expand(
        rex: RexNode,
        rexBuilder: RexBuilder,
    ): RexNode =
        rex.accept(
            object : RexShuttle() {
                override fun visitCall(call: RexCall): RexNode {
                    val visited = super.visitCall(call)
                    if (visited !is RexCall || visited.kind !in TESTS) return visited
                    val tested = visited.operands[0]
                    val met = visited.kind in MET
                    return rexBuilder.makeCall(
                        SqlStdOperatorTable.CASE,
                        if (visited.kind in OF_FALSE) rexBuilder.makeCall(SqlStdOperatorTable.NOT, tested) else tested,
                        rexBuilder.makeLiteral(met),
                        rexBuilder.makeLiteral(!met),
                    )
                }
            },
        )
}
