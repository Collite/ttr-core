// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.joiner

import org.apache.calcite.sql.validate.SqlValidatorUtil
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.JoinType
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.wire.JoinNames

/**
 * What a projection over a join exposes of each table. The second `id` of a join is `id0` in the plan, and where a
 * table has an `id0` of its own the encoder marks the join's one ([JoinNames]). By name alone the two are not told
 * apart, so such a projection is read by the position of its columns, as the decoder reads it.
 */
internal object JoinSideNames {
    /** A table or an inner query with the names of its columns, in their order. */
    private class Part(
        val plan: PlanNode,
        val names: List<String>,
    )

    /**
     * For a [project] that holds a marked reference: each table or inner query below it, with `its name for a column →
     * exposed name`. Null for a projection without one, and where the columns below are not known.
     */
    fun belowMarked(
        project: ProjectNode,
        model: ModelHandle,
    ): List<Pair<PlanNode, Map<String, String>>>? {
        val references = project.expressionsList.filter { it.expression.exprCase == Expression.ExprCase.COLUMN_REF }
        if (references.none { JoinNames.isMarked(it.expression.columnRef) }) return null
        val parts = partsOf(project.input, model) ?: return null
        val ofTables = parts.flatMap { it.names }
        val ofJoin = joinNames(project.input, model) ?: return null
        val exposed =
            references.associate { named ->
                val reference = named.expression.columnRef
                val table = if (JoinNames.isMarked(reference)) -1 else ofTables.indexOf(reference.name)
                val place = if (table >= 0) table else ofJoin.indexOf(reference.name)
                place to named.alias.ifEmpty { reference.name }
            }
        var start = 0
        return parts.map { part ->
            val first = start.also { start += part.names.size }
            part.plan to
                part.names.indices
                    .mapNotNull { i -> exposed[first + i]?.let { part.names[i] to it } }
                    .toMap()
        }
    }

    private fun partsOf(
        plan: PlanNode,
        model: ModelHandle,
    ): List<Part>? =
        when (plan.nodeCase) {
            PlanNode.NodeCase.JOIN -> {
                val left = partsOf(plan.join.left, model)
                val right = if (showsRight(plan)) partsOf(plan.join.right, model) else emptyList()
                if (left == null || right == null) null else left + right
            }
            PlanNode.NodeCase.FILTER -> partsOf(plan.filter.input, model)
            else -> joinNames(plan, model)?.let { listOf(Part(plan, it)) }
        }

    /** An `EXISTS` join or its opposite has the columns of its left side only. */
    private fun showsRight(plan: PlanNode): Boolean =
        plan.join.joinType != JoinType.SEMI && plan.join.joinType != JoinType.ANTI

    /** The names of the columns of [plan], where a join makes each of them unique as Calcite does. */
    private fun joinNames(
        plan: PlanNode,
        model: ModelHandle,
    ): List<String>? =
        when (plan.nodeCase) {
            PlanNode.NodeCase.JOIN -> {
                val left = joinNames(plan.join.left, model)
                val right = if (showsRight(plan)) joinNames(plan.join.right, model) else emptyList()
                if (left == null || right == null) null else SqlValidatorUtil.uniquify(left + right, true)
            }
            PlanNode.NodeCase.FILTER -> joinNames(plan.filter.input, model)
            PlanNode.NodeCase.PROJECT ->
                plan.project.expressionsList
                    .map { it.alias }
                    .takeIf { "" !in it }
            PlanNode.NodeCase.TABLE_SCAN -> {
                val columns = plan.tableScan.outputColumnsList
                if (columns.any { it.alias.isNotEmpty() && it.alias != it.name }) {
                    columns.map { it.alias.ifEmpty { it.name } }
                } else {
                    model.columns(plan.tableScan.table).map { it.name }.ifEmpty { null }
                }
            }
            else -> null
        }
}
