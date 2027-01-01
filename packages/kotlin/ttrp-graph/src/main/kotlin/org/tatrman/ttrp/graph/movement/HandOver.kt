// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.movement

import org.tatrman.ttr.metadata.world.ResolvedStorage
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.graph.capability.InvocationResult
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.DisplayLeaves
import org.tatrman.ttrp.graph.model.Edge
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.Store
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.resolve.RecipePlacement

/**
 * How rows go from one container to the next in a bundle that runs its containers as scripts, and what the file between
 * them is called. Every script that writes or reads such a file takes its name from here.
 */
object HandOver {
    /** The ways that rows can go. */
    enum class Way {
        /** A script of its own asks the database for the SQL text and writes the file. */
        TRANSFER,

        /** A flow form on a database writes the file itself. */
        ITSELF,

        /** An SQL text becomes a temporary table of the next container, on the same database. */
        TEMP_TABLE,
    }

    /** The name, without folder and ending, of the file with the rows of [container]'s input [port]. */
    fun input(
        container: Container,
        port: String,
    ): String = "${container.label}.in.$port"

    /** The name, without folder and ending, of the file with the stored output [port] of the container [container]. */
    fun output(
        container: String,
        port: String,
    ): String = "$container.out.$port"

    /** The place of the file [name] in a bundle. */
    fun file(name: String): String = "staging/$name.arrow"

    /** The place of the file of [sink], a display or a store that takes the output [port] of [container]. */
    fun result(
        graph: TtrpGraph,
        sink: Node,
        container: String,
        port: String,
    ): String = if (sink is Display) "out/${DisplayLeaves.stemOf(graph, sink)}.arrow" else file(output(container, port))

    /** The way of the rows that [arrow] leads from one container into another, or null where nobody hands them over. */
    fun way(
        graph: TtrpGraph,
        bound: BoundWorld,
        arrow: Edge,
    ): Way? {
        val to = graph.containers[arrow.to.nodeId] ?: return null
        val from = graph.containers[arrow.from.nodeId] ?: return null
        if (!isDatabase(bound, from)) return null
        val text = from.verbatimFragment != null || from.id in graph.mdSourceContainers
        return when {
            !isDatabase(bound, to) -> if (text) Way.TRANSFER else Way.ITSELF
            text && to.verbatimFragment == null && from.target == to.target -> Way.TEMP_TABLE
            else -> null
        }
    }

    /**
     * The storage that [load] names itself, `files` in `load(files.orders)`; null for a table of the model, also where a
     * storage is called like it.
     */
    private fun storage(
        graph: TtrpGraph,
        bound: BoundWorld,
        load: Load,
    ): ResolvedStorage? =
        bound.storages
            .firstOrNull { it.qname.name == load.source.substringBefore('.') }
            .takeUnless { load.id in graph.loadSources }

    /** On a database a text reads a table by its bare name, so the input has to be called like it. A file is none. */
    private fun isCalledLikeItsTable(
        graph: TtrpGraph,
        bound: BoundWorld,
        load: Load,
        input: String,
    ): Boolean {
        val storage = storage(graph, bound, load)
        if (storage != null && storage.via == null) return false
        return listOfNotNull(load.source.substringAfterLast('.'), graph.loadSources[load.id]?.name)
            .any { it.equals(input, ignoreCase = true) }
    }

    /** The engines of the databases that hold the table of [load]; none where the world does not say it. */
    private fun homes(
        graph: TtrpGraph,
        bound: BoundWorld,
        index: ModelIndex?,
        load: Load,
    ): List<String> {
        storage(graph, bound, load)?.let { return listOfNotNull(it.via) }
        val source = graph.loadSources[load.id] ?: return emptyList()
        val storages = RecipePlacement.storages(source, bound.world, index)
        return bound.storages.filter { it.qname.name in storages }.mapNotNull { it.via }
    }

