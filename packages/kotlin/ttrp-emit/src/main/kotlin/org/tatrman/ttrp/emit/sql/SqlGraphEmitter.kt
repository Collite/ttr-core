// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.core.RejectSites
import org.tatrman.ttrp.emit.core.SsaNames
import org.tatrman.ttrp.emit.core.StepInputs
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Distinct
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Limit
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.Sort
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.movement.HandOver
import org.tatrman.ttrp.graph.recipe.JoinEntry
import org.tatrman.ttrp.graph.recipe.JoinOperands
import org.tatrman.ttrp.graph.recipe.JoinOperands.Companion.variableOf
import org.tatrman.ttrp.graph.recipe.columnOfTable
import org.tatrman.ttrp.resolve.columns

/**
 * Walks a normalized **relational** container in the graph and produces, per (non-`rejects`)
 * container OUT port, the topologically-ordered [EmitNode] chain [CtePlanner] consumes — the SQL
 * counterpart of [org.tatrman.ttrp.emit.polars.PolarsGraphEmitter]. Where Polars reads Arrow/CSV
 * dynamically, SQL needs **static columns**, so every node's output row type is propagated here
 * (Load/staged schema → Filter passthrough → Join `right_on` dedup → Aggregate keys+aggs).
 *
 * Input resolution (per node, in declared in-port order — left before right):
 *  - a container IN port  → a **staged** base table named after the port, typed from the
 *    world-declared staging-boundary schema of the same name (S3.5 T3.5.1);
 *  - a member [Load]      → a base table (the CSV temp table), typed from its world storage schema;
 *  - an upstream transform → that node's CTE.
 *
 * A member [Load] is a base-table scan (like [CtePlanner]'s base tables), never its own CTE; the
 * transform nodes become the CTE chain. Each OUT port's plan is the dependency cone of its terminal
 * (shared CTEs are re-emitted per output — one self-contained statement each).
 *
 * **Multi-output** islands (e.g. a lowered Branch → `result`=b.true / `low`=b.false) yield one plan
 * per port. A **wired** `rejects` port is elaborated by the RJ-P1 stratum into a real reject
 * terminal and re-wired onto a normal `.out` producer, so it flows through here like any output
 * (the guard CTE renders raw — [CtePlanner]/[RejectGuardSql] — Option E). A port still mapped
 * literally to a node's `rejects` is a **dead wire** (a node that can never reject, RJ-101) and is
 * skipped — an empty erroneous-rows stream is not emitted.
 */
