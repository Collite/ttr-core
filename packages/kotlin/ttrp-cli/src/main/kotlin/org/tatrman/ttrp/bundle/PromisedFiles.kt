// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.graph.model.DisplayLeaves
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.Store
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.movement.HandOver

/**
 * The last look at a bundle before its launcher is made: each display that the manifest names, and each store outside
 * the containers, has a script that writes its file. A launcher prints the name of a display's file without looking, so
 * a file that nobody writes would be a result that is lost without a word. The look reads the scripts themselves and
 * asks neither the plan nor an emitter why a file is missing.
 */
internal object PromisedFiles {
    /** A file that a script writes: `rows.write_ipc("out/shown.arrow"` or `_write_ipc(rows, "out/shown.arrow")`. */
    private val WRITTEN = Regex("write_ipc\\((?:[^\\n]*, )?\"((?:out|staging)/[^\"\\n]+)\"")

    /** The displays and the stores of [graph] whose files no script of [scripts] writes, each at its place. */
    fun missing(
        graph: TtrpGraph,
        bound: BoundWorld,
        scripts: Collection<String>,
    ): List<TtrpDiagnostic> {
        val written = scripts.flatMapTo(mutableSetOf()) { text -> WRITTEN.findAll(text).map { it.groupValues[1] } }
        return promised(graph, bound).filter { (_, file) -> file !in written }.map { (leaf, file) ->
            refusal(leaf, "no script of the bundle " + if (file == null) "has them" else "writes `$file`")
        }
    }

    /** The displays of a bundle whose statements a host runs, where no statement of [entries] gives the rows. */
    fun withoutStatement(
        graph: TtrpGraph,
        displays: List<DisplayEntry>,
        entries: List<IslandEntry>,
    ): List<TtrpDiagnostic> {
        val given = entries.flatMap { e -> e.outputs.orEmpty().map { DisplaySource(e.name, it.port) } }.toSet()
        return DisplayLeaves
            .of(graph)
            .zip(displays)
            .filter { (_, entry) -> entry.source !in given }
            .map { (leaf, _) -> refusal(leaf.display, "no statement of the bundle gives its rows") }
    }

    /**
     * Each display with its file, and each store outside the containers with that of the output it takes, or with none
     * where it takes none. A store inside a container is a step of its script, and one that the plan adds is none of
     * the program's.
     */
    private fun promised(
        graph: TtrpGraph,
        bound: BoundWorld,
    ): List<Pair<Node, String?>> {
        val feeds = graph.edges.filter { it.kind == EdgeKind.DATA }.groupBy { it.to.nodeId }

        // What a database gives is looked at as soon as its scripts write all that they name.
        fun ofDatabase(sink: Node) =
            feeds[sink.id].orEmpty().any { HandOver.isDatabase(bound, graph.containers[it.from.nodeId]) }

        val displays = DisplayLeaves.of(graph).map { it.display to "out/${it.stem}.arrow" }
        val inside = graph.containers.values.flatMapTo(mutableSetOf()) { it.memberIds }
        val stores =
            graph.nodes.values.filter { it is Store && it.id !in inside && "~store" !in it.id }.flatMap { store ->
                val arrows = feeds[store.id].orEmpty().map { it.from }
                arrows.ifEmpty { listOf(null) }.map { from ->
                    val container = from?.let { graph.containers[it.nodeId] }
                    store to container?.let { HandOver.file(HandOver.output(it.label, from.port)) }
                }
            }
        return (displays + stores).filterNot { (sink, _) -> ofDatabase(sink) }
    }

    private fun refusal(
        sink: Node,
        why: String,
    ) = TtrpDiagnostic(
        TtrpDiagnosticId.MOV_006,
        Severity.ERROR,
        "`${HandOver.called(sink)}` would get no rows: $why",
        sink.location,
    )
}