    /**
     * The arrows whose rows nobody would hand over. A host that runs the statements itself (`sql-text`) reads one
     * container's output in the next, so its containers are not looked at.
     *
     * A `load` outside every container before one on Polars passes, although nobody writes its rows either: no other
     * container's rows can take their place, and the run says which file is missing.
     *
     * A display or a store outside every container takes the rows of a container's output. Nothing runs a step that
     * stands outside, on no engine, so what reads from there gets none, and neither does one that nothing leads to.
     */
    fun missing(
        graph: TtrpGraph,
        bound: BoundWorld,
        invocations: InvocationResult,
        index: ModelIndex?,
    ): List<TtrpDiagnostic> = unfed(graph) + unwritten(graph, bound, invocations, index)

    private fun unfed(graph: TtrpGraph): List<TtrpDiagnostic> {
        val inside = graph.containers.values.flatMapTo(mutableSetOf()) { it.memberIds }
        val arrows = graph.edges.filter { it.kind == EdgeKind.DATA }.groupBy { it.to.nodeId }
        return graph.nodes.values
            .filter { (it is Display || it is Store) && it.id !in inside }
            .mapNotNull { sink ->
                val fed = arrows[sink.id].orEmpty()
                val outside = fed.firstOrNull { it.from.nodeId !in graph.containers }
                if (fed.isNotEmpty() && outside == null) return@mapNotNull null
                TtrpDiagnostic(
                    TtrpDiagnosticId.MOV_005,
                    Severity.ERROR,
                    "`${called(sink)}` gets no rows" + if (outside == null) ": nothing leads to it" else " $OUTSIDE",
                    outside?.location?.takeUnless { it == SourceLocation.UNKNOWN } ?: sink.location,
                )
            }
    }

    /** A display or a store as a program writes it. */
    fun called(sink: Node): String =
        when (sink) {
            is Display -> "display(${sink.name})"
            is Store -> "store(${sink.target})"
            else -> sink.label
        }

    private fun unwritten(
        graph: TtrpGraph,
        bound: BoundWorld,
        invocations: InvocationResult,
        index: ModelIndex?,
    ): List<TtrpDiagnostic> =
        graph.edges
            .filter { it.kind == EdgeKind.DATA }
            .mapNotNull { arrow ->
                val to = graph.containers[arrow.to.nodeId] ?: return@mapNotNull null
                if (invocations.byContainer[to.id]?.invocation?.delivery == SQL_TEXT) return@mapNotNull null
                val load = graph.nodes[arrow.from.nodeId] as? Load
                val why =
                    if (load == null) {
                        whyNotBetween(graph, bound, arrow, to)
                    } else {
                        whyNotLoaded(load, arrow.to.port, to, graph, bound, index)
                    } ?: return@mapNotNull null
                TtrpDiagnostic(
                    TtrpDiagnosticId.MOV_005,
                    Severity.ERROR,
                    "`${to.label}.${arrow.to.port}` gets no rows $why",
                    arrow.location.takeUnless { it == SourceLocation.UNKNOWN } ?: to.location,
                )
            }

    private fun whyNotBetween(
        graph: TtrpGraph,
        bound: BoundWorld,
        arrow: Edge,
        to: Container,
    ): String? {
        val from = graph.containers[arrow.from.nodeId]
        return when {
            from == null -> OUTSIDE
            way(graph, bound, arrow) != null -> null
            from.target == to.target -> "from `${from.label}`: both run on `${to.target}`"
            else -> "from `${from.label}`: one runs on `${from.target}`, the other on `${to.target}`"
        }
    }

    private fun whyNotLoaded(
        load: Load,
        input: String,
        to: Container,
        graph: TtrpGraph,
        bound: BoundWorld,
        index: ModelIndex?,
    ): String? {
        if (!isDatabase(bound, to)) return null
        val homes = homes(graph, bound, index, load)
        return when {
            !isCalledLikeItsTable(graph, bound, load, input) ->
                "from `${load.source}`: `${to.target}` reads the table that is called like the input"
            homes.isNotEmpty() && to.target !in homes ->
                "from `${load.source}`: the table is in the database of `${homes.joinToString()}`, not of `${to.target}`"
            else -> null
        }
    }

    /** False also where there is no [container]. */
    fun isDatabase(
        bound: BoundWorld,
        container: Container?,
    ): Boolean =
        bound.engines[container?.target]
            ?.manifest
            ?.type
            .let { it != null && it != "polars" }

    private const val SQL_TEXT = "sql-text"
    private const val OUTSIDE = "from a step outside every container"
}
