// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.dialect.sql.SqlOperands
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.Column
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Branch
import org.tatrman.ttrp.graph.model.Calc
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Distinct
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Except
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Intersect
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Limit
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.Select
import org.tatrman.ttrp.graph.model.Sort
import org.tatrman.ttrp.graph.model.Switch
import org.tatrman.ttrp.graph.model.TimeSugar
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.model.Union
import org.tatrman.ttrp.graph.model.Values

/** A row's columns, in order: name → type (null = the type is not known). */
typealias Row = Map<String, TtrpType?>

/**
 * What a row says of the column that [ref] reads. After a join that is the column of the table that the reference
 * names, where the name alone would give the left one's.
 */
fun <V> Map<String, V>.columnOf(ref: ColumnRef): V? = if (this is SidedRow<V>) read(ref) else get(ref.column)

/** A row by the names of its columns, [byName], that finds the column of a table as well. */
private class SidedRow<V>(
    private val byName: Map<String, V>,
    private val find: (ColumnRef) -> SidedColumn?,
    private val value: (SidedColumn) -> V?,
) : Map<String, V> by byName {
    fun read(ref: ColumnRef): V? = find(ref)?.let { return value(it) } ?: byName[ref.column]

    override fun equals(other: Any?): Boolean = byName == other

    override fun hashCode(): Int = byName.hashCode()

    override fun toString(): String = byName.toString()
}

/**
 * One column of a row as the references to it name it: by the [operand] of the join it came in with ([JoinOperands]),
 * or by one of its [names] — its entity, a variable or a port it came through, the side of the last join.
 */
private data class SidedColumn(
    val name: String,
    val type: TtrpType?,
    val origin: String?,
    val names: Set<String> = emptySet(),
    val operand: String? = null,
    /** The join made it equal to the column of its name before it, so the name alone says enough. */
    val equal: Boolean = false,
) {
    fun cameWith(name: String): Boolean = operand?.let { it == name } ?: (name in names)

    /** What an error calls the table that it is from: a name of the text, never a variable of the decomposition. */
    fun table(): String? =
        (listOfNotNull(operand?.let { SqlOperands.variable(it) }) + names)
            .firstOrNull { it != PortNames.LEFT && it != PortNames.RIGHT && !SqlOperands.isInner(it) }

    fun on(side: String): SidedColumn = copy(names = names - PortNames.LEFT - PortNames.RIGHT + side)
}

/**
 * The row each port of a recipe's graph carries, by name — what the recipe checker needs to know whether the key
 * survives, which columns a wiring can name and what type they have. Inferred from the resolved loads
 * ([loadSchemas], the front-half's) through the op roster; a computed column is typed by [typer] (the recipe's
 * typer, so a computed date, number or duration keeps its type downstream). `null` means not known (an opaque island
 * without a declared schema, a `*` over an unknown row), and a check that needs the row then stays silent.
 *
 * [origin] is a column's **provenance**: the model attribute (`order.order_number`) a column is a plain copy of —
 * through renames, filters and joins — or nothing for a computed column.
 */
