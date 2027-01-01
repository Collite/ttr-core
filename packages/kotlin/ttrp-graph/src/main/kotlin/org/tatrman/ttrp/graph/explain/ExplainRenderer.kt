// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.explain

import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.graph.collapse.ExecutionGraph
import org.tatrman.ttrp.graph.collapse.TransferStep
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.movement.HandOver
import org.tatrman.ttrp.graph.rewrite.AppliedRewrite

/**
 * Deterministic plain-text `ttrp explain` (S4 / contracts §4): normalized graph
 * summary, placements, applied rewrites, island→payload map, and waves. Field order
 * fixed; no timestamps, no absolute paths (golden-stability). Emit payloads are P3;
 * here we render the payload *kind* (sql|python) + invocation.
 */
object ExplainRenderer {
    fun render(
        program: String,
        graph: TtrpGraph,
        exec: ExecutionGraph,
        rewrites: List<AppliedRewrite>,
        bound: BoundWorld,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("== ttrp explain: $program ==")
        sb.appendLine()

        sb.appendLine("islands:")
        for (island in exec.islands) {
            val payload =
                if (island.invocation == "sql-text") {
                    // AG-P0: a host-executed island is one self-contained statement per OUT port.
                    sqlTextPayload(graph, island.id, island.name)
                } else {
                    payloadKind(bound, island.engine)
                }
            sb.appendLine(
                "  ${island.name}  engine=${island.engine}  invocation=${island.invocation ?: "-"}  payload=$payload",
            )
        }
        sb.appendLine()

        sb.appendLine("movement:")
        val itself = graph.edges.filter { HandOver.way(graph, bound, it) == HandOver.Way.ITSELF }
        if (exec.transfers.isEmpty() && itself.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            for (t in exec.transfers) {
                val from = islandName(exec, t.fromIsland)
                if (t.toIsland != null || t.sinks.isEmpty()) {
                    sb.appendLine("  $from -> ${islandName(exec, t.toIsland)}  via=${t.via ?: "-"}  format=${t.format}")
                }
                for (sink in results(graph, t)) sb.appendLine("  $from -> $sink  format=${t.format}")
            }
            for (arrow in itself) {
                val from = islandName(exec, arrow.from.nodeId)
                val to = islandName(exec, arrow.to.nodeId)
                sb.appendLine("  $from -> $to  via=${arrow.to.port}  format=arrow-ipc")
            }
        }
        sb.appendLine()

        sb.appendLine("leaves:")
        exec.displays.forEach { sb.appendLine("  display $it") }
        exec.stores.forEach { sb.appendLine("  store $it") }
        sb.appendLine()

        sb.appendLine("applied rewrites:")
        if (rewrites.isEmpty()) {
            sb.appendLine("  (none)")
        } else {
            for (r in rewrites) {
                sb.appendLine("  ${r.rule}  (${r.engine ?: "-"}): ${r.before}")
            }
        }
        sb.appendLine()

        sb.appendLine("placements:")
        for (island in exec.islands) {
            for (memberId in island.memberIds) {
                val node = graph.nodes[memberId]
                // RJ-P1 (1.3.8): a synthesized reject node renders indented UNDER its authored node,
                // not as a top-level placement — the elaborated cluster reads as one unit.
                if (memberId in graph.synthProvenance) continue
                val label = node?.label ?: memberId
                // E-d: render the er origin (provenance) after a rewritten node, er-first.
                val prov = node?.provenance?.let { "  (er ${it.originQname})" } ?: ""
                sb.appendLine("  $label -> ${island.name}/${island.engine}$prov")
                island.memberIds
                    .filter { graph.synthProvenance[it] == memberId }
                    .forEach { childId ->
                        sb.appendLine("    ↳ ${graph.nodes[childId]?.label ?: childId} (rejects)")
                    }
            }
        }
        sb.appendLine()

        sb.appendLine("waves:")
        exec.waves.forEachIndexed { i, wave ->
            val names = wave.map { execLabel(graph, exec, it) }
            sb.appendLine("  wave $i: ${names.joinToString(", ")}")
        }
        return sb.toString().trimEnd() + "\n"
    }

    private fun sqlTextPayload(
        graph: TtrpGraph,
        containerId: String,
        islandName: String,
    ): String =
        graph.containers[containerId]
            ?.let { container ->
                container.declaredPorts.filter {
                    it.direction == org.tatrman.ttrp.graph.model.PortDirection.OUT &&
                        it.kind == org.tatrman.ttrp.graph.model.PortKind.DATA &&
                        // rejected rows have a statement where somebody reads them
                        (it.name != PortNames.REJECTS || container.portMapping[it.name]?.port == PortNames.OUT)
                }
            }?.joinToString(",") { "sql:$islandName.${it.name}" }
            ?.ifEmpty { null } ?: "sql"

    private fun payloadKind(
        bound: BoundWorld,
        engine: String,
    ): String =
        when (bound.engines[engine]?.manifest?.type) {
            "postgres" -> "sql"
            "polars" -> "python"
            else -> "?"
        }

    private fun islandName(
        exec: ExecutionGraph,
        id: String?,
    ): String = exec.islands.firstOrNull { it.id == id }?.name ?: (id ?: "?")

    /** The displays and the stores whose files the script of [step] writes, as the program writes them. */
    private fun results(
        graph: TtrpGraph,
        step: TransferStep,
    ): List<String> = step.sinks.mapNotNull { graph.nodes[it] }.map { HandOver.called(it) }

    private fun execLabel(
        graph: TtrpGraph,
        exec: ExecutionGraph,
        id: String,
    ): String {
        exec.islands.firstOrNull { it.id == id }?.let { return it.name }
        val step = exec.transfers.firstOrNull { it.id == id } ?: return id
        // What one script writes: the files of each step that it stands for, and those of the displays and the stores.
        val islands = exec.transfers.filter { (it.with ?: it.id) == id && it.toIsland != null }
        val to = islands.map { islandName(exec, it.toIsland) } + results(graph, step)
        return "transfer ${islandName(exec, step.fromIsland)}→${to.joinToString("+").ifEmpty { "?" }}"
    }
}
