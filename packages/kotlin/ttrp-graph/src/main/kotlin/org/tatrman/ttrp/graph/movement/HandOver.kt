// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.movement

import org.tatrman.ttr.metadata.world.ResolvedStorage
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.graph.capability.InvocationResult
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.DisplayLeaves
import org.tatrman.ttrp.graph.model.Edge
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortRef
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
     * A `load` outside every container before one on Polars passes: a file is read by the container itself, and of a
     * table [unserved] warns. Inside a container on a database a file needs the columns of its own storage: without
     * them the script makes no table of it, and the database would read one of its own that is called like the file.
     *
     * A display or a store outside every container takes the rows of a container's output. Nothing runs a step that
     * stands outside, on no engine, so what reads from there gets none, and neither does one that nothing leads to.
     */
    fun missing(
        graph: TtrpGraph,
        bound: BoundWorld,
        invocations: InvocationResult,
        index: ModelIndex?,
    ): List<TtrpDiagnostic> =
        unfed(graph) + unwritten(graph, bound, invocations, index) + unknownFiles(graph, bound, invocations)

    private fun unknownFiles(
        graph: TtrpGraph,
        bound: BoundWorld,
        invocations: InvocationResult,
    ): List<TtrpDiagnostic> =
        graph.containers.values
            .filter { isDatabase(bound, it) && invocations.byContainer[it.id]?.invocation?.delivery != SQL_TEXT }
            .flatMap { container ->
                val read = (graph.edges.map { it.from } + container.portMapping.values).map { it.nodeId }.toSet()
                container.memberIds
                    .filter { it in read }
                    .mapNotNull { graph.nodes[it] as? Load }
                    .filter { file(graph, bound, it) == null }
                    .mapNotNull { load ->
                        val storage = fileStorage(graph, bound, load) ?: return@mapNotNull null
                        TtrpDiagnostic(
                            TtrpDiagnosticId.MOV_005,
                            Severity.ERROR,
                            "`${container.target}` cannot read the file `${load.source}`: it has no `schema:` of " +
                                "the world",
                            load.location,
                            schemaFor(load, storage),
                        )
                    }
            }

    /** How [load] gets a schema of its own [storage]. */
    private fun schemaFor(
        load: Load,
        storage: ResolvedStorage,
    ): String {
        // `load(files.sales_csv)` passes the check by the schema of that name, and the script asks for the word.
        val own = load.source.substringAfter('.').takeIf { load.schemaRef == null && schema(storage, it) != null }
        return if (own != null) {
            "write `schema: $own` behind the name of the file"
        } else {
            "declare the columns of the file as a `def schema` of the storage `${storage.qname.name}` " +
                "in the world, and name it in `schema:`"
        }
    }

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

    /**
     * What builds although nobody brings its rows, each with a warning at its place. A script on Polars looks for a file
     * then that nobody writes: for an input that no arrow leads to, for a table that is loaded before the container or
     * inside it, and for a file whose columns stand in the program and not in the world. A database reads its own table
     * of the input's name, which can be meant; an input that no step reads is nothing to say there. The [document] knows
     * where an input stands.
     */
    fun unserved(
        graph: TtrpGraph,
        bound: BoundWorld,
        document: TtrpDocument,
    ): List<TtrpDiagnostic> {
        val arrows = graph.edges.filter { it.kind == EdgeKind.DATA }.groupBy { it.to }
        val heads = document.statements.filterIsInstance<ContainerDecl>().associateBy { it.name }
        return graph.containers.values.flatMap { container ->
            val onDatabase = isDatabase(bound, container)
            val engine = container.target
            val inputs =
                container.declaredPorts.filter { it.direction == PortDirection.IN }.mapNotNull { input ->
                    val name = "`${container.label}.${input.name}`"
                    val fed = arrows[PortRef(container.id, input.name)].orEmpty()
                    if (fed.isEmpty()) {
                        val at = heads[container.label]?.ports?.firstOrNull { it.name == input.name }?.location
                        val then =
                            when {
                                !onDatabase -> "nobody writes its rows, and the run on `$engine` ends with an error"
                                // Whether a text reads its input, or has a `WITH` of that name, we do not know.
                                container.verbatimFragment != null ->
                                    "where the text reads it, `$engine` reads its own table `${input.name}`"
                                isRead(graph, container, input.name) -> "`$engine` reads its own table `${input.name}`"
                                else -> return@mapNotNull null
                            }
                        unserved("no arrow leads to $name: $then", at ?: container.location)
                    } else {
                        fed
                            .firstNotNullOfOrNull { arrow ->
                                (graph.nodes[arrow.from.nodeId] as? Load)?.let {
                                    arrow to
                                        it
                                }
                            }?.takeUnless { (_, load) -> onDatabase || file(graph, bound, load) != null }
                            ?.let { (arrow, load) ->
                                val at = arrow.location.takeUnless { it == SourceLocation.UNKNOWN } ?: load.location
                                unwritten(graph, bound, load, engine, at, "$name: ")
                            }
                    }
                }
            val loads = if (onDatabase) emptyList() else container.memberIds.mapNotNull { graph.nodes[it] as? Load }
            inputs +
                loads
                    .filter { file(graph, bound, it) == null }
                    .map { unwritten(graph, bound, it, engine, it.location) }
        }
    }

    private fun unserved(
        message: String,
        at: SourceLocation,
        suggestion: String? = TtrpDiagnosticId.MOV_007.suggestedAlternative,
    ) = TtrpDiagnostic(TtrpDiagnosticId.MOV_007, Severity.WARNING, message, at, suggestion)

    private fun unwritten(
        graph: TtrpGraph,
        bound: BoundWorld,
        load: Load,
        engine: String,
        at: SourceLocation,
        input: String = "",
    ): TtrpDiagnostic {
        val end = "and the run on `$engine` ends with an error"
        val storage =
            fileStorage(graph, bound, load)
                ?: return unserved("${input}nobody writes the rows of `${load.source}` into a file, $end", at)
        return unserved(
            "${input}nobody reads the file `${load.source}`, for it has no `schema:` of the world, $end",
            at,
            schemaFor(load, storage),
        )
    }

    /**
     * The files that are loaded by a `schema:` which the program and the file's storage both have, with other columns,
     * other types or in another order. By the program's own columns nobody reads a file yet: the check would take them,
     * and the run those of the storage. So the rows would be other ones without a word, on every engine.
     */
    fun twoSchemas(
        graph: TtrpGraph,
        bound: BoundWorld,
        document: TtrpDocument,
    ): List<TtrpDiagnostic> {
        val own = document.statements.filterIsInstance<SchemaDecl>().associateBy { it.name }
        return graph.nodes.values.filterIsInstance<Load>().mapNotNull { load ->
            val name = load.schemaRef ?: return@mapNotNull null
            val written = own[name]?.columns?.map { it.name to typeOf(it.type) } ?: return@mapNotNull null
            val read = file(graph, bound, load)?.map { it.first to typeOf(it.second) } ?: return@mapNotNull null
            if (written == read) return@mapNotNull null
            TtrpDiagnostic(
                TtrpDiagnosticId.SCH_004,
                Severity.ERROR,
                "`$name` is a schema of the program and, with other columns, one of the storage " +
                    "`${load.source.substringBefore(
                        '.',
                    )}`: the run would read `${load.source}` by those of the storage",
                load.location,
            )
        }
    }

    /** A type as a schema writes it, `decimal(19, 4)`; two names of one type are one. */
    private fun typeOf(written: String): TtrpType {
        val digits =
            written
                .substringAfter('(', "")
                .substringBefore(')')
                .split(',')
                .map { it.trim().toIntOrNull() }
        return TtrpType.parse(written.substringBefore('(').trim(), digits.getOrNull(0), digits.getOrNull(1))
    }

    /** Does a step of [container] read its [input]? Of a text that is sent as it stands we do not know it. */
    private fun isRead(
        graph: TtrpGraph,
        container: Container,
        input: String,
    ): Boolean =
        container.verbatimFragment != null ||
            graph.edges.any { it.from == PortRef(container.id, input) } ||
            container.portMapping.values.any { it == PortRef(container.id, input) }

    /**
     * The columns of the file that [load] reads by a schema of its own storage, with their types. Null where it reads
     * none: a table is no file, also with a `schema:`.
     */
    fun file(
        graph: TtrpGraph,
        bound: BoundWorld,
        load: Load,
    ): List<Pair<String, String>>? {
        val name = load.schemaRef ?: return null
        val storage = fileStorage(graph, bound, load) ?: return null
        return schema(storage, name)?.fields?.map { it.key to it.value }
    }

    private fun fileStorage(
        graph: TtrpGraph,
        bound: BoundWorld,
        load: Load,
    ): ResolvedStorage? = storage(graph, bound, load)?.takeIf { it.via == null }

    private fun schema(
        storage: ResolvedStorage,
        name: String,
    ) = storage.schemas.firstOrNull { it.qname.name.substringAfterLast('.') == name }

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

    /**
     * The tables of the model that a database looks for by their name alone, each once at its place. The first table of
     * this name on the search path is read then, and no error says so if it is another one.
     *
     * A container with steps writes the schema into its statement where `modeler.toml` has it, so it is told of a
     * table without one, at the `load`. An SQL text keeps its own words, so it is told of a table that has a schema,
     * at the arrow, if it reads the input. A host that runs the statements itself finds the tables on its own.
     */
    fun nameAlone(
        graph: TtrpGraph,
        bound: BoundWorld,
        invocations: InvocationResult,
    ): List<TtrpDiagnostic> =
        graph.containers.values
            .filter { isDatabase(bound, it) && invocations.byContainer[it.id]?.invocation?.delivery != SQL_TEXT }
            .flatMap { container ->
                val read =
                    graph.edges.map { it.from }.toSet() +
                        container.portMapping
                            .filterKeys { out -> graph.edges.any { it.from == PortRef(container.id, out) } }
                            .values
                val before =
                    graph.edges
                        .filter { it.kind == EdgeKind.DATA && it.to.nodeId == container.id }
                        .filter { PortRef(container.id, it.to.port) in read }
                        .mapNotNull { arrow -> (graph.nodes[arrow.from.nodeId] as? Load)?.let { arrow to it } }
                if (container.verbatimFragment != null) {
                    before.mapNotNull { (arrow, load) -> withoutItsSchema(graph, container, arrow, load) }
                } else {
                    val handed =
                        container.portMapping.values
                            .filter { it in read }
                            .mapNotNull { graph.nodes[it.nodeId] }
                    (before.map { it.second } + handed.filterIsInstance<Load>()).mapNotNull {
                        withoutSchema(graph, container, it)
                    }
                }
            }.distinct()

    private fun withoutSchema(
        graph: TtrpGraph,
        container: Container,
        load: Load,
    ): TtrpDiagnostic? {
        val table = graph.loadSources[load.id]?.takeIf { it.sql == null && it.dbSchema == null } ?: return null
        return TtrpDiagnostic(
            TtrpDiagnosticId.MOV_008,
            Severity.WARNING,
            "`${container.target}` reads `${load.source}` as `${table.name}`, the first table of this name on its " +
                "search path",
            load.location,
            "write `db-schema` under `[schemas.${table.namespace}]` in `modeler.toml`",
        )
    }

    private fun withoutItsSchema(
        graph: TtrpGraph,
        container: Container,
        arrow: Edge,
        load: Load,
    ): TtrpDiagnostic? {
        val schema = graph.loadSources[load.id]?.takeIf { it.sql == null }?.dbSchema ?: return null
        val input = arrow.to.port
        // The check takes a full name in a text for the package of the model, so another schema cannot stand there.
        val way =
            if (load.source.substringBeforeLast('.', "") == schema) {
                "write `$schema.$input` in the text"
            } else {
                "put the schema `$schema` first on the search path of the connection, or read the table in a " +
                    "container with steps, which names the schema itself"
            }
        return TtrpDiagnostic(
            TtrpDiagnosticId.MOV_008,
            Severity.WARNING,
            "the text of `${container.label}` reads `$input` by its name alone, and the model has it in the schema " +
                "`$schema`",
            arrow.location.takeUnless { it == SourceLocation.UNKNOWN } ?: container.location,
            way,
        )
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