class RecipeRows(
    private val graph: TtrpGraph,
    private val loadSchemas: Map<SourceLocation, List<Column>>,
    /** The declared out row of an opaque role container (`foreign … schema s`, `turn … answer s`), if known. */
    private val opaqueOut: (Container) -> Row? = { null },
    /** A computed column's type from its expression and the input row. */
    private val typer: (Expression, Row?) -> TtrpType? = { e, row -> (e as? ColumnRef)?.let { row?.get(it.column) } },
) {
    private val memo = HashMap<PortRef, Row?>()
    private val visiting = HashSet<PortRef>()
    private val sidedMemo = HashMap<PortRef, List<SidedColumn>>()
    private val sidedVisiting = HashSet<PortRef>()
    private val operands = JoinOperands(graph)
    private val originMemo = HashMap<PortRef, Map<String, String>>()
    private val originVisiting = HashSet<PortRef>()

    /** The row [ref] carries; for a container IN port, the row fed into it. */
    fun of(ref: PortRef): Row? {
        if (ref in memo) return memo[ref]
        if (!visiting.add(ref)) return null
        val row = compute(ref)?.let { SidedRow(it, { r -> read(columns(ref), r) }, SidedColumn::type) }
        visiting.remove(ref)
        memo[ref] = row
        return row
    }

    /** The row entering [nodeId]'s in-port [port] (null when nothing is wired to it). */
    fun input(
        nodeId: String,
        port: String = PortNames.IN,
    ): Row? = feed(PortRef(nodeId, port))?.let { of(it) }

    /** The row that the condition of [join] reads: both sides, whatever the join keeps of them. */
    fun condition(join: Join): Row? {
        val left = input(join.id, PortNames.LEFT) ?: return null
        val right = input(join.id, PortNames.RIGHT) ?: return null
        return SidedRow(right + left, { read(bothSides(join), it) }, SidedColumn::type)
    }

    /** The provenance of the columns that the condition of [join] reads. */
    fun conditionOrigin(join: Join): Map<String, String> =
        SidedRow(
            inputOrigin(join.id, PortNames.RIGHT) + inputOrigin(join.id, PortNames.LEFT),
            { read(bothSides(join), it) },
            SidedColumn::origin,
        )

    /** The out port wired into [to], if any. */
    fun feed(to: PortRef): PortRef? = graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == to }?.from

    private fun compute(ref: PortRef): Row? {
        val node = graph.nodes[ref.nodeId] ?: return null
        if (node is Container) {
            val port = node.declaredPorts.firstOrNull { it.name == ref.port }
            if (port?.direction == PortDirection.IN) return feed(ref)?.let { of(it) }
            node.portMapping[ref.port]?.let { return of(it) }
            return opaqueOut(node)
        }
        return when (node) {
            is Load -> loadSchemas[node.location]?.associate { it.name to it.type }
            is Values -> node.schema.associate { it.name to TtrpType.parse(it.type) }
            is Filter, is Sort, is Limit, is Distinct, is Branch, is Switch, is TimeSugar -> input(node.id)
            is Project -> project(node)
            is Select -> select(node)
            is Calc ->
                input(node.id)?.let { row ->
                    row + node.assignments.associate { it.name to typer(it.value, row) }
                }
            is Aggregate -> aggregate(node)
            is Join -> join(node)
            is Union -> input(node.id, "in1")
            is Intersect, is Except -> input(node.id, "in1")
            else -> null
        }
    }

    private fun project(node: Project): Row? {
        val inRow = input(node.id)
        val out = LinkedHashMap<String, TtrpType?>()
        if (node.passthrough) out.putAll(inRow ?: return null)
        for ((i, col) in node.columns.withIndex()) {
            if (col is ColumnRef && col.column == "*") {
                out.putAll(inRow ?: return null)
                continue
            }
            val name = node.aliasOf(i) ?: continue
            out[name] = typer(col, inRow)
        }
        return out
    }

    private fun select(node: Select): Row? {
        val inRow = input(node.id)
        return node.columns.indices.associate { i ->
            val c = node.columns[i]
            (node.renames[c] ?: c) to inRow?.columnOf(node.sources[i] ?: ColumnRef(null, c, node.location))
        }
    }

    private fun aggregate(node: Aggregate): Row? {
        val inRow = input(node.id)
        if (node.distinctAllColumns) return inRow
        return node.groupBy.associateWith { inRow?.columnOf(node.source(it)) } +
            node.aggregations.associate { a -> a.name to typer(a.value, inRow) }
    }

    private fun join(node: Join): Row? {
        val left = input(node.id, PortNames.LEFT)
        if (node.type == JoinType.SEMI || node.type == JoinType.ANTI) return left
        val right = input(node.id, PortNames.RIGHT)
        if (left == null || right == null) return null
        return right + left
    }

    // ---- the sides of a join ----------------------------------------------------------------------------------

    /**
     * The column of [cols] that [ref] names, or null where it names none: the last one that came in with the operand
     * its text means ([TtrpGraph.refOperands]), else the last one with its qualifier — as the statement has it.
     */
    private fun read(
        cols: List<SidedColumn>,
        ref: ColumnRef,
    ): SidedColumn? {
        val named = cols.filter { it.name == ref.column }
        return graph.refOperands[ref.location]?.let { operand -> named.lastOrNull { it.cameWith(operand) } }
            ?: ref.port?.let { q -> named.lastOrNull { q in it.names } }
    }

    /** The columns of the row [ref] carries; after a join those of both sides, also where they share a name. */
    private fun columns(ref: PortRef): List<SidedColumn> {
        sidedMemo[ref]?.let { return it }
        if (!sidedVisiting.add(ref)) return emptyList()
        val cols = computeColumns(ref)
        sidedVisiting.remove(ref)
        sidedMemo[ref] = cols
        return cols
    }

    private fun inputColumns(
        nodeId: String,
        port: String = PortNames.IN,
    ): List<SidedColumn> = feed(PortRef(nodeId, port))?.let { columns(it) }.orEmpty()

    private fun computeColumns(ref: PortRef): List<SidedColumn> {
        val node = graph.nodes[ref.nodeId] ?: return emptyList()
        if (node is Container) {
            node.portMapping[ref.port]?.let { return columns(it) }
            // A port's rows are named by the port, and what they were joined from is forgotten.
            return plain(ref).map { it.copy(names = setOf(ref.port)) }
        }
        val cols =
            when (node) {
                is Load -> plain(ref).map { it.copy(names = setOf(node.source.substringAfterLast('.'))) }
                is Filter, is Sort, is Limit, is Distinct, is Branch, is Switch, is TimeSugar -> inputColumns(node.id)
                is Join ->
                    if (node.type == JoinType.SEMI || node.type == JoinType.ANTI) {
                        inputColumns(node.id, PortNames.LEFT).map { it.on(PortNames.LEFT) }
                    } else {
                        bothSides(node)
                    }
                is Calc -> {
                    val made = node.assignments.map { it.name }.toSet()
                    inputColumns(node.id).filter { it.name !in made } + plain(ref).filter { it.name in made }
                }
                is Project -> plain(ref).map { it.copy(names = carriedNames(node, it.name)) }
                else -> plain(ref)
            }
        val variable = JoinOperands.variableOf(node) ?: return cols
        return cols.map { it.copy(names = it.names + variable) }
    }

    /** What named the column that [node] passes on as [name], under its own name. */
    private fun carriedNames(
        node: Project,
        name: String,
    ): Set<String> {
        val i = node.columns.indices.lastOrNull { node.aliasOf(it) == name }
        val read = if (i == null) ColumnRef(null, name, node.location) else node.columns[i] as? ColumnRef
        if (read == null || read.column != name) return emptySet()
        val cols = inputColumns(node.id)
        return (read(cols, read) ?: cols.firstOrNull { it.name == name })?.names.orEmpty()
    }

    private fun plain(ref: PortRef): List<SidedColumn> {
        val o = origin(ref)
        return of(ref).orEmpty().map { (name, type) -> SidedColumn(name, type, o[name]) }
    }

    private fun bothSides(join: Join): List<SidedColumn> {
        val names = operands.of(join)
        val input = inputColumns(join.id, PortNames.LEFT)
        val left =
            (if (names.size > 2) input else input.map { it.copy(operand = names.first()) })
                .map { it.on(PortNames.LEFT) }
        val right = inputColumns(join.id, PortNames.RIGHT).map { it.copy(operand = names.last()).on(PortNames.RIGHT) }
        val equated = equated(join, left, right)
        return left + right.map { c -> if (equated.any { it === c }) c.copy(equal = true) else c }
    }

    /**
     * The columns of [right] that [join] makes equal to the one of [left] with their name. After a left join such a
     * column may be empty, and the left one is the one that is meant; after a right or a full join the left one may be
     * empty as well, so there the name alone never says enough. A join by a relation is read in the model's names, as
     * the rows are; its own condition has the names of the database.
     */
    private fun equated(
        join: Join,
        left: List<SidedColumn>,
        right: List<SidedColumn>,
    ): List<SidedColumn> {
        if (join.type != JoinType.INNER && join.type != JoinType.LEFT) return emptyList()
        val on = graph.logicalJoins[join.id] ?: join.on ?: return emptyList()
        val cols = left + right

        fun stands(
            side: List<SidedColumn>,
            c: SidedColumn,
        ) = side.any { it === c } && (c.equal || side.first { it.name == c.name } === c)

        return conjuncts(on).mapNotNull { eq ->
            if (eq !is FunctionCall || eq.function != CatalogId.EQ) return@mapNotNull null
            val (a, b) = eq.args.map { (it as? ColumnRef)?.let { ref -> read(cols, ref) } ?: return@mapNotNull null }
            val (l, r) = if (left.any { it === a }) a to b else b to a
            if (l.name != r.name || !stands(left, l) || !stands(right, r)) return@mapNotNull null
            right.first { it.name == r.name }
        }
    }

    private fun conjuncts(e: Expression): List<Expression> =
        if (e is FunctionCall && e.function == CatalogId.AND) e.args.flatMap { conjuncts(it) } else listOf(e)

    /**
     * The two tables that [ref] could mean at [node], where it names a column that both sides of a join have and does
     * not say whose, and the join does not make the two equal; else null.
     */
    fun undecided(
        ref: ColumnRef,
        node: Node,
    ): Pair<String?, String?>? {
        if (ref.port != null || ref.location in graph.refOperands) return null
        val named = (if (node is Join) bothSides(node) else inputColumns(node.id)).filter { it.name == ref.column }
        val other = named.drop(1).firstOrNull { !it.equal } ?: return null
        return named.first().table() to other.table()
    }

    // ---- join entry (S2.4e, ⚑R352-A) ---------------------------------------------------------------------------

    /**
     * The column of a name a bare `latest(by:)` reads: its [type], its provenance ([origin]), and the [join] where it
     * entered the chain (null: not yet) — [JoinEntry]'s rule.
     */
    data class Entry(
        val type: TtrpType?,
        val origin: String?,
        val join: String?,
    )

    private val entryMemo = HashMap<PortRef, Map<String, Entry>?>()
    private val entryVisiting = HashSet<PortRef>()

    /** Per column name of the row [ref] carries, the one with the most recent [JoinEntry]. */
    fun entries(ref: PortRef): Map<String, Entry>? {
        if (ref in entryMemo) return entryMemo[ref]
        if (!entryVisiting.add(ref)) return null
        val e = computeEntries(ref)
        entryVisiting.remove(ref)
        entryMemo[ref] = e
        return e
    }

    /** [entries] of the row entering [nodeId]'s in-port [port]. */
    fun inputEntries(
        nodeId: String,
        port: String = PortNames.IN,
    ): Map<String, Entry>? = feed(PortRef(nodeId, port))?.let { entries(it) }

    /** [ref]'s row with nothing entered yet. */
    private fun fresh(ref: PortRef): Map<String, Entry>? {
        val o = origin(ref)
        return of(ref)?.mapValues { (name, type) -> Entry(type, o[name], null) }
    }

    private fun computeEntries(ref: PortRef): Map<String, Entry>? {
        val node = graph.nodes[ref.nodeId] ?: return null
        if (node is Container) {
            val port = node.declaredPorts.firstOrNull { it.name == ref.port }
            // A container's input starts afresh (the emitter reads it as an upstream relation).
            if (port?.direction == PortDirection.IN) return feed(ref)?.let { fresh(it) }
            node.portMapping[ref.port]?.let { return entries(it) }
            return fresh(ref)
        }
        return when (node) {
            is Filter, is Sort, is Limit, is Distinct, is Branch, is Switch, is TimeSugar -> inputEntries(node.id)
            is Join -> joinEntries(node)
            is Project, is Select, is Calc -> {
                val inp = inputEntries(node.id) ?: return fresh(ref)
                val row = of(ref) ?: return null
                val o = origin(ref)
                row.mapValues { (name, type) ->
                    // A column passed under its own name keeps its entry; a computed or renamed one has none.
                    if (carries(node, name)) inp[name] ?: Entry(type, o[name], null) else Entry(type, o[name], null)
                }
            }
            else -> fresh(ref)
        }
    }

    /** True when [node] passes its input column [name] through under that name. */
    private fun carries(
        node: Node,
        name: String,
    ): Boolean =
        when (node) {
            is Project -> {
                val i = node.columns.indices.firstOrNull { node.aliasOf(it) == name }
                if (i == null) {
                    node.passthrough || node.columns.any { it is ColumnRef && it.column == "*" }
                } else {
                    (node.columns[i] as? ColumnRef)?.let { it.port == null && it.column == name } == true
                }
            }
            is Select -> name in node.columns && node.renames[name].let { it == null || it == name }
            is Calc -> {
                val a = node.assignments.firstOrNull { it.name == name }
                a == null || (a.value as? ColumnRef)?.let { it.port == null && it.column == name } == true
            }
            else -> false
        }

    private fun joinEntries(node: Join): Map<String, Entry>? {
        val left = inputEntries(node.id, PortNames.LEFT) ?: return null
        if (node.type == JoinType.SEMI || node.type == JoinType.ANTI) return left
        val right = inputEntries(node.id, PortNames.RIGHT) ?: return null
        val stamp = JoinEntry.stamps(node)

        fun entered(e: Entry) = if (stamp && e.join == null) e.copy(join = node.id) else e
        val l = left.mapValues { entered(it.value) }
        val r = right.mapValues { entered(it.value) }
        val out = LinkedHashMap<String, Entry>(l)
        for ((name, re) in r) {
            val le = l[name]
            // The right one only when it enters here and the left one entered upstream; else LEFT.
            if (le == null || (re.join == node.id && le.join != node.id)) out[name] = re
        }
        return out
    }

    // ---- provenance ----------------------------------------------------------------------------------------

    /** [ref]'s columns that are plain copies of a model attribute → that attribute (`entity.attribute`). */
    fun origin(ref: PortRef): Map<String, String> {
        originMemo[ref]?.let { return it }
        if (!originVisiting.add(ref)) return emptyMap()
        val o = SidedRow(computeOrigin(ref), { r -> read(columns(ref), r) }, SidedColumn::origin)
        originVisiting.remove(ref)
        originMemo[ref] = o
        return o
    }

    /** The provenance of the row entering [nodeId]'s in-port [port]. */
    fun inputOrigin(
        nodeId: String,
        port: String = PortNames.IN,
    ): Map<String, String> = feed(PortRef(nodeId, port))?.let { origin(it) } ?: emptyMap()

    private fun computeOrigin(ref: PortRef): Map<String, String> {
        val node: Node = graph.nodes[ref.nodeId] ?: return emptyMap()
        if (node is Container) {
            val port = node.declaredPorts.firstOrNull { it.name == ref.port }
            if (port?.direction == PortDirection.IN) return feed(ref)?.let { origin(it) } ?: emptyMap()
            return node.portMapping[ref.port]?.let { origin(it) } ?: emptyMap()
        }
        return when (node) {
            is Load -> {
                val entity = node.source.substringAfterLast('.')
                loadSchemas[node.location].orEmpty().associate { it.name to "$entity.${it.name}" }
            }
            is Filter, is Sort, is Limit, is Distinct, is Branch, is Switch, is TimeSugar -> inputOrigin(node.id)
            is Project -> {
                val inp = inputOrigin(node.id)
                val out = LinkedHashMap<String, String>()
                if (node.passthrough) out.putAll(inp)
                for ((i, col) in node.columns.withIndex()) {
                    if (col is ColumnRef && col.column == "*") {
                        out.putAll(inp)
                        continue
                    }
                    val name = node.aliasOf(i) ?: continue
                    val src = (col as? ColumnRef)?.let { inp.columnOf(it) }
                    if (src != null) out[name] = src else out.remove(name)
                }
                out
            }
            is Select -> {
                val inp = inputOrigin(node.id)
                node.columns
                    .mapIndexedNotNull { i, c ->
                        val source = node.sources[i] ?: ColumnRef(null, c, node.location)
                        inp.columnOf(source)?.let { (node.renames[c] ?: c) to it }
                    }.toMap()
            }
            is Calc -> {
                val read = inputOrigin(node.id)
                val inp = read.toMutableMap()
                for (a in node.assignments) {
                    val src = (a.value as? ColumnRef)?.let { read.columnOf(it) }
                    if (src != null) inp[a.name] = src else inp.remove(a.name)
                }
                inp
            }
            is Aggregate -> {
                val inp = inputOrigin(node.id)
                val keys = if (node.distinctAllColumns) inp.keys else node.groupBy
                keys.mapNotNull { k -> inp.columnOf(node.source(k))?.let { k to it } }.toMap()
            }
            is Join -> {
                val left = inputOrigin(node.id, PortNames.LEFT)
                if (node.type == JoinType.SEMI || node.type == JoinType.ANTI) return left
                inputOrigin(node.id, PortNames.RIGHT) + left
            }
            is Union, is Intersect, is Except -> inputOrigin(node.id, "in1")
            else -> emptyMap()
        }
    }
}
