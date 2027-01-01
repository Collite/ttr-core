// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.collapse

import org.tatrman.ttrp.graph.capability.InvocationResult
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Store
import org.tatrman.ttrp.graph.model.Transfer
import org.tatrman.ttrp.graph.model.TtrpGraph

/** An island (collapsed container) in the derived execution graph (B-T6 derived-only). */
data class Island(
    val id: String,
    val name: String,
    val engine: String,
    val invocation: String?,
    val memberIds: List<String>,
    /**
     * PL-P2.S1 (F-4-iv): the source island this one runs on-failure-of, or null for an ordinary
     * happy-path island. An on-failure island is EXCLUDED from wave levelling (it never runs in
     * the happy path) and carried into the manifest as `island.onFailureOf` (an error edge).
     */
    val onFailureOf: String? = null,
    /** PL-P2.S1 (F-4-ii): manifest-declared per-island retry count (`retries N`), or null. */
    val retries: Int? = null,
)

/**
 * A movement step in the execution graph (contracts §5 `transfers/`). It leads to an island, or to none where it only
 * writes the files of [sinks].
 */
data class TransferStep(
    val id: String,
    val fromIsland: String?,
    val toIsland: String?,
    val via: String?,
    val format: String,
    /** The displays and the stores outside every container whose files the script of this step writes, by node id. */
    val sinks: List<String> = emptyList(),
    /** The step whose script writes this one's file too, for the database is asked once; null where it has its own. */
    val with: String? = null,
)

/**
 * The derived execution/orchestration graph (B-T6): islands + transfers + waves.
 * `waves[n]` = execution nodes whose predecessors all sit in earlier waves (F-a β);
 * SS pairs co-launch (forced into the same wave). Cross-container data ⇒ FS.
 */
data class ExecutionGraph(
    val islands: List<Island>,
    val transfers: List<TransferStep>,
    val displays: List<String>,
    val stores: List<String>,
    val waves: List<List<String>>,
)

