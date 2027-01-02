// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.plan.Context
import org.apache.calcite.plan.Contexts
import org.apache.calcite.plan.RelOptCluster
import org.apache.calcite.plan.RelOptSchema
import org.apache.calcite.plan.RelOptUtil
import org.apache.calcite.rel.core.CorrelationId
import org.apache.calcite.rel.core.JoinRelType
import org.apache.calcite.rel.core.Project
import org.apache.calcite.rex.RexNode
import org.apache.calcite.rex.RexSubQuery
import org.apache.calcite.rex.RexVisitorImpl
import org.apache.calcite.tools.RelBuilder
import org.apache.calcite.tools.RelBuilderFactory
import org.tatrman.translator.wire.KeptIn
import java.util.function.UnaryOperator

/**
 * A select list with an inner query that is tied to the outer row, over a projection: `SELECT x.i, (SELECT MAX(qty) FROM
 * sale WHERE grp = x.g) FROM (SELECT grp AS g, id AS i FROM item) x`.
 *
 * Calcite 1.41 builds such a list twice (`SqlToRelConverter.convertNonAggregateSelectList`). The first time it does not
 * say that the list is tied, so the builder merges it into the projection below and counts its columns anew. It then
 * takes this list, says that it is tied, and lays it over the projection, which is still there: each column is the one
 * that stands at that place now. This builder does not merge a tied list, so the first list is counted as the second.
 *
 * It also keeps its simplifier away from an `IN` whose list can hold a NULL ([KeptIn]); [ColumnFirstPlanner] takes that
 * mark off the whole plan.
 */
internal class TiedSelectList private constructor(
    private val own: Context,
    cluster: RelOptCluster,
    schema: RelOptSchema?,
) : RelBuilder(own, cluster, schema) {
    override fun transform(transform: UnaryOperator<Config>): RelBuilder {
        val config = transform.apply(own.maybeUnwrap(Config::class.java).orElse(Config.DEFAULT))
        return TiedSelectList(Contexts.of(config, own), cluster, relOptSchema)
    }

    override fun project(
        nodes: Iterable<RexNode>,
        fieldNames: Iterable<String?>,
        force: Boolean,
        variablesSet: Iterable<CorrelationId>,
    ): RelBuilder {
        val kept = nodes.map(::kept)
        if (peek() !is Project || variablesSet.any() || kept.none(::isTied)) {
            return super.project(kept, fieldNames, force, variablesSet)
        }
        val unmerged = super.transform { it.withBloat(-1) }.push(build())
        return push(unmerged.project(kept, fieldNames, force).build())
    }

    override fun filter(
        variablesSet: Iterable<CorrelationId>,
        predicates: Iterable<RexNode>,
    ): RelBuilder = super.filter(variablesSet, predicates.map(::kept))

    override fun join(
        joinType: JoinRelType,
        condition: RexNode,
        variablesSet: Set<CorrelationId>,
    ): RelBuilder = super.join(joinType, kept(condition), variablesSet)

    private fun kept(node: RexNode): RexNode = KeptIn.within(rexBuilder, node)

    private fun isTied(node: RexNode): Boolean {
        var tied = false
        node.accept(
            object : RexVisitorImpl<Unit>(true) {
                override fun visitSubQuery(subQuery: RexSubQuery) {
                    if (RelOptUtil.getVariablesUsed(subQuery.rel).isNotEmpty()) tied = true
                    super.visitSubQuery(subQuery)
                }
            },
        )
        return tied
    }

    companion object {
        val FACTORY = RelBuilderFactory { cluster, schema -> TiedSelectList(Contexts.empty(), cluster, schema) }
    }
}
