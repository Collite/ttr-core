// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.plan.RelOptPredicateList
import org.apache.calcite.plan.RelOptUtil
import org.apache.calcite.rel.RelCollations
import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Aggregate
import org.apache.calcite.rel.core.AggregateCall
import org.apache.calcite.rel.core.Correlate
import org.apache.calcite.rel.core.Filter
import org.apache.calcite.rel.core.Project
import org.apache.calcite.rel.logical.LogicalAggregate
import org.apache.calcite.rel.logical.LogicalFilter
import org.apache.calcite.rel.logical.LogicalProject
import org.apache.calcite.rex.RexInputRef
import org.apache.calcite.rex.RexLiteral
import org.apache.calcite.rex.RexNode
import org.apache.calcite.rex.RexSimplify
import org.apache.calcite.rex.RexUtil
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql2rel.RelDecorrelator
import org.apache.calcite.tools.RelBuilder
import org.apache.calcite.util.ImmutableBitSet
import java.math.BigDecimal

/**
 * Calcite's [RelDecorrelator], without its fault with groups of constants.
 *
 * `GROUP BY TRUE` has no row where its input has none. Calcite makes one of every `EXISTS`, and `SELECT DISTINCT 1` is
 * one too. The decorrelator leaves constants out of the keys. If the input is not tied to an outer row, `GROUP BY ()`
 * remains, which always has a row: the whole inner query becomes one fixed row, and its condition is gone. So such a
 * group is written first as what it means, a total with `HAVING COUNT(*) > 0`.
 */
internal object ConstantGroups {
    fun decorrelate(
        rel: RelNode,
        builder: RelBuilder,
    ): RelNode = RelDecorrelator.decorrelateQuery(if (hasCorrelate(rel)) asTotals(rel) else rel, builder)

    /** Without one the decorrelator changes nothing. */
    private fun hasCorrelate(rel: RelNode): Boolean = rel is Correlate || rel.inputs.any(::hasCorrelate)

    private fun asTotals(rel: RelNode): RelNode {
        val inputs = rel.inputs.map(::asTotals)
        val node = if (inputs == rel.inputs) rel else rel.copy(rel.traitSet, inputs)
        return (node as? Aggregate)?.let(::asTotal) ?: node
    }

    /** [group] as a total, or null where it has another key than constants, or where something in it is tied. */
    private fun asTotal(group: Aggregate): RelNode? {
        if (group.groupCount == 0 || group.groupType != Aggregate.Group.SIMPLE) return null
        val constants = group.groupSet.map { constantAt(group.input, it) ?: return null }
        // The outer columns become keys of a tied one, and it has no row without input as it is.
        if (RelOptUtil.getVariablesUsed(group).isNotEmpty()) return null

        val cluster = group.cluster
        val rex = cluster.rexBuilder
        val calls =
            group.aggCallList.map { it.adaptTo(group.input, it.argList, it.filterArg, false, true) } +
                AggregateCall.create(
                    SqlParserPos.ZERO,
                    SqlStdOperatorTable.COUNT,
                    false,
                    false,
                    false,
                    emptyList(),
                    emptyList(),
                    -1,
                    null,
                    RelCollations.EMPTY,
                    cluster.typeFactory.createSqlType(SqlTypeName.BIGINT),
                    null,
                )
        val total = LogicalAggregate.create(group.input, emptyList(), ImmutableBitSet.of(), null, calls)
        val hasRows =
            rex.makeCall(
                SqlStdOperatorTable.GREATER_THAN,
                rex.makeInputRef(total, calls.lastIndex),
                rex.makeExactLiteral(BigDecimal.ZERO),
            )
        val filtered = LogicalFilter.create(total, hasRows)
        val fields = group.rowType.fieldList
        val values = constants + group.aggCallList.indices.map { rex.makeInputRef(filtered, it) }
        return LogicalProject.create(
            filtered,
            emptyList(),
            // A total can be empty by its type, and what reads the group counts on a value.
            values.mapIndexed { i, value -> rex.ensureType(fields[i].type, value, true) },
            fields.map { it.name },
            emptySet(),
        )
    }

    /** The constant in the column [index] of [rel], also where a step below [rel] makes it, or null. */
    private fun constantAt(
        rel: RelNode,
        index: Int,
    ): RexNode? =
        when (rel) {
            is Filter -> constantAt(rel.input, index)
            is Project -> {
                val value = rel.projects[index]
                if (value is RexInputRef) constantAt(rel.input, value.index) else literal(rel, value)
            }
            else -> null
        }

    /** [value] where Calcite makes a literal of it, as it does of `COALESCE(1, 2)`. */
    private fun literal(
        rel: RelNode,
        value: RexNode,
    ): RexNode? {
        val simplifier = RexSimplify(rel.cluster.rexBuilder, RelOptPredicateList.EMPTY, RexUtil.EXECUTOR)
        return simplifier.simplifyPreservingType(value).takeIf { it is RexLiteral }
    }
}