class ContainerCollapse(
    private val invocations: InvocationResult,
) {
    fun collapse(graph: TtrpGraph): ExecutionGraph {
        val islands =
            graph.containers.values.map { c ->
                Island(
                    c.id,
                    c.label,
                    c.target,
                    invocations.byContainer[c.id]?.invocation?.delivery,
                    c.memberIds,
                    onFailureOf = c.onFailureOf,
                    retries = c.retries,
                )
            }
        // PL-P2.S1 (F-4-iv): on-failure islands do NOT participate in happy-path wave levelling
        // (they run iff their source failed, via the manifest error edge). Exclude them — and any
        // transfer/edge touching them — from the wave graph; they still appear in `islands` with
        // `onFailureOf` set so the executor (Radegast, PL-P2.S4) can attach the error edge.
        val onFailureIds = islands.filter { it.onFailureOf != null }.map { it.id }.toSet()
        val crossings =
            graph.nodes.values.filterIsInstance<Transfer>().map { t ->
                TransferStep(t.id, fromIsland(graph, t.id), toIsland(graph, t.id), t.via, t.format)
            }
        val transfers = askingOnce(graph, crossings, onFailureIds)
        val displays =
            graph.nodes.values
                .filterIsInstance<Display>()
                .map { it.name }
                .sorted()
        val stores =
            graph.nodes.values
                .filterIsInstance<Store>()
                .filter { !it.id.contains("~store") }
                .map { it.target }
                .sorted()

        // Execution-graph adjacency (B-T6 derived-only): islands + transfers as nodes.
        // Each transfer sits between its from/to islands (island → transfer → island).
        // Same-engine cross-container data edges and explicit control edges collapse to
        // island→island; SS pairs co-launch.
        val waveTransfers = transfers.filter { it.fromIsland !in onFailureIds && it.toIsland !in onFailureIds }
        val scripts = waveTransfers.filter { it.with == null }.map { it.id }
        val execNodes = islands.filter { it.id !in onFailureIds }.map { it.id } + scripts
        val adj = LinkedHashMap<String, MutableSet<String>>()
        val ssPairs = mutableListOf<Pair<String, String>>()
        val controls = mutableListOf<Pair<String, String>>()
        val asking = mutableListOf<Pair<String, String>>()
        execNodes.forEach { adj[it] = linkedSetOf() }
        for (t in waveTransfers) {
            val script = t.with ?: t.id
            if (t.fromIsland != null) {
                adj[t.fromIsland]?.add(script)
                asking += t.fromIsland to script
            }
            if (t.toIsland != null) adj[script]?.add(t.toIsland)
        }
        for (e in graph.edges) {
            val fromC = containerIdOf(graph, e.from.nodeId) ?: continue
            val toC = containerIdOf(graph, e.to.nodeId) ?: continue
            if (fromC == toC) continue
            if (fromC in onFailureIds || toC in onFailureIds) continue
            when (e.kind) {
                EdgeKind.CONTROL_FS -> {
                    adj[fromC]?.add(toC)
                    controls += fromC to toC
                }
                EdgeKind.CONTROL_SS -> ssPairs += fromC to toC
                EdgeKind.DATA -> { // same-engine crossing ⇒ FS (no transfer)
                    adj[fromC]?.add(toC)
                    asking += fromC to toC
                }
            }
        }
        // What comes after a text comes after everybody who asks the database for its rows again, too: the script that
        // writes them into a file, and a container on the same database. Where the program itself has such a container
        // after it or beside it, that order stays.
        for ((text, next) in controls) {
            for ((_, reader) in asking.filter { it.first == text }) {
                if (!reaches(adj, ssPairs, next, reader)) adj[reader]?.add(next)
            }
        }
        val waves = computeWaves(execNodes, adj, ssPairs)
        return ExecutionGraph(islands, transfers, displays, stores, waves)
    }

    /**
     * An SQL text that `psql` runs prints its rows and writes no file. So a script of its own asks the database for
     * them again. It does so once for each output, however many take it: the first of the [crossings] writes the files
     * of the others, of the displays and of the stores as well, and all of them have the same rows. Where no container
     * on another engine takes the output, a step is added for the displays and the stores.
     */
    private fun askingOnce(
        graph: TtrpGraph,
        crossings: List<TransferStep>,
        onFailureIds: Set<String>,
    ): List<TransferStep> {
        val texts =
            graph.containers.values
                .filter { it.verbatimFragment != null }
                .filter { invocations.byContainer[it.id]?.invocation?.delivery == PSQL }
                .map { it.id }
                .toSet()
        val sinks =
            graph.edges
                .filter { it.kind == EdgeKind.DATA && it.from.nodeId in texts && isResult(graph, it.to.nodeId) }
                .groupBy({ it.from }, { it.to.nodeId })
        val first = mutableMapOf<PortRef, String>()
        val shared =
            crossings.map { step ->
                val output = outputOf(graph, step.id)
                if (output?.nodeId !in texts || step.fromIsland in onFailureIds || step.toIsland in onFailureIds) {
                    return@map step
                }
                when (val before = first.putIfAbsent(output!!, step.id)) {
                    null -> step.copy(sinks = sinks[output].orEmpty())
                    else -> step.copy(with = before)
                }
            }
        val alone =
            sinks.filterKeys { it !in first }.map { (output, ids) ->
                TransferStep("${output.nodeId}~rows", output.nodeId, null, output.port, "arrow-ipc", ids)
            }
        return shared + alone
    }

    /** A display or a store of the program; the plan adds stores of its own for what goes to another engine. */
    private fun isResult(
        graph: TtrpGraph,
        nodeId: String,
    ): Boolean = graph.nodes[nodeId].let { it is Display || it is Store && "~store" !in it.id }

    /** The output whose rows the transfer [transferId] takes. */
    private fun outputOf(
        graph: TtrpGraph,
        transferId: String,
    ): PortRef? {
        val store =
            graph.edges
                .firstOrNull { it.to.nodeId == transferId }
                ?.from
                ?.nodeId ?: return null
        return graph.edges.firstOrNull { it.to.nodeId == store }?.from
    }

    /** The container id for [nodeId] — itself if it IS a container, else its owner. */
    private fun containerIdOf(
        graph: TtrpGraph,
        nodeId: String,
    ): String? = graph.containers[nodeId]?.id ?: graph.containerOf(nodeId)?.id

    private fun fromIsland(
        graph: TtrpGraph,
        transferId: String,
    ): String? {
        val src = outputOf(graph, transferId)?.nodeId ?: return null
        return (graph.containers[src] ?: graph.containerOf(src))?.id
    }

    private fun toIsland(
        graph: TtrpGraph,
        transferId: String,
    ): String? {
        val loadId =
            graph.edges
                .firstOrNull { it.from.nodeId == transferId }
                ?.to
                ?.nodeId ?: return null
        val dst =
            graph.edges
                .firstOrNull { it.from.nodeId == loadId }
                ?.to
                ?.nodeId ?: return null
        return (graph.containers[dst] ?: graph.containerOf(dst))?.id
    }

    /** Does [to] start with [from] or after it? */
    private fun reaches(
        adj: Map<String, Set<String>>,
        ssPairs: List<Pair<String, String>>,
        from: String,
        to: String,
    ): Boolean {
        val seen = linkedSetOf(from)
        val open = ArrayDeque(seen)
        while (open.isNotEmpty()) {
            val node = open.removeFirst()
            val beside = ssPairs.mapNotNull { (a, b) -> if (a == node) b else a.takeIf { b == node } }
            for (next in adj[node].orEmpty() + beside) if (seen.add(next)) open += next
        }
        return to in seen
    }

    /**
     * Topological levels (F-a β longest-path); SS pairs forced into the same wave (max of their
     * natural waves). The SS co-launch raises the lower endpoint, so it must be re-propagated to
     * FS/data dependents — otherwise a node `after` a raised SS island could land in an earlier
     * wave than its predecessor. We therefore relax edges + apply SS co-launch to a fixpoint;
     * levels only ever increase and are bounded by the node count, so this terminates. The graph
     * is acyclic (CTL-002), so the fixpoint is the exact longest-path assignment.
     */
    private fun computeWaves(
        nodes: List<String>,
        adj: Map<String, Set<String>>,
        ssPairs: List<Pair<String, String>>,
    ): List<List<String>> {
        val level = LinkedHashMap<String, Int>()
        nodes.forEach { level[it] = 0 }
        var changed = true
        var guard = nodes.size + 1
        while (changed && guard-- > 0) {
            changed = false
            for ((u, tos) in adj) {
                for (v in tos) {
                    val cand = (level[u] ?: 0) + 1
                    if (cand > (level[v] ?: 0)) {
                        level[v] = cand
                        changed = true
                    }
                }
            }
            // SS co-launch: raise the lower endpoint to the higher (positive co-start).
            for ((a, b) in ssPairs) {
                val m = maxOf(level[a] ?: 0, level[b] ?: 0)
                if ((level[a] ?: 0) != m) {
                    level[a] = m
                    changed = true
                }
                if ((level[b] ?: 0) != m) {
                    level[b] = m
                    changed = true
                }
            }
        }
        val maxLevel = level.values.maxOrNull() ?: -1
        return (0..maxLevel)
            .map { lvl ->
                nodes.filter { (level[it] ?: 0) == lvl }.sorted()
            }.filter { it.isNotEmpty() }
    }

    private companion object {
        const val PSQL = "psql"
    }
}