class SqlGraphEmitter(
    private val graph: TtrpGraph,
    private val world: BoundWorld,
    /**
     * AG-P0 `sql-text` mode: a model-object Load resolves to its physical source ([EmitInput.Model])
     * and an IN port fed by a same-engine container resolves to that container's output
     * ([EmitInput.Upstream]) — the inputs of a self-contained single-statement island. Off (the
     * default) keeps the CTE/ADBC behaviour: Loads are session temps, IN ports staged relations.
     */
    private val sqlText: Boolean = false,
    /**
     * AU-core-P2 (a recipe): a `"""sql` fragment with a decomposition emits from its members, like canonical — a
     * recipe's TTR-SQL reads E-R entities and other islands' ports, which no verbatim run could. Off (the default)
     * keeps the AG-P0 rule: an authored fragment runs as written.
     */
    private val fragmentsAsMembers: Boolean = false,
    /**
     * AU-core-P2 (a recipe's statements only): an equality of a text column with an INTEGER column compares the
     * integer as text — the automation stdlib's `obligation.key` is text, an entity's key a number. Off (the default)
     * leaves every comparison as written: an ordinary program's SQL never changes (review-119 B5).
     */
    private val textKeys: Boolean = false,
    private val materializedColumns: Map<PortRef, List<EmitColumn>> = emptyMap(),
    /** The type of each parameter that the statement takes ([StepNumbers]). */
    private val parameters: Map<String, String> = emptyMap(),
) {
    /** The numbers of the steps, where PostgreSQL runs them; null for a recipe and for another engine. */
    private var numbers: StepNumbers? = null

    /** The types that the model gives the columns of the container's tables, for a `load` that has none itself. */
    private var modelled: Map<String, String> = emptyMap()

    private fun modelledIn(container: Container): Map<String, String> =
        container.memberIds
            .mapNotNull { graph.nodes[it] as? Load }
            .filter { loadedCols(it).isEmpty() }
            .flatMap { graph.loadSources[it.id]?.columns.orEmpty() }
            .groupBy { it.name }
            .mapNotNull { (name, columns) ->
                // Two tables can have one name for other numbers: then it is the narrower of two whole ones, or none.
                val kinds = columns.map { StepNumbers.kindOf(it.type) }
                val least = kinds.filterNotNull().minOrNull()
                val one = kinds.distinct().size == 1 || kinds.all { it?.isWhole == true }
                least?.takeIf { one }?.let { name to it.spelling }
            }.toMap()

    private fun numbersOf(container: Container): StepNumbers? {
        val type = world.engines[container.target]?.engine?.type ?: "postgres"
        return StepNumbers(parameters).takeIf { !fragmentsAsMembers && type.lowercase() in POSTGRES }
    }

    /** The fragment [c] runs as written — none when [fragmentsAsMembers] and [c] decomposed into members. */
    private fun verbatim(c: Container) =
        c.verbatimFragment?.takeUnless { fragmentsAsMembers && c.memberIds.isNotEmpty() }

    /**
     * OUT port name → the ordered [EmitNode] plan (terminal last) producing that port's rows. It is empty for an input
     * that goes out as it came, and there is none for a `load`: [passedOn] has them.
     */
    fun plansByOutput(container: Container): LinkedHashMap<String, List<EmitNode>> {
        val members = container.memberIds.mapNotNull { graph.nodes[it] }.map { logical(it) }
        qualifiedRefs = qualifiedRefsOf(members)
        keyRefs = keyRefsOf(members)
        rightRefs = rightRefsOf(members)
        val transforms = members.filter { it !is Load }
        numbers = numbersOf(container)
        modelled = modelledIn(container)
        StepInputs.check(graph, container, transforms)
        val ordered = topoOrder(transforms)
        val cteNames = SsaNames.assign(ordered, relations(container))
        val outCols = LinkedHashMap<String, List<EmitColumn>>()
        ordered.forEach { n -> outCols[n.id] = outputColumns(n, container, outCols) }

        val plans = LinkedHashMap<String, List<EmitNode>>()
        container.portMapping.forEach { (port, ref) ->
            // Nobody reads a port that is still mapped literally to `rejects`: where somebody does, the
            // producer is re-wired to a normal `.out` (RJ-P1), also the one of a node that never rejects.
            if (ref.port == "rejects") return@forEach
            val terminal = graph.nodes[ref.nodeId] ?: return@forEach
            if (terminal is Load) return@forEach // a raw Load can't be an island output on its own
            val cone = ancestorsAndSelf(terminal, transforms)
            val chain =
                ordered
                    .filter { it.id in cone }
                    .map { n -> emitNode(n, container, cteNames, outCols) }
            plans[port] = chain
        }
        return plans
    }

    /** The rows that go out of a container as they came in: the statement that reads them, and their columns. */
    data class PassedOn(
        val sql: String,
        /** None where nobody has declared them. */
        val columns: List<EmitColumn>,
    )

    /**
     * Each OUT port that somebody reads and whose rows no step makes: an input of the [container] or a `load`.
     * An input and a file are tables of the script's own connection. A table of the model is read where [written] says,
     * and gives the columns that the model knows, by their names there.
     */
    fun passedOn(container: Container): Map<String, PassedOn> =
        buildMap {
            for ((port, ref) in container.portMapping) {
                val read = graph.edges.any { it.from == PortRef(container.id, port) }
                if (!read || ref.port == PortNames.REJECTS) continue
                val load = graph.nodes[ref.nodeId] as? Load
                val table = load?.let { modelTable(it, container) }
                val relation = inputBaseRelation(container, ref)
                when {
                    relation == null -> Unit
                    table != null -> put(port, fromModel(table))
                    else -> {
                        val columns = if (load == null) schemaCols(ref.port) else loadedCols(load)
                        put(port, PassedOn("SELECT *\nFROM $relation", columns))
                    }
                }
            }
        }

    /**
     * The table of the model that a [load] inside [container] reads, or null where it reads a file. It is refused where
     * the database would take something else for it, and where it is no table.
     */
    private fun modelTable(
        load: Load,
        container: Container,
    ): org.tatrman.ttrp.resolve.LoadSource? {
        val table = graph.loadSources[load.id] ?: return null
        // Its text can name entities, which no database knows, and here nobody translates it.
        if (table.sql != null) {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail =
                    "`${load.source}` stands for a query or a view of the model, and no container with steps on a " +
                        "database can read it yet: write the SELECT into an SQL text",
                location = load.location,
            )
        }
        tempTable(container, table.name)?.takeIf { table.dbSchema == null }?.let { other ->
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail =
                    "`${container.label}` has $other `${table.name}` too, and the database would read that one in " +
                        "place of the table of `${load.source}`: give it another name",
                location = load.location,
            )
        }
        return table
    }

    private fun fromModel(table: org.tatrman.ttrp.resolve.LoadSource): PassedOn {
        val columns =
            table.columns.joinToString(", ") {
                if (it.physical == it.name) quoted(it.name) else "${quoted(it.physical)} AS ${quoted(it.name)}"
            }
        val sql = "SELECT ${columns.ifEmpty { "*" }}\nFROM ${written(table)}"
        return PassedOn(sql, table.columns.map { EmitColumn(it.name, it.type) })
    }

    /**
     * What makes a temporary table [name] in the script of [container], or null where nothing does. The database finds
     * it before every schema. An input that a `load` fills has none: it is the database's own table.
     */
    private fun tempTable(
        container: Container,
        name: String,
    ): String? {
        val filled = graph.edges.any { it.to == PortRef(container.id, name) && it.from.nodeId in graph.containers }
        val files = container.memberIds.mapNotNull { graph.nodes[it] as? Load }.filter { it.id !in graph.loadSources }
        return when {
            filled -> "an input"
            files.any { tableOf(it) == name } -> "a file"
            else -> null
        }
    }

    /**
     * A table of the model as the database has to find it: with its schema, or by its name alone where nobody has
     * written the schema. The name that the models call it by is none of the database.
     */
    private fun written(table: org.tatrman.ttrp.resolve.LoadSource): String =
        listOfNotNull(table.dbSchema, table.name).joinToString(".") { quoted(it) }

    /** The table with a known schema that a `load` in front of [container] gives its input [port]. */
    private fun tableBefore(
        container: Container,
        port: String,
    ): org.tatrman.ttrp.resolve.LoadSource? =
        graph.edges
            .firstOrNull { it.kind == EdgeKind.DATA && it.to == PortRef(container.id, port) }
            ?.let { graph.nodes[it.from.nodeId] as? Load }
            ?.let { graph.loadSources[it.id] }
            ?.takeIf { it.dbSchema != null && it.sql == null }

    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    /** AG-P0 sql-text: a relation join reads its logical-spelled condition (the loads keep logical names). */
    private fun logical(n: Node): Node =
        if (sqlText && n is Join) graph.logicalJoins[n.id]?.let { n.copy(on = it) } ?: n else n

    /**
     * The dependency-cone plan (terminal last) ending at an arbitrary transform member [nodeId] —
     * the same chain [plansByOutput] builds for a port producer, for any interior node. Null if
     * [nodeId] is not a transform member (e.g. a [Load] base table, which is a scan, not a CTE).
     * Used for the RJ-P5 partition **count** queries (guard-input / clean-output cones).
     */
    fun planForNode(
        container: Container,
        nodeId: String,
    ): List<EmitNode>? {
        val members = container.memberIds.mapNotNull { graph.nodes[it] }
        qualifiedRefs = qualifiedRefsOf(members)
        keyRefs = keyRefsOf(members)
        rightRefs = rightRefsOf(members)
        val transforms = members.filter { it !is Load }
        numbers = numbersOf(container)
        modelled = modelledIn(container)
        val terminal = transforms.firstOrNull { it.id == nodeId } ?: return null
        val cone = ancestorsAndSelf(terminal, transforms)
        StepInputs.check(graph, container, transforms.filter { it.id in cone })
        val ordered = topoOrder(transforms)
        val cteNames = SsaNames.assign(ordered, relations(container))
        val outCols = LinkedHashMap<String, List<EmitColumn>>()
        ordered.forEach { n -> outCols[n.id] = outputColumns(n, container, outCols) }
        return ordered.filter { it.id in cone }.map { n -> emitNode(n, container, cteNames, outCols) }
    }

    // --- qualified references (AU-core-P2) --------------------------------------------

    /**
     * Per node, `(qualifier, column)` of every qualified reference it makes (`out_.warehouse`) — a decomposed TTR-SQL
     * reference by its table operand ([TtrpGraph.refOperands]: `s.item` after a join is spelled `left.item` but reads
     * `s`), so a later `s.item IS NULL` keeps the LEFT join's right key it reads (review-119 B1).
     */
    private var qualifiedRefs: Map<String, Set<Read>> = emptyMap()

    /** A [column] as a reference names it: by an [operand] of a join in SQL, else by a variable, port or entity. */
    private data class Read(
        val name: String,
        val column: String,
        val operand: Boolean,
    )

    /** What [r] says of its table beside a side, which says it by its place ([rightRefs]). */
    private fun readOf(r: ColumnRef): Read? =
        graph.refOperands[r.location]?.let { Read(it, r.column, operand = true) }
            ?: r.port?.takeIf { !ownSide(r) }?.let { Read(it, r.column, operand = false) }

    /** This column of the [row] may be the one that [read] means, there or after a later join ([columnsOfTable]). */
    private fun EmitColumn.answers(
        read: Read,
        row: List<EmitColumn>,
    ): Boolean =
        base == read.column &&
            when {
                read.operand -> cameWith(read.name)
                row.any { it.operand == read.name } -> operand == read.name
                else -> read.name in qualifiers
            }

    private fun qualifiedRefsOf(members: List<Node>): Map<String, Set<Read>> =
        members.associate { n ->
            n.id to
                NodeExpressions
                    .of(n)
                    .flatMap { NodeExpressions.walk(it) }
                    .filterIsInstance<ColumnRef>()
                    .filterNot { n is Join && ownSide(it) }
                    .mapNotNull { readOf(it) }
                    .toSet()
        }

    /**
     * Per node, what a later join's condition, a group key and a sort key read of an earlier join
     * (`c.sk = r.customer`, `GROUP BY r.customer`), as [qualifiedRefs] has it for every other expression.
     */
    private var keyRefs: Map<String, Set<Read>> = emptyMap()

    private fun keyRefsOf(members: List<Node>): Map<String, Set<Read>> =
        members.associate { n ->
            val refs =
                when (n) {
                    is Join ->
                        n.on
                            ?.let { NodeExpressions.walk(it) }
                            .orEmpty()
                            .filterIsInstance<ColumnRef>()
                            .filter { ownSide(it) }
                    else -> sourcesOf(n)
                }
            n.id to refs.mapNotNull { readOf(it) }.toSet()
        }

    /** What the keys of a grouping or a sort read, where the text names a table. */
    private fun sourcesOf(n: Node): Collection<ColumnRef> =
        when (n) {
            is Aggregate -> n.sources.values
            is Sort -> n.sources.values
            else -> emptyList()
        }

    private fun ownSide(r: ColumnRef) = r.port == PortNames.LEFT || r.port == PortNames.RIGHT

    /** Per join, the columns that a node after it reads as its right side's (`right.sk`), up to the next join. */
    private var rightRefs: Map<String, Set<String>> = emptyMap()

    private fun rightRefsOf(members: List<Node>): Map<String, Set<String>> =
        members
            .filter { it !is Join }
            .flatMap { n ->
                val read = NodeExpressions.of(n).flatMap { NodeExpressions.walk(it) }.filterIsInstance<ColumnRef>()
                (read + sourcesOf(n))
                    .filter { it.port == PortNames.RIGHT && it.location !in graph.refOperands }
                    .mapNotNull { r -> joinBefore(n)?.let { it.id to r.column } }
            }.groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }

    /** The join whose sides `left.` and `right.` are at [node]: the last one of the text before it. */
    private fun joinBefore(node: Node): Join? {
        var at = PortRef(node.id, PortNames.IN)
        while (true) {
            val from = graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == at }?.from ?: return null
            val before = graph.nodes[from.nodeId] ?: return null
            if (before is Join && !lowered(before)) return before
            at = PortRef(before.id, if (before is Join) PortNames.LEFT else PortNames.IN)
        }
    }

    /**
     * The name in [cols] of the column that [r] reads as a key: the one of the table its text names, else its own
     * name. A right key that an inner join dropped is the left column of the same name ([joinKeep]).
     */
    private fun keyColumn(
        r: ColumnRef,
        cols: List<EmitColumn>,
    ): String = graph.columnOfTable(r, cols)?.name ?: r.column

    /** [n] as an [EmitNode]: its qualified references resolved against its input rows, a join's kept keys. */
    private fun emitNode(
        n: Node,
        container: Container,
        cteNames: Map<String, String>,
        outCols: Map<String, List<EmitColumn>>,
    ): EmitNode {
        val ins = inputCols(n, container, outCols)
        return EmitNode(
            cteNames.getValue(n.id),
            withNumbers(
                qualify(if (n is Aggregate && n.distinctAllColumns) allColumns(n, ins) else n, ins),
                ins,
                outCols.getValue(n.id),
            ),
            inputsOf(n, container, cteNames, outCols),
            outCols.getValue(n.id),
            if (n is Join && ins.size == 2) joinKeep(n, ins[0], ins[1]) else emptySet(),
            judged = RejectSites.judged(graph, container)[n.id].orEmpty(),
        )
    }

    /**
     * [n], whose references are resolved in [ins], with its numbers as PostgreSQL needs them ([StepNumbers]) and its
     * dates as the writer of the statement does ([StepDates]).
     */
    private fun withNumbers(
        n: Node,
        ins: List<List<EmitColumn>>,
        outs: List<EmitColumn>,
    ): Node {
        // A condition on groups reads the columns that the grouping makes.
        val rows = if (n is Aggregate) ins + listOf(outs) else ins
        return NodeExpressions.map(n) { e ->
            val typeOf = { ref: ColumnRef ->
                val row = if (ref.port == PortNames.RIGHT && ins.size == 2) listOf(ins[1]) else rows
                typed(ref.column, row.firstNotNullOfOrNull { cols -> cols.lastOrNull { it.name == ref.column } })
            }
            StepDates.written(numbers?.written(e, typeOf) ?: e, typeOf)
        }
    }

    /** A `distinct` groups by every column of its row; the graph has only the mark, for the row is known here. */
    private fun allColumns(
        n: Aggregate,
        ins: List<List<EmitColumn>>,
    ): Aggregate {
        val row = ins.firstOrNull().orEmpty().map { it.name }
        val twice = row.firstOrNull { name -> row.count { it == name } > 1 }
        val why =
            when {
                row.isEmpty() -> "the columns of its input are not known"
                twice != null -> "two columns of its input have the name '$twice'; give one of them another name"
                else -> return n.copy(groupBy = row)
            }
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail = "distinct '${n.label}': $why",
            location = n.location,
        )
    }

    /**
     * [n] with every qualified column reference (`out_.warehouse`, `customer.center`) resolved to the column of its
     * input row its table names ([columnsOfTable]; of a variable that is joined twice the last join is read after it);
     * in a join's condition, on the side that carries it. A reference no qualifier matches is left as written.
     */
    private fun qualify(
        n: Node,
        ins: List<List<EmitColumn>>,
    ): Node {
        val joined = n is Join && ins.size == 2
        val flat = ins.flatten()
        // A projected plain column keeps its authored name when the reference resolves to a renamed one.
        if (n is Project) {
            val resolved = n.columns.map { c -> (c as? ColumnRef)?.let { resolveRef(it, flat) } ?: c }
            val aliases = n.columns.indices.map { i -> n.aliases.getOrNull(i) ?: (n.columns[i] as? ColumnRef)?.column }
            return NodeExpressions.map(n.copy(columns = resolved, aliases = aliases)) { e ->
                exactIntegerRounding(coerceKeys(qualifyRefs(e, flat), flat, flat), flat)
            }
        }
        val keyed =
            when (n) {
                // A key whose column has its own name needs no source: the statement stays as it is without one.
                is Aggregate -> {
                    val read = n.sources.mapValues { (_, r) -> ColumnRef(null, keyColumn(r, flat), r.location, r.type) }
                    n.copy(sources = read.filter { (key, r) -> r.column != key })
                }
                is Sort ->
                    n.copy(
                        keys = n.keys.mapIndexed { i, key -> n.sources[i]?.let { keyColumn(it, flat) } ?: key },
                        sources = emptyMap(),
                    )
                else -> n
            }
        return NodeExpressions.map(keyed) { e ->
            if (!joined) return@map coerceKeys(qualifyRefs(e, flat), flat, flat)
            val resolved =
                NodeExpressions.rewrite(e) { x ->
                    val r = x as? ColumnRef ?: return@rewrite null
                    val q = r.port ?: return@rewrite null
                    // In a join's condition `left.`/`right.` are its own sides — the plan builder places them. A
                    // column of an earlier join is read by the name it has there (`r.customer` → `customer0`).
                    if (q == PortNames.LEFT || q == PortNames.RIGHT) {
                        if (r.location !in graph.refOperands) return@rewrite null
                        val side = if (q == PortNames.LEFT) ins[0] else ins[1]
                        return@rewrite ColumnRef(q, keyColumn(r, side), r.location, r.type)
                    }
                    graph.columnOfTable(r, flat)?.let { c ->
                        val side = if (ins[0].any { it === c }) PortNames.LEFT else PortNames.RIGHT
                        ColumnRef(side, c.name, r.location, r.type)
                    }
                }
            coerceKeys(resolved, ins[0], ins[1])
        }
    }

    /**
     * PostgreSQL resolves integer CEIL/ROUND to float8/numeric. For an integer the result is the argument,
     * so emit the argument; negative or runtime ROUND scales can change its value and stay numeric calls.
     */
    private fun exactIntegerRounding(
        e: Expression,
        cols: List<EmitColumn>,
    ): Expression =
        NodeExpressions.rewrite(e) { x ->
            val call = x as? FunctionCall ?: return@rewrite null
            if (!integerRoundingIsIdentity(call)) return@rewrite null
            val arg = call.args.first()
            val byName = cols.associateBy { it.name }
            val type = typeOf(numbers?.kindOf(arg) { byName[it.column]?.let(::known) }, computedType(arg, byName))
            if (isNumber(type)) arg else null
        }

    private fun integerRoundingIsIdentity(call: FunctionCall): Boolean =
        when (call.function.name) {
            "ceil" -> call.args.size == 1
            "round" -> call.args.size == 1 || (call.args.size == 2 && nonnegativeIntegerLiteral(call.args[1]))
            else -> false
        }

    private fun nonnegativeIntegerLiteral(e: Expression): Boolean =
        ((e as? Literal)?.value as? LiteralValue.Num)
            ?.raw
            ?.toBigIntegerOrNull()
            ?.signum()
            ?.let { it >= 0 } == true

    /** [r] resolved in [cols] when it is qualified and a column answers to it (`left.`/`right.` after a join too). */
    private fun resolveRef(
        r: ColumnRef,
        cols: List<EmitColumn>,
    ): ColumnRef? {
        val q = r.port ?: return null
        // A `latest`'s bare date (S2.4e): the column of the name that entered at the join the checker named — the
        // first in row order on a tie (LEFT); the name itself when none did.
        JoinEntry.joinOf(q)?.let { j ->
            val c = cols.firstOrNull { it.base == r.column && it.entry == j }?.name ?: r.column
            return ColumnRef(null, c, r.location, r.type)
        }
        return graph.columnOfTable(r, cols)?.let { ColumnRef(null, it.name, r.location, r.type) }
    }

    /** [e]'s qualified references resolved in [cols] (the column of the table that each names). */
    private fun qualifyRefs(
        e: org.tatrman.ttrp.expr.Expression,
        cols: List<EmitColumn>,
    ): org.tatrman.ttrp.expr.Expression =
        NodeExpressions.rewrite(e) { x ->
            (x as? ColumnRef)?.let {
                resolveRef(it, cols)
            }
        }

    /**
     * With [textKeys] (a recipe's statements): an equality of a text column with an integer column (`ob.key =
     * l.line_id`: the automation stdlib's `key` is text, an entity's key a number) compares the integer as text —
     * `CAST(l.line_id AS VARCHAR) = ob.key` — as its author would write it; the other way would cast every key of
     * every entity to a number (AU-core-P2). A decimal or a float is never cast: its text differs per engine.
     */
    private fun coerceKeys(
        e: org.tatrman.ttrp.expr.Expression,
        left: List<EmitColumn>,
        right: List<EmitColumn>,
    ): org.tatrman.ttrp.expr.Expression =
        if (!textKeys) {
            e
        } else {
            coerceTextKeys(e, left, right)
        }

    private fun coerceTextKeys(
        e: org.tatrman.ttrp.expr.Expression,
        left: List<EmitColumn>,
        right: List<EmitColumn>,
    ): org.tatrman.ttrp.expr.Expression =
        NodeExpressions.rewrite(e) { x ->
            val call = x as? FunctionCall ?: return@rewrite null
            if (call.function.name != "eq" && call.function.name != "neq") return@rewrite null
            val (a, b) = call.args.takeIf { it.size == 2 } ?: return@rewrite null

            fun typeOf(c: org.tatrman.ttrp.expr.Expression): String? {
                val r = c as? ColumnRef ?: return null
                val side = if (r.port == PortNames.RIGHT) right else left
                return (side.lastOrNull { it.name == r.column } ?: (left + right).lastOrNull { it.name == r.column })
                    ?.type
            }
            val ta = typeOf(a) ?: return@rewrite null
            val tb = typeOf(b) ?: return@rewrite null

            fun text(c: org.tatrman.ttrp.expr.Expression) = Cast(c, org.tatrman.ttrp.expr.TtrpType.Str, c.location)
            when {
                isText(ta) && isNumber(tb) -> call.copy(args = listOf(a, text(b)))
                isNumber(ta) && isText(tb) -> call.copy(args = listOf(text(a), b))
                else -> null
            }
        }

    private fun isText(t: String) = t.substringBefore('(').lowercase() in setOf("text", "varchar", "char", "string")

    private fun isNumber(t: String) =
        t.substringBefore('(').lowercase() in setOf("int", "integer", "bigint", "smallint")

    /**
     * The right equi-key columns of [join] a qualified reference reads after it — in any other node; the join's own
     * condition reads its keys before the join — the join keeps them (by their names). After a LEFT join the right key
     * is NULL where the left one is not, so `s.item IS NULL` must read the right one.
     *
     * A later condition and a group key ([keyRefs]) read the left column just as well after an inner join that equates
     * the two under one name; the join drops the right one then, as it does without a reader. So does `right.x`
     * ([rightRefs]), which names its join by its place.
     */
    private fun joinKeep(
        join: Join,
        left: List<EmitColumn>,
        right: List<EmitColumn>,
    ): Set<String> {
        val keys = join.on?.let { JoinDedup.rightEquiKeys(it) }.orEmpty()

        fun after(refs: Map<String, Set<Read>>) =
            refs
                .filterKeys { it != join.id }
                .values
                .flatten()
                .toSet()
        val read = after(qualifiedRefs)
        val readAsKey = after(keyRefs)
        val same = if (join.type == JoinType.INNER) equatedByName(join, left) else emptySet()
        val row = left + right
        val bySide = rightRefs[join.id].orEmpty()
        return right
            .filter { c ->
                c.name in keys &&
                    (
                        read.any { c.answers(it, row) } ||
                            (c.name !in same && (c.base in bySide || readAsKey.any { c.answers(it, row) }))
                    )
            }.map { it.name }
            .toSet()
    }

    /** The right columns that [join] equates to a left one of the same name in its [left] row. */
    private fun equatedByName(
        join: Join,
        left: List<EmitColumn>,
    ): Set<String> =
        join.on
            ?.let { NodeExpressions.walk(it) }
            .orEmpty()
            .filterIsInstance<FunctionCall>()
            .filter { it.function.name == "eq" }
            .mapNotNull { eq ->
                val sides = eq.args.filterIsInstance<ColumnRef>()
                val l = sides.firstOrNull { it.port == PortNames.LEFT } ?: return@mapNotNull null
                val r = sides.firstOrNull { it.port == PortNames.RIGHT } ?: return@mapNotNull null
                r.column.takeIf { keyColumn(l, left) == it }
            }.toSet()

    /**
     * The base relation a guard's input edge [inFrom] reads, as a statement writes it, when it is a [Load] member (a
     * CSV temp table, or a table of the model) or a container IN port (a staged relation, or the table in front of it)
     * — the cheap `count(*)` source for `in`. Null if the input is itself a transform (the caller counts its
     * [planForNode] cone instead).
     */
    fun inputBaseRelation(
        container: Container,
        inFrom: org.tatrman.ttrp.graph.model.PortRef,
    ): String? =
        when {
            inFrom.nodeId == container.id ->
                tableBefore(container, inFrom.port)?.let { written(it) } ?: quoted(inFrom.port)
            else ->
                (graph.nodes[inFrom.nodeId] as? Load)?.let { load ->
                    modelTable(load, container)?.let { written(it) } ?: quoted(tableOf(load))
                }
        }

    // --- ordering ---------------------------------------------------------------------

    /** Kahn's over internal DATA edges among [transforms]; Load/IN-port inputs are external. */
    private fun topoOrder(transforms: List<Node>): List<Node> {
        val ids = transforms.map { it.id }.toSet()
        val incoming = transforms.associate { it.id to mutableSetOf<String>() }
        graph.edges.filter { it.kind == EdgeKind.DATA }.forEach { e ->
            if (e.from.nodeId in ids && e.to.nodeId in ids) incoming.getValue(e.to.nodeId).add(e.from.nodeId)
        }
        val byId = transforms.associateBy { it.id }
        val ready = ArrayDeque(transforms.filter { incoming.getValue(it.id).isEmpty() }.map { it.id })
        val remaining = incoming.mapValues { it.value.toMutableSet() }.toMutableMap()
        val out = mutableListOf<Node>()
        while (ready.isNotEmpty()) {
            val id = ready.removeFirst()
            out += byId.getValue(id)
            remaining.forEach { (n, deps) ->
                if (deps.remove(id) &&
                    deps.isEmpty() &&
                    out.none { it.id == n } &&
                    ready.none { it == n }
                ) {
                    ready.addLast(n)
                }
            }
        }
        transforms.filter { m -> out.none { it.id == m.id } }.forEach { out += it }
        return out
    }

    /** Transitive DATA-predecessors of [terminal] within [transforms], plus [terminal] itself. */
    private fun ancestorsAndSelf(
        terminal: Node,
        transforms: List<Node>,
    ): Set<String> {
        val ids = transforms.map { it.id }.toSet()
        val preds =
            transforms.associate { t ->
                t.id to
                    graph.edges
                        .filter { it.kind == EdgeKind.DATA && it.to.nodeId == t.id && it.from.nodeId in ids }
                        .map { it.from.nodeId }
            }
        val cone = linkedSetOf(terminal.id)
        val stack = ArrayDeque(listOf(terminal.id))
        while (stack.isNotEmpty()) {
            preds[stack.removeLast()].orEmpty().forEach { if (cone.add(it)) stack.addLast(it) }
        }
        return cone
    }

    // --- input resolution -------------------------------------------------------------

    /**
     * The tables that the statements of [container] read by a bare name: its inputs and what it loads. A part of a
     * statement with such a name would hide the table from all that comes after it.
     */
    private fun relations(container: Container): Set<String> {
        val inputs = container.declaredPorts.filter { it.direction.name == "IN" }.map { it.name }
        val loaded = container.memberIds.mapNotNull { graph.nodes[it] as? Load }.map { tableOf(it) }
        return (inputs + loaded).toSet()
    }

    private fun inputsOf(
        node: Node,
        container: Container,
        cteNames: Map<String, String>,
        outCols: Map<String, List<EmitColumn>>,
    ): List<EmitInput> {
        val portOrder = node.ports().filter { it.direction.name == "IN" }.map { it.name }
        val edges =
            graph.edges
                .filter { it.kind == EdgeKind.DATA && it.to.nodeId == node.id }
                .sortedBy { portOrder.indexOf(it.to.port).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        return edges.map { e -> resolveInput(e.from.nodeId, e.from.port, container, outCols) }
    }

    private fun resolveInput(
        fromId: String,
        fromPort: String,
        container: Container,
        outCols: Map<String, List<EmitColumn>>,
    ): EmitInput =
        when {
            fromId == container.id && sqlText -> upstreamInput(container, fromPort)
            fromId == container.id -> { // a container IN port → staged relation, typed from the world
                val before = tableBefore(container, fromPort)
                EmitInput.BaseTable(
                    before?.dbSchema ?: LOCAL_NS,
                    before?.name ?: fromPort,
                    stagingSchema(fromPort, container),
                    before?.dbSchema,
                )
            }
            else -> {
                when (val src = graph.nodes[fromId]) {
                    is Load ->
                        graph.loadSources[src.id]?.takeIf { sqlText }?.let { modelInput(src.id, it) }
                            ?: loadBaseTable(src, container)
                    else -> EmitInput.Cte(fromId, outCols[fromId] ?: emptyList())
                }
            }
        }

    /** AG-P0: a model-object Load → its physical source, typed by the logical columns. */
    private fun modelInput(
        loadId: String,
        source: org.tatrman.ttrp.resolve.LoadSource,
    ): EmitInput.Model {
        // Qualified by the entity (`customer.center`) and by the variable the load is bound to (`out_`).
        val qualifiers =
            setOfNotNull(source.objectQname.substringAfterLast('.'), graph.nodes[loadId]?.let { variableOf(it) })
        return EmitInput.Model(loadId, source, source.columns.map { EmitColumn(it.name, it.type, qualifiers) })
    }

    /**
     * AG-P0: a container IN [port] in sql-text mode → the feeding container's OUT port, typed by that
     * container's computed output row (a decomposed producer) or, for an opaque fragment producer, by
     * the world-declared staging schema of the port's name (as the CTE path does).
     */
    private fun upstreamInput(
        container: Container,
        port: String,
    ): EmitInput {
        val feed =
            graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == PortRef(container.id, port) }
                ?: throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "island '${container.label}' IN port '$port' has no feeding edge",
                    location = container.location,
                )
        // A program-level model `load(…)` wired into the port (a bare program's derived in-port): the host
        // statement reads the model object itself, as a member load would.
        (graph.nodes[feed.from.nodeId] as? Load)?.let { load ->
            graph.loadSources[load.id]?.let { return modelInput(load.id, it) }
        }
        val producer =
            graph.containers[feed.from.nodeId]
                ?: throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail =
                        "island '${container.label}' IN port '$port' is fed by a non-container node " +
                            "(${feed.from.nodeId}) — sql-text islands read only other islands' OUT ports",
                    location = container.location,
                )
        val columns =
            if (feed.from in materializedColumns) {
                materializedColumns.getValue(feed.from)
            } else if (verbatim(producer) != null) {
                stagingSchema(port, container)
            } else {
                SqlGraphEmitter(
                    graph,
                    world,
                    sqlText = true,
                    fragmentsAsMembers = fragmentsAsMembers,
                    textKeys = textKeys,
                    materializedColumns = materializedColumns,
                    parameters = parameters,
                ).plansByOutput(producer)[feed.from.port]
                    ?.lastOrNull()
                    ?.outputColumns
                    ?: throw TtrpEmitException(
                        EmitDiagnosticId.UNSUPPORTED_NODE,
                        detail = "island '${producer.label}' has no OUT port '${feed.from.port}'",
                        location = producer.location,
                    )
            }
        // An IN port's rows are qualified by the port's name (`orders.order_number`).
        // A container's input starts afresh: its columns entered no join of this chain (S2.4e).
        return EmitInput.Upstream(
            producer.id,
            feed.from.port,
            columns.map { it.copy(qualifiers = setOf(port), entry = null, operand = null, joined = null) },
        )
    }

    /**
     * A member [Load] → the session-local relation it materializes (a CSV temp table named after the
     * storage-object leaf, populated by the bundle's per-island preamble; S3.5 T3.5.4), typed from
     * its world storage schema. A table of the model is read where the database has it.
     */
    private fun loadBaseTable(
        load: Load,
        container: Container,
    ): EmitInput.BaseTable {
        val table = modelTable(load, container)
        // A step takes the columns as they come, so nobody would give them the names that the entity has for them.
        if (table != null && table.columns.any { it.physical != it.name }) {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail =
                    "`${load.source}` calls columns otherwise than the table `${table.name}`, and no step on a " +
                        "database can rename them yet: load the table itself",
                location = load.location,
            )
        }
        return EmitInput.BaseTable(
            table?.dbSchema ?: LOCAL_NS,
            table?.name ?: tableOf(load),
            loadedCols(load).map { if (isFile(load)) asRead(it) else it },
            table?.dbSchema,
        )
    }

    private fun isFile(load: Load) = HandOver.file(graph, world, load) != null

    /** A column of a file as its table has it: whole numbers have 64 bits there, whatever the schema calls them. */
    private fun asRead(column: EmitColumn): EmitColumn =
        if (numbers != null && StepNumbers.kindOf(column.type)?.isWhole == true) {
            column.copy(type = "bigint")
        } else {
            column
        }

    private fun tableOf(load: Load): String = load.source.substringAfterLast('.')

    // --- schema propagation -----------------------------------------------------------

    private fun outputColumns(
        node: Node,
        container: Container,
        outCols: Map<String, List<EmitColumn>>,
    ): List<EmitColumn> {
        val ins = inputCols(node, container, outCols)
        val cols =
            when (node) {
                is Filter, is Sort, is Limit, is Distinct -> ins.firstOrNull() ?: emptyList()
                is Join -> joinColumns(node, ins)
                is Aggregate ->
                    ins.firstOrNull().orEmpty().let { if (node.distinctAllColumns) it else aggregateColumns(node, it) }
                is Project -> projectColumns(node, ins.firstOrNull() ?: emptyList())
                else ->
                    throw TtrpEmitException(
                        EmitDiagnosticId.UNSUPPORTED_NODE,
                        detail = "node ${node::class.simpleName} '${node.label}' has no SQL schema propagation",
                        location = node.location,
                    )
            }
        // The variable the node is bound to qualifies its whole row (`stock = … -> latest(…)`: `stock.x`).
        val variable = variableOf(node) ?: return cols
        return cols.map { it.copy(qualifiers = it.qualifiers + variable) }
    }

    /** Resolved input column lists for [node] (in port order) — from staged/Load/CTE sources. */
    private fun inputCols(
        node: Node,
        container: Container,
        outCols: Map<String, List<EmitColumn>>,
    ): List<List<EmitColumn>> =
        inputsOf(node, container, emptyMap(), outCols)
            .map { input ->
                when (input) {
                    is EmitInput.BaseTable -> input.columns
                    is EmitInput.Cte -> input.columns
                    is EmitInput.Model -> input.columns
                    is EmitInput.Upstream -> input.columns
                }
            }.let { if (node is Join && it.size == 2) withOperands(node, it) else it }

    /**
     * The two input rows of [join], each column with the operand it comes in with. The columns of a chain have theirs,
     * and those of a side without a name keep what an earlier join called them. A join that the lowering makes is not
     * in the text ([JoinEntry.lowered]), so nothing after it is called by its sides.
     */
    private fun withOperands(
        join: Join,
        ins: List<List<EmitColumn>>,
    ): List<List<EmitColumn>> {
        if (lowered(join)) return ins
        val names = JoinOperands(graph).of(join)

        fun named(
            cols: List<EmitColumn>,
            name: String?,
        ) = if (name == null) cols else cols.map { it.copy(operand = name, joined = join.id) }
        return listOf(named(ins[0], names.first().takeIf { names.size == 2 }), named(ins[1], names.last()))
    }

    private fun lowered(join: Join) = JoinEntry.lowered(join, graph)

    /** [cols] tagged as the [tag] side of a join — whatever side of an earlier join they were forgotten. */
    private fun sided(
        cols: List<EmitColumn>,
        tag: String,
    ) = cols.map { it.copy(qualifiers = it.qualifiers - PortNames.LEFT - PortNames.RIGHT + tag) }

    private fun joinColumns(
        node: Join,
        ins: List<List<EmitColumn>>,
    ): List<EmitColumn> {
        if (ins.size != 2) return ins.flatten()
        // A column enters the chain at the first authored join it passes ([JoinEntry], S2.4e).
        val stamp = JoinEntry.stamps(node)
        val left = if (stamp) ins[0].map { if (it.entry == null) it.copy(entry = node.id) else it } else ins[0]
        val right = if (stamp) ins[1].map { if (it.entry == null) it.copy(entry = node.id) else it } else ins[1]
        // An existence test (semi/anti) keeps the LEFT row type only.
        if (node.type == org.tatrman.ttrp.graph.model.JoinType.SEMI ||
            node.type == org.tatrman.ttrp.graph.model.JoinType.ANTI
        ) {
            return if (lowered(node)) left else sided(left, PortNames.LEFT)
        }
        val rightKeys = node.on?.let { JoinDedup.rightEquiKeys(it) }.orEmpty()
        // Each side's columns are `left.`/`right.` to the nodes after the join (a decomposed fragment's `cp.price`
        // reaches them as `left.price`) — the side of THIS join, an earlier join's side forgotten.
        val all =
            if (lowered(node)) left + right else sided(left, PortNames.LEFT) + sided(right, PortNames.RIGHT)
        // The same survivors, names and order the plan builder projects ([PlanNodeBuilder]) — a repeated right
        // name made unique, a right key kept when a qualified reference reads it (AU-core-P2).
        return JoinDedup
            .survivors(left.map { it.name }, right.map { it.name }, rightKeys, joinKeep(node, left, right))
            .map { (ordinal, name) -> all[ordinal].copy(name = name) }
    }

    private fun aggregateColumns(
        node: Aggregate,
        input: List<EmitColumn>,
    ): List<EmitColumn> {
        val byName = input.associateBy { it.name }
        // Under its own name a key keeps its table, as a plain column of a projection does.
        val keys =
            node.groupBy.map { key ->
                val read = byName[keyColumn(node.source(key), input)]
                read?.takeIf { it.base == key }?.copy(name = key, entry = null)
                    ?: EmitColumn(key, read?.type ?: "text", guessed = read?.guessed == true)
            }
        val aggs =
            node.aggregations.map { agg ->
                val fn = (agg.value as? AggregateCall)?.function?.name
                val argType =
                    ((agg.value as? AggregateCall)?.args?.firstOrNull() as? ColumnRef)?.let {
                        byName[(resolveRef(it, input) ?: it).column]?.type
                    }
                val kind = numbers?.kindOf(agg.value) { typeIn(it, input, byName) }
                val type = aggType(fn, argType)
                EmitColumn(agg.name, typeOf(kind, type), guessed = isGuess(kind, type))
            }
        return keys + aggs
    }

    /** sum/avg → float; count → int; min/max → the argument's type; unknown → float. */
    private fun aggType(
        fn: String?,
        argType: String?,
    ): String =
        when (fn) {
            "count" -> "int"
            "min", "max" -> argType ?: "float"
            else -> "float" // sum, avg
        }

    private fun projectColumns(
        node: Project,
        input: List<EmitColumn>,
    ): List<EmitColumn> {
        val byName = input.associateBy { it.name }
        val computed =
            node.columns.mapIndexed { i, c ->
                val name = node.aliasOf(i) ?: (c as? ColumnRef)?.column ?: "_expr$i"
                val read = (c as? ColumnRef)?.let { byName[(resolveRef(it, input) ?: it).column] }
                // A plain column carried under its own name keeps what qualifies it.
                val carried = read?.takeIf { (c as ColumnRef).column == name }
                val kind = numbers?.kindOf(c) { typeIn(it, input, byName) }
                val computedAs = computedType(c, byName)
                EmitColumn(
                    name,
                    read?.type ?: typeOf(kind, computedAs),
                    carried?.qualifiers.orEmpty(),
                    carried?.base ?: name,
                    carried?.entry,
                    carried?.operand,
                    carried?.joined,
                    guessed = read?.guessed ?: isGuess(kind, computedAs),
                )
            }
        if (!node.passthrough) return computed
        // calc add-semantics: input columns first, minus any overridden by a computed alias and
        // minus internal `_ttrp_v*` validity flags (never part of an output schema, contracts §1).
        val overridden = computed.map { it.name }.toSet()
        return input.filterNot { it.name in overridden || RejectGuardSql.isValidityFlag(it.name) } + computed
    }

    private fun typeIn(
        ref: ColumnRef,
        input: List<EmitColumn>,
        byName: Map<String, EmitColumn>,
    ): String? {
        val name = (resolveRef(ref, input) ?: ref).column
        return typed(name, byName[name])
    }

    /** The type of the column [name], which is [column] in the row; null where nobody says it. */
    private fun typed(
        name: String,
        column: EmitColumn?,
    ): String? = if (column == null) modelled[name] else known(column)

    private fun known(column: EmitColumn): String? = column.type.takeUnless { column.guessed }

    /** Whether [written] is a number's type and the numbers it is made of do not say so. */
    private fun isGuess(
        kind: StepNumbers.Kind?,
        written: String,
    ): Boolean = numbers != null && kind == null && StepNumbers.kindOf(written) != null

    /** [written], the type that is told for a number, or the one of its [kind] where the two do not fit. */
    private fun typeOf(
        kind: StepNumbers.Kind?,
        written: String,
    ): String = if (kind == null || StepNumbers.kindOf(written) == kind) written else kind.spelling

    /** Best-effort SQL type of a computed projection column (cast target / ref passthrough / bool predicate). */
    private fun computedType(
        e: Expression,
        byName: Map<String, EmitColumn>,
    ): String =
        when (e) {
            is ColumnRef -> byName[e.column]?.type ?: "text"
            is Cast -> e.target.canonical
            is IsNull -> "bool"
            is FunctionCall ->
                when (e.function.name) {
                    "is_castable", "is_nonzero", "is_parseable_dt",
                    "eq", "ne", "lt", "le", "gt", "ge", "and", "or", "not",
                    -> "bool"
                    // AG-P0: value-preserving functions keep their first argument's type; arithmetic is
                    // numeric (a sql-text output's declared row type feeds the host's typed displays).
                    "round" -> {
                        val arg = e.args.firstOrNull()?.let { computedType(it, byName) } ?: "text"
                        if (isNumber(arg) && !integerRoundingIsIdentity(e)) "decimal" else arg
                    }
                    "coalesce" -> StepDates.typeOf(e.args.map { computedType(it, byName) }) ?: "text"
                    "abs", "ceil" ->
                        e.args.firstOrNull()?.let { computedType(it, byName) }
                            ?: "text"
                    "add", "sub", "mul", "div", "neg" -> numericOf(e.args.map { computedType(it, byName) })
                    else -> "text"
                }
            is org.tatrman.ttrp.expr.Literal ->
                when (val v = e.value) {
                    is org.tatrman.ttrp.expr.LiteralValue.Num ->
                        if (v.raw.any {
                                it == '.' || it == 'e' || it == 'E'
                            }
                        ) {
                            "decimal"
                        } else {
                            "int"
                        }
                    is org.tatrman.ttrp.expr.LiteralValue.Bool -> "bool"
                    else -> "text"
                }
            // A NULL branch says nothing of the type (AU-core-P2: `CASE WHEN a IS NULL THEN NULL ELSE … END`).
            is org.tatrman.ttrp.expr.CaseWhen ->
                (e.branches.map { it.second } + listOfNotNull(e.elseExpr))
                    .filter {
                        (it as? org.tatrman.ttrp.expr.Literal)?.value !=
                            org.tatrman.ttrp.expr.LiteralValue.Null
                    }.let { values -> StepDates.typeOf(values.map { computedType(it, byName) }) }
                    ?: "text"
            else -> "text"
        }

    /** The numeric result type of an arithmetic over [types]: int only when every operand is int. */
    private fun numericOf(types: List<String>): String =
        when {
            types.isNotEmpty() && types.all { it == "int" || it == "integer" || it == "bigint" } -> "int"
            types.any { it == "float" || it == "double" } -> "float"
            else -> "decimal"
        }

    // --- world schema resolution (mirrors PolarsGraphEmitter) --------------------------

    /** Columns of the world-declared staging-boundary schema whose name matches the [port]. */
    private fun stagingSchema(
        port: String,
        container: Container,
    ): List<EmitColumn> =
        schemaCols(port).ifEmpty {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail =
                    "PG island '${container.label}' reads IN port '$port' but no staging-boundary " +
                        "schema named '$port' is declared in the world (S3.5 T3.5.1)",
                location = container.location,
            )
        }

    /** The columns of what [load] reads: a file has those of its own storage, whoever else has a schema of that name. */
    private fun loadedCols(load: Load): List<EmitColumn> =
        HandOver.file(graph, world, load)?.map { (name, type) -> EmitColumn(name, type) } ?: schemaCols(load.schemaRef)

    /** World-declared schema (by name, last-segment-tolerant) → emit columns; empty if absent. */
    private fun schemaCols(schemaName: String?): List<EmitColumn> {
        if (schemaName == null) return emptyList()

        fun matches(name: String) = name == schemaName || name.substringAfterLast('.') == schemaName
        val storage =
            world.world.storages.firstOrNull { s -> s.schemas.any { matches(it.qname.name) } } ?: return emptyList()
        val schema = storage.schemas.first { matches(it.qname.name) }
        return schema.columns.map { EmitColumn(it.key, it.value) }
    }

    private companion object {
        /**
         * Namespace for session-local relations (staged IN-port relations + CSV temp tables). Reuses
         * [CtePlanner.CTE_NAMESPACE] so they resolve in the translator model *and* render bare
         * (`FROM sales_2026`, not `FROM "db"."sales_2026"`) — the correct SQL for a `pg_temp` table.
         */
        val LOCAL_NS = CtePlanner.CTE_NAMESPACE

        private val POSTGRES = setOf("postgres", "postgresql")
    }
}
