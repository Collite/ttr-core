// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexLiteral
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.type.SqlTypeUtil
import org.tatrman.translator.framework.RelTreeRexShuttle
import java.math.BigDecimal

/**
 * Writes the numbers that a column is compared with in one way, so that Calcite can compare them with each other.
 *
 *     price BETWEEN COALESCE({p}, 0) AND 100
 *
 * The simplifier looks for the range that two conditions on one column leave. A model calls each column with decimals a
 * float, so `0` and `100` are cast to one. Calcite keeps such a number as a `Double` or as a `BigDecimal`, as the cast was worked
 * out at one place or at another, and it ends with a `ClassCastException` when it compares the two.
 *
 * Only what is compared is changed, also as a value of a `CASE` there: a comparison is the same for both. In a division
 * the cast decides if whole numbers are divided.
 */
internal object ExactBounds {
    fun apply(rel: RelNode): RelNode {
        val rexBuilder = rel.cluster.rexBuilder
        return object : RelTreeRexShuttle() {
            override fun visitCall(call: RexCall): RexNode {
                val visited = super.visitCall(call)
                return if (visited is RexCall && visited.kind in SqlKind.COMPARISON) {
                    visited.clone(visited.type, visited.operands.map { exact(rexBuilder, it) })
                } else {
                    visited
                }
            }
        }.rewrite(rel)
    }

    private fun exact(
        rexBuilder: RexBuilder,
        side: RexNode,
    ): RexNode =
        when {
            SqlTypeUtil.isApproximateNumeric(side.type) && numberIn(side) != null ->
                rexBuilder.makeExactLiteral(numberIn(side), side.type)
            side !is RexCall -> side
            side.kind == SqlKind.CASE -> {
                val last = side.operands.size - 1
                // Its conditions and values come in turn, and the value of `ELSE` last.
                val values =
                    side.operands.mapIndexed { at, it ->
                        if (at % 2 == 1 ||
                            at == last
                        ) {
                            exact(rexBuilder, it)
                        } else {
                            it
                        }
                    }
                side.clone(side.type, values)
            }
            else -> side
        }

    /** The number that [node] is, also in a cast that nobody wrote. An author's own cast is another kind of call. */
    private fun numberIn(node: RexNode): BigDecimal? =
        when {
            node is RexCall && node.kind == SqlKind.CAST -> numberIn(node.operands[0])
            node !is RexLiteral -> null
            else ->
                when (val number = node.getValueAs(Comparable::class.java)) {
                    is BigDecimal -> number
                    is Double -> if (number.isFinite()) BigDecimal.valueOf(number) else null
                    else -> null
                }
        }
}
