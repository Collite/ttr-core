// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Aggregate
import org.apache.calcite.rel.core.Project
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexDynamicParam
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.type.SqlTypeName
import org.tatrman.translator.framework.RelTreeRexShuttle

/**
 * Write a parameter that is checked for NULL, or counted, with its type:
 * `CAST(? AS TIMESTAMP) IS NULL`, `COUNT(CAST(? AS TIMESTAMP))`.
 *
 * PostgreSQL takes a parameter's type from its surroundings where the client sends none, and these have nothing to take
 * it from. The JDBC driver sends none for a date or a time, so such a statement was refused ("could not determine
 * data type of parameter $1"), with a value in the parameter as well.
 */
internal object CheckedParameterTyping {
    fun apply(rel: RelNode): RelNode {
        val rexBuilder = rel.cluster.rexBuilder
        return object : RelTreeRexShuttle() {
            override fun visitCall(call: RexCall): RexNode {
                val visited = super.visitCall(call)
                if (visited !is RexCall || visited.kind !in CHECKS) return visited
                val operand = typed(visited.operands[0])
                return if (operand === visited.operands[0]) visited else visited.clone(visited.type, listOf(operand))
            }

            override fun visitRel(rel: RelNode): RelNode {
                val project = (rel as? Aggregate)?.input as? Project ?: return rel
                val counted =
                    rel.aggCallList
                        .filter { it.aggregation.kind == SqlKind.COUNT }
                        .flatMap { it.argList }
                val projects = project.projects.mapIndexed { i, p -> if (i in counted) typed(p) else p }
                if (projects == project.projects) return rel
                return rel.copy(
                    rel.traitSet,
                    listOf(project.copy(project.traitSet, project.input, projects, project.rowType)),
                )
            }

            private fun typed(node: RexNode): RexNode =
                if (node is RexDynamicParam && node.type.sqlTypeName != SqlTypeName.ANY) {
                    rexBuilder.makeAbstractCast(node.type, node, false)
                } else {
                    node
                }
        }.rewrite(rel)
    }

    private val CHECKS = setOf(SqlKind.IS_NULL, SqlKind.IS_NOT_NULL)
}
