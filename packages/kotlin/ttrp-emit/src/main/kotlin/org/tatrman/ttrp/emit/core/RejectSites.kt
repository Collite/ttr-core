// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.core

import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.TtrpGraph

/**
 * One elaborated reject site's structural anchors in the graph, as node ids (RJ-P5). Both emit
 * paths — Polars ([org.tatrman.ttrp.emit.polars.PolarsGraphEmitter.partitions]) and PG
 * ([org.tatrman.ttrp.emit.sql.SqlIslandEmitter.countQueries]) — resolve the same three partition
 * frames from these anchors, so the `counts.json` triples they emit agree by construction (the
 * cross-engine agreement the eighth conform point checks).
 *
 *  - [rejectsNodeId] — the reject producer (the `rejects` port's re-wired `.out`, RJ-P1);
 *  - [guardId]       — the guard Project (computes a `_ttrp_v*` validity flag);
 *  - [inFrom]        — the guard's input edge source (`in`): a member node, or the container itself
 *                      when the guard reads an IN port ([PortRef.nodeId] `== container.id`);
 *  - [cleanNodeId]   — the guard's **clean output** (`processed`): the branch-true child, the
 *                      authored op applied to the rows that passed the guard. Counted here — not at
 *                      the terminal OUT ports — so a downstream row-dropping op (the hero's
 *                      `join`+`aggregate`) cannot make `in == processed + rejects` diverge.
 */
data class RejectSitePartition(
    val site: String,
    val rejectsNodeId: String,
    val guardId: String,
    val inFrom: PortRef,
    val cleanNodeId: String,
)

/** Resolves a container's elaborated reject sites (RJ-P1 rewire + T8 branch-lowering) to [RejectSitePartition]s. */
object RejectSites {
    fun of(
        graph: TtrpGraph,
        container: Container,
    ): List<RejectSitePartition> {
        val members = container.memberIds.mapNotNull { graph.nodes[it] }
        return container.portMapping.values.mapNotNull { ref ->
            val authored = graph.synthProvenance[ref.nodeId] ?: return@mapNotNull null
            val guard =
                members.firstOrNull { n ->
                    n is Project && graph.synthProvenance[n.id] == authored && isGuard(n)
                } ?: return@mapNotNull null
            val inEdge =
                graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to.nodeId == guard.id }
                    ?: return@mapNotNull null
            val clean = cleanOutputNode(graph, guard.id, ref.nodeId) ?: return@mapNotNull null
            RejectSitePartition(
                site = graph.nodes[authored]?.label?.substringBefore('#') ?: authored,
                rejectsNodeId = ref.nodeId,
                guardId = guard.id,
                inFrom = inEdge.from,
                cleanNodeId = clean,
            )
        }
    }

    /**
     * The casts of [container] that a guard has judged: by the id of the step behind the guard the positions of their
     * columns. A bad text there is a rejected row. Every other cast ends the run at one, also in a step behind a guard
     * that judges something else, and whoever reads the rejected rows of another step.
     */
    fun judged(
        graph: TtrpGraph,
        container: Container,
    ): Map<String, Set<Int>> =
        container.memberIds
            .mapNotNull { graph.nodes[it] as? Project }
            .filter(::isGuard)
            .mapNotNull { guard ->
                val asked = guard.columns.mapNotNull(::castOf)
                (graph.nodes[graph.synthProvenance[guard.id]] as? Project)?.let { step ->
                    val casts = step.columns.map { c -> (c as? Cast)?.let { it.expr to suffixOf(it.target) } }
                    step.id to casts.indices.filter { casts[it] in asked }.toSet()
                }
            }.toMap()

    /** The text and the type that a validity flag asks for, `internal.is_castable(text, 'int64')`. */
    private fun castOf(flag: Expression): Pair<Expression, String?>? {
        if (flag !is FunctionCall || flag.function.value != "internal.is_castable") return null
        return flag.args[0] to ((flag.args[1] as? Literal)?.value as? LiteralValue.Str)?.value
    }

    /** The name of a cast's target in the validity catalogue, or null where a cast to it never rejects. */
    internal fun suffixOf(target: TtrpType): String? =
        when (target) {
            TtrpType.Integer -> "int64"
            is TtrpType.Decimal -> "decimal18_4"
            TtrpType.Float, TtrpType.Double, TtrpType.Number -> "float64"
            TtrpType.Date -> "date"
            TtrpType.Timestamp, TtrpType.Datetime -> "timestamp"
            TtrpType.Bool -> "bool"
            else -> null
        }

    /** A guard Project computes at least one `_ttrp_v*` validity flag. */
    private fun isGuard(n: Project): Boolean =
        n.columns.indices.any { (n.aliases.getOrNull(it) ?: "").startsWith("_ttrp_v") }

    /**
     * The guard's clean-output node: the child of the branch-true filter. The guard feeds two
     * branch filters (T8-lowered to `.filter(v)` / `.filter(~v)`); the one **not** on the path to
     * the reject producer [rejectNode] is the true (clean) filter, whose child is the processed frame.
     */
    private fun cleanOutputNode(
        graph: TtrpGraph,
        guardId: String,
        rejectNode: String,
    ): String? {
        val filtersFromGuard =
            graph.edges.filter { it.kind == EdgeKind.DATA && it.from.nodeId == guardId }.map { it.to.nodeId }
        val rejectFilter =
            graph.edges
                .firstOrNull { it.kind == EdgeKind.DATA && it.to.nodeId == rejectNode }
                ?.from
                ?.nodeId
        val cleanFilter = filtersFromGuard.firstOrNull { it != rejectFilter } ?: return null
        return graph.edges
            .firstOrNull { it.kind == EdgeKind.DATA && it.from.nodeId == cleanFilter }
            ?.to
            ?.nodeId
    }
}
