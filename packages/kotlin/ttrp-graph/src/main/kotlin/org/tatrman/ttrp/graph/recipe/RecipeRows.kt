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
    fun read(ref: ColumnRef): V? {
        val named = find(ref) ?: return byName[ref.column]
        return value(named)
    }

    override fun equals(other: Any?): Boolean = byName == other

    override fun hashCode(): Int = byName.hashCode()

    override fun toString(): String = byName.toString()
}

/** One column of a row, with its type and where it is from. */
private data class SidedColumn(
    override val base: String,
    val type: TtrpType?,
    val origin: String?,
    override val qualifiers: Set<String> = emptySet(),
    override val operand: String? = null,
    override val joined: String? = null,
    override val plain: Boolean = true,
    /** A join made it equal to the [plain] one of its name, so the name alone says enough. */
    val equal: Boolean = false,
    /** A `calc` has made a column of its name since, and that is the one that the name alone means. */
    val aside: Boolean = false,
) : NamedColumn {
    /** What an error can call the table that it is from: names of the text, never a variable of the decomposition. */
    fun tables(): List<String> =
        (listOfNotNull(operand?.let { SqlOperands.variable(it) }) + qualifiers)
            .filter { !isSide(it) && !SqlOperands.isInner(it) }

    fun on(side: String): SidedColumn = copy(qualifiers = qualifiers.filterNot { isSide(it) }.toSet() + side)

    /** With the [name] that [join] knows its table by; without one it keeps what an earlier join called it. */
    fun of(
        name: String?,
        join: Join,
    ): SidedColumn = if (name == null) this else copy(operand = name, joined = join.id)

    companion object {
        fun isSide(name: String): Boolean = name == PortNames.LEFT || name == PortNames.RIGHT
    }
}

/**
 * Why a reference has no one column to read: [written] is its table in the words of the text. Two of the [tables] have
 * the column, or, with [missing], its own table has not and another one has.
 */
class Undecided(
    val written: String?,
    val tables: List<String>,
    val missing: Boolean,
)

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
        val row = compute(ref)?.let { SidedRow(it, { r -> graph.columnOfTable(r, columns(ref)) }, SidedColumn::type) }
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
        return SidedRow(right + left, { graph.columnOfTable(it, bothSides(join)) }, SidedColumn::type)
    }

    /** The provenance of the columns that the condition of [join] reads. */
    fun conditionOrigin(join: Join): Map<String, String> =
        SidedRow(
            inputOrigin(join.id, PortNames.RIGHT) + inputOrigin(join.id, PortNames.LEFT),
            { graph.columnOfTable(it, bothSides(join)) },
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
            is Union -> union(node)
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

    /**
     * The row of the first input. A number has the type that holds the column of every input, so `0` above a decimal is
     * a decimal. An input whose column has no known type says nothing: a written NULL looks like that too.
     */
    private fun union(node: Union): Row? {
        val first = input(node.id, "in1") ?: return null
        val others = (2..node.arity).map { input(node.id, "in$it")?.values?.toList() }
        return first.entries.withIndex().associate { (i, column) ->
            val first = column.value
            val known = others.mapNotNull { it?.getOrNull(i) }
            val number = first != null && RecipeTime.isNumber(first) && known.any { it != first }
            column.key to if (number) RecipeTime.commonNumber(listOf(first) + known) else first
        }
    }

    // ---- the sides of a join ----------------------------------------------------------------------------------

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
            // A port's rows are named by the port and have no other table any more; two of one name stay two.
            return (feed(ref)?.let { columns(it) } ?: plain(ref)).map {
                it.copy(qualifiers = setOf(ref.port), operand = null, joined = null)
            }
        }
        val cols =
            when (node) {
                is Load -> plain(ref).map { it.copy(qualifiers = setOf(node.source.substringAfterLast('.'))) }
                is Filter, is Sort, is Limit, is Distinct, is Branch, is Switch, is TimeSugar -> inputColumns(node.id)
                is Join ->
                    if (node.type == JoinType.SEMI || node.type == JoinType.ANTI) {
                        leftSide(node, operands.of(node))
                    } else {
                        bothSides(node)
                    }
                is Calc -> beside(ref, inputColumns(node.id), node.assignments.map { it.name }.toSet())
                is Aggregate -> grouped(ref, node)
                is Project -> projected(ref, node)
                is Select ->
                    node.columns.mapIndexed { i, c ->
                        passed(ref, node.renames[c] ?: c, node.sources[i] ?: ColumnRef(null, c, node.location), node)
                    }
                else -> plain(ref)
            }
        val variable = JoinOperands.variableOf(node) ?: return cols
        return cols.map { it.copy(qualifiers = it.qualifiers + variable) }
    }

    /** The [input] with the columns [made] in the place of those that their names alone meant. */
    private fun beside(
        ref: PortRef,
        input: List<SidedColumn>,
        made: Set<String>,
    ): List<SidedColumn> =
        input
            .filterNot { it.plain && it.base in made }
            .map { if (it.base in made) it.copy(equal = false, aside = true) else it } +
            plain(ref).filter { it.base in made }

    private fun projected(
        ref: PortRef,
        node: Project,
    ): List<SidedColumn> {
        val input = inputColumns(node.id)
        val names = node.columns.indices.map { node.aliasOf(it) }
        if (node.passthrough) return beside(ref, input, names.filterNotNull().toSet())
        return node.columns.flatMapIndexed { i, c ->
            val name = names[i]
            when {
                c is ColumnRef && c.column == "*" -> input
                name == null -> emptyList()
                else -> listOf(passed(ref, name, c as? ColumnRef, node))
            }
        }
    }

    /** The keys, each with its table under its own name, and what is computed of the group. */
    private fun grouped(
        ref: PortRef,
        node: Aggregate,
    ): List<SidedColumn> =
        if (node.distinctAllColumns) {
            inputColumns(node.id)
        } else {
            node.groupBy.map { passed(ref, it, node.source(it), node) } + plain(ref).filter { it.base !in node.groupBy }
        }

    /** The column [name] of the row [ref], which [node] reads as [read]: under its own name it keeps its table. */
    private fun passed(
        ref: PortRef,
        name: String,
        read: ColumnRef?,
        node: Node,
    ): SidedColumn {
        val input = inputColumns(node.id)
        val from =
            read?.let { graph.columnOfTable(it, input) ?: input.firstOrNull { c -> c.plain && c.base == it.column } }
                ?: return SidedColumn(name, of(ref)?.get(name), null)
        if (from.base != name) return SidedColumn(name, from.type, from.origin)
        return from.copy(plain = true, equal = false, aside = false)
    }

    private fun plain(ref: PortRef): List<SidedColumn> {
        val o = origin(ref)
        return of(ref).orEmpty().map { (name, type) -> SidedColumn(name, type, o[name]) }
    }

    private fun bothSides(join: Join): List<SidedColumn> {
        val names = operands.of(join)
        val left = leftSide(join, names)
        val right = inputColumns(join.id, PortNames.RIGHT).map { it.of(names.last(), join).on(PortNames.RIGHT) }
        val equated = equated(join, left, right)
        val inLeft = left.map { it.base }.toSet()
        return left +
            right.map {
                if (it.base !in inLeft) it else it.copy(plain = false, equal = it.base in equated && it.alone())
            }
    }

    /** The columns of the left side of [join], whose operands have these [names]; those of a chain have their own. */
    private fun leftSide(
        join: Join,
        names: List<String?>,
    ): List<SidedColumn> {
        val first = names.first().takeIf { names.size == 2 }
        return inputColumns(join.id, PortNames.LEFT).map { it.of(first, join).on(PortNames.LEFT) }
    }

    /** The name alone says enough: it means this column, or one that a join made equal to it. */
    private fun SidedColumn.alone() = plain || equal

    /**
     * The names whose column of [right] the [join] makes equal to the one of [left]. After a left join such a column
     * may be empty, and the left one is the one that is meant; after a right or a full join the left one may be empty
     * as well, so there the name alone never says enough. A join by a relation is read in the model's names, as the
     * rows are; its own condition has the names of the database.
     */
    private fun equated(
        join: Join,
        left: List<SidedColumn>,
        right: List<SidedColumn>,
    ): Set<String> {
        if (join.type != JoinType.INNER && join.type != JoinType.LEFT) return emptySet()
        val on = graph.logicalJoins[join.id] ?: join.on ?: return emptySet()
        val cols = left + right
        return conjuncts(on)
            .mapNotNull { eq ->
                if (eq !is FunctionCall || eq.function != CatalogId.EQ) return@mapNotNull null
                val sides = eq.args.mapNotNull { (it as? ColumnRef)?.let { ref -> graph.columnOfTable(ref, cols) } }
                if (sides.size != 2 || sides[0].base != sides[1].base) return@mapNotNull null
                val apart = sides.count { c -> left.any { it === c } } == 1
                sides[0].base.takeIf { apart && sides.all { it.alone() } }
            }.toSet()
    }

    private fun conjuncts(e: Expression): List<Expression> =
        if (e is FunctionCall && e.function == CatalogId.AND) e.args.flatMap { conjuncts(it) } else listOf(e)

    /**
     * Why [ref] has no one column to read at [node], or null where it has one: its name, or its name with its table,
     * fits two columns that no join makes equal; or its table has no such column while another one has, which the name
     * alone would then read. A name that nothing has is no question of this rule, and nor is a row that is not known.
     */
    fun undecided(
        ref: ColumnRef,
        node: Node,
    ): Undecided? {
        // After a grouping a key has no table any more, and the decomposition writes it so.
        if (ref.port == null && ref.location in graph.refOperands) return null
        if ((if (node is Join) condition(node) else input(node.id)) == null) return null
        val row = if (node is Join) bothSides(node) else inputColumns(node.id)
        val alone = row.filter { it.base == ref.column }
        val fits =
            when {
                ref.port == null || ofOneTable(ref, node) -> alone
                // In its own condition a join knows its sides, whatever else has the place of the reference.
                node is Join && SidedColumn.isSide(ref.port!!) ->
                    graph.columnsOfTable(ref, row.filter { ref.port in it.qualifiers })
                else -> graph.columnsOfTable(ref, row)
            }
        if (fits.isEmpty()) return alone.firstOrNull { it.plain }?.let { astray(ref, node, it, row) }
        if (fits.size == 1) return null
        val one = fits.firstOrNull { it.plain }
        val first = one ?: fits.first()
        val other = fits.firstOrNull { it !== first && (one == null || !(it.equal || it.aside)) } ?: return null
        val tables = listOfNotNull(first.tableBeside(other), other.tableBeside(first)).distinct()
        return Undecided(written(ref, node, row), tables.takeIf { it.size > 1 }.orEmpty(), missing = false)
    }

    /** What an error calls the table of this column so that it is not taken for the one of [other]. */
    private fun SidedColumn.tableBeside(other: SidedColumn): String? =
        tables().firstOrNull { it !in other.tables() } ?: tables().firstOrNull()

    /** A `SELECT` over one table spells its alias `left` too; its columns may still have a side of a join before it. */
    private fun ofOneTable(
        ref: ColumnRef,
        node: Node,
    ): Boolean = node !is Join && SidedColumn.isSide(ref.port!!) && ref.location !in graph.refOperands && inSql(node)

    private fun inSql(node: Node): Boolean = graph.containerOf(node.id)?.fragment?.tag == "sql"

    /**
     * [ref] names a table that has no such column, and the name alone reads [other], which is another table's. Where no
     * column of the [row] came through a join there is no other table, and the name says enough.
     */
    private fun astray(
        ref: ColumnRef,
        node: Node,
        other: SidedColumn,
        row: List<SidedColumn>,
    ): Undecided? {
        val port = ref.port ?: return null
        if (row.none { c -> c.joined != null || c.qualifiers.any { SidedColumn.isSide(it) } }) return null
        val tables = other.tables()
        val otherSide = SidedColumn.isSide(port) && other.qualifiers.any { SidedColumn.isSide(it) && it != port }
        if (tables.isEmpty() && !otherSide) return null
        return Undecided(written(ref, node, row), tables.take(1), missing = true)
    }

    /**
     * What the text calls the table of [ref]; for an alias of a TTR-SQL text the name of its table, or null where it
     * has none. Such a text has no sides: `left` and `right` are how its first condition and a single table are kept.
     */
    private fun written(
        ref: ColumnRef,
        node: Node,
        row: List<SidedColumn>,
    ): String? {
        val operand = graph.refOperands[ref.location]
        if (operand != null) return row.firstOrNull { it.cameWith(operand) }?.tables()?.firstOrNull()
        val port = ref.port ?: return null
        if (!SidedColumn.isSide(port) || !inSql(node)) return port
        return if (node is Join) row.firstOrNull { port in it.qualifiers }?.tables()?.firstOrNull() else null
    }

    /** [ref] by the side of the join before [node], where it names its column by a variable or an entity. */
    fun bySide(
        ref: ColumnRef,
        node: Node,
    ): ColumnRef {
        if (ref.port == null || SidedColumn.isSide(ref.port!!)) return ref
        val column = graph.columnOfTable(ref, inputColumns(node.id)) ?: return ref
        return ColumnRef(column.qualifiers.firstOrNull { SidedColumn.isSide(it) }, ref.column, ref.location, ref.type)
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
        val o = SidedRow(computeOrigin(ref), { r -> graph.columnOfTable(r, columns(ref)) }, SidedColumn::origin)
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
