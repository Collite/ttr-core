// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import org.antlr.v4.runtime.Token
import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.ChainElem
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ConfigBlock
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.catalog.FunctionCatalog
import org.tatrman.ttrp.parser.generated.TTRSqlParser as P

/**
 * Clause→node decomposition (C2-a-β): lowers a TTR-SQL parse tree into canonical TTR-P
 * statements (the SAME AST canonical authoring emits), so downstream resolution + graph
 * construction are shared and bare ≡ embedded ≡ canonical graphs hold by construction.
 *
 * The C2-b α clause map: each `WITH` CTE → an SSA-labelled sub-chain (CTE name = SSA
 * label, E-b's inverse); `FROM a JOIN b ON` → `join(left:a, right:b, on:…, type:…)` with
 * `left`/`right` port qualifiers (C2-b-ii); `WHERE` → `filter`; `GROUP BY`/`HAVING` →
 * `aggregate {…}` + trailing `filter`; the SELECT list → `project`/`calc`; `DISTINCT` →
 * `distinct`; set-ops → `union`/`intersect`/`except`; `ORDER BY` → `sort`; `LIMIT` →
 * `limit`; `VALUES` → `values`. `SELECT *` expands against [schemas] when known (T6.1.6).
 */
class TtrSqlDecomposer(
    private val loc: TtrSqlLoc,
    catalog: FunctionCatalog,
    /** Table/port name → ordered column names, for `SELECT *` expansion (empty ⇒ star kept as a sentinel). */
    private val schemas: Map<String, List<String>> = emptyMap(),
    /** The text runs as a statement made from its graph: see [TtrSql.decompose]. */
    private val compiled: Boolean = false,
    /** The [compiled] text is a program's and no recipe's: see [TtrSql.decompose]. */
    private val ofProgram: Boolean = false,
) {
    private val exprFolder = TtrSqlExpr(loc, catalog)
    private val pre = mutableListOf<Statement>()
    private val derived = LinkedHashMap<String, SourceLocation>()
    private var cteNames = mutableSetOf<String>()
    private var synth = 0

    data class Result(
        val statements: List<Statement>,
        /** Each table that is no CTE and has no full name, with the first place of its name. */
        val derivedInPorts: Map<String, SourceLocation>,
        /** See [org.tatrman.ttrp.ast.FragmentDecomposition.refOperands]. */
        val refOperands: Map<org.tatrman.ttrp.ast.SourceLocation, String> = emptyMap(),
        /**
         * What the statements lack of the text, each with its place and the id that refuses it: a `GROUP BY` or
         * `ORDER BY` item that is no column, for they hold keys by name, and `DESC`, `NULLS FIRST` and `OFFSET`.
         */
        val lost: List<Pair<TtrpDiagnosticId, SourceLocation>> = emptyList(),
    )

    /** The operand each post-join qualified column named (AU-core-P2), filled while decomposing. */
    private val refOperands = LinkedHashMap<org.tatrman.ttrp.ast.SourceLocation, String>()

    private val lost = mutableListOf<Pair<TtrpDiagnosticId, SourceLocation>>()

    /** An item of a SELECT: the [name] it gives out, and the [column] of the operand [table] that it is, if any. */
    private class Selected(
        val name: String?,
        val table: String?,
        val column: String?,
    )

    /** The items of a SELECT with its operands by table and alias (none for one table). */
    private class SelectScope(
        val items: List<Selected>,
        val operands: Map<String, String>,
    )

    /** The scope of the SELECT that was read last; null for one with a `*` and for `VALUES`. */
    private var scope: SelectScope? = null

    /** The operands of the SELECT that was read last, by table and alias. */
    private var tables: Map<String, String> = emptyMap()

    /** A `GROUP BY` item: the reference, the operand it names, and the name its column has after the grouping. */
    private class GroupKey(
        val ref: ColumnRef,
        val table: String?,
        val name: String,
    )

    fun decompose(
        program: P.FragmentProgramContext,
        outPort: String?,
    ): Result {
        val out = mutableListOf<Statement>()
        program.withClause()?.cte()?.forEach { cte ->
            val name = sqlName(cte.name.text)
            val chain = decomposeQuery(cte.queryExpression())
            out += drainPre()
            out += assign(name, chain, loc.of(cte))
            cteNames += name
        }
        val finalChain = decomposeQuery(program.queryExpression())
        out += drainPre()
        out +=
            if (outPort != null) {
                assign(outPort, finalChain, loc.of(program.queryExpression()))
            } else {
                ChainStmt(finalChain, loc.of(program.queryExpression()))
            }
        return Result(out, derived.toMap(), refOperands.toMap(), lost.toList())
    }

    // ---- query / core ----

    private fun decomposeQuery(qe: P.QueryExpressionContext): Chain {
        val cores = qe.selectCore()
        val ops = qe.setOp()
        var (elems, next) = intersections(qe, 0)
        // The items of a set operation have no table; its rows are named as in the first SELECT.
        val sorted = scope.takeIf { cores.size == 1 }
        val named = tables.takeIf { cores.size == 1 }.orEmpty()
        // UNION and EXCEPT from left to right, over what the INTERSECTs give.
        while (next < cores.size) {
            val op = ops[next - 1]
            val left = materialize(Chain(elems, loc.of(qe)), loc.of(qe))
            val (arm, after) = intersections(qe, next)
            val right = materialize(Chain(arm, loc.of(qe)), loc.of(qe))
            val combined = setOperation(if (op.UNION() != null) "union" else "except", left, right, loc.of(qe))
            // `union` keeps every row, as UNION ALL does. A UNION gives each row once.
            val once = op.UNION() != null && op.ALL() == null
            elems = listOfNotNull(combined, if (once) opCall("distinct", emptyList(), null, loc.of(op)) else null)
            next = after
        }
        qe.orderByClause()?.let { elems = elems + sortElem(it, sorted, named) }
        qe.limitClause()?.let { elems = elems + limitElem(it) }
        return Chain(elems, loc.of(qe))
    }

    /** The SELECT at [first] with each INTERSECT right behind it, which SQL takes first, and the index after them. */
    private fun intersections(
        qe: P.QueryExpressionContext,
        first: Int,
    ): Pair<List<ChainElem>, Int> {
        val cores = qe.selectCore()
        val ops = qe.setOp()
        var elems = decomposeCore(cores[first])
        var at = first
        while (at < ops.size && ops[at].INTERSECT() != null) {
            val left = materialize(Chain(elems, loc.of(qe)), loc.of(qe))
            val right = materialize(Chain(decomposeCore(cores[++at]), loc.of(qe)), loc.of(qe))
            elems = listOf(setOperation("intersect", left, right, loc.of(qe)))
        }
        return elems to at + 1
    }

    private fun setOperation(
        name: String,
        left: String,
        right: String,
        at: SourceLocation,
    ): OpCall = opCall(name, listOf(refArg(null, left, at), refArg(null, right, at)), null, at)

    private fun decomposeCore(core: P.SelectCoreContext): List<ChainElem> =
        when (core) {
            is P.ValuesQueryContext -> {
                scope = null
                tables = emptyMap()
                listOf(opCall("values", emptyList(), null, loc.of(core)))
            }
            is P.SelectQueryContext -> decomposeSelect(core)
            else -> error("unhandled selectCore: ${core::class.simpleName}")
        }

    private fun decomposeSelect(core: P.SelectQueryContext): List<ChainElem> {
        val elems = mutableListOf<ChainElem>()
        val aliasPort = mutableMapOf<String, String>()
        // AU-core-P2: table / alias → the operand it names in a join chain (a loaded table's variable, an in-port,
        // a CTE) — what a post-join `l.state` reads, beside its `left` (see [Result.refOperands]).
        val operands = mutableMapOf<String, String>()

        // FROM / JOIN.
        val from = core.fromClause()
        if (from != null) {
            val base = fromItemName(from.fromItem())
            noteExternal(base.first, from.fromItem())
            val joins = from.joinClause()
            if (joins.isEmpty()) {
                elems += baseHead(base.first, loc.of(from.fromItem()))
                base.second?.let { aliasPort[it] = "left" }
                aliasPort[base.first] = "left"
            } else {
                // Left-deep join chain. For a single join (the hero) no intermediate name is needed.
                var leftName = operandRef(base.first, loc.of(from.fromItem()))
                val named = mutableListOf(leftName)
                operands[base.first] = leftName
                base.second?.let { operands[it] = leftName }
                // Every table (and alias) joined so far is a column source of the NEXT join's left input — so a
                // qualifier naming any of them reads `left` (AU-core-P1: only the first table's did, and a later
                // `q.line_id` came out unqualified, ambiguous against a right side with the same column).
                val joinedSoFar = (listOf(base.first) + listOfNotNull(base.second)).toMutableList()
                for ((idx, jc) in joins.withIndex()) {
                    val rightItem = fromItemName(jc.fromItem())
                    noteExternal(rightItem.first, jc.fromItem())
                    val rightName = operandRef(rightItem.first, loc.of(jc.fromItem()))
                    val operand = SqlOperands.next(rightName, named).also { named += it }
                    // Beside an alias of its own, a name that is there already stays the earlier one's: `a JOIN a s`.
                    val byName = rightItem.second == null || rightItem.first !in joinedSoFar
                    if (byName) operands[rightItem.first] = operand
                    rightItem.second?.let { operands[it] = operand }
                    val ap = mutableMapOf<String, String>()
                    // qualifiers for THIS join's ON: first operand → left, joined → right (C2-b-ii).
                    joinedSoFar.forEach { ap[it] = "left" }
                    ap[leftName] = "left"
                    if (byName) ap[rightItem.first] = "right"
                    rightItem.second?.let { ap[it] = "right" }
                    joinedSoFar.addAll(listOfNotNull(rightItem.first, rightItem.second))
                    val before = exprFolder.qualifiers.keys.toSet()
                    val onExpr = exprFolder.fold(jc.expr(), ap)
                    // In a later join `left` is every table so far, so a condition keeps the operand it named there.
                    if (idx > 0) {
                        exprFolder.qualifiers
                            .filter { (at, q) -> at !in before && ap[q] == "left" }
                            .forEach { (at, q) -> operands[q]?.let { refOperands[at] = it } }
                    }
                    val joinCall =
                        opCall(
                            "join",
                            listOf(
                                refArg("left", leftName, loc.of(jc)),
                                refArg("right", rightName, loc.of(jc)),
                                namedArg("on", onExpr, loc.of(jc.expr())),
                                refArg("type", joinKind(jc), loc.of(jc)),
                            ),
                            null,
                            loc.of(jc),
                        )
                    if (idx == joins.lastIndex) {
                        elems += joinCall
                        aliasPort.putAll(ap)
                    } else {
                        leftName = synthName()
                        pre += assign(leftName, Chain(listOf(joinCall), loc.of(jc)), loc.of(jc))
                    }
                }
            }
        }

        // Folds after the join chain record which operand each qualified column named.
        val seen = exprFolder.qualifiers.keys.toSet()

        fun noteOperands() {
            if (operands.isEmpty()) return
            exprFolder.qualifiers
                .filterKeys { it !in seen }
                .forEach { (at, q) -> operands[q]?.let { refOperands[at] = it } }
        }

        // WHERE — EXISTS/IN-subquery desugar to semi/anti Join (T6.1.6), else Filter.
        core.whereClause()?.let { w ->
            val semiAnti = trySemiAntiDesugar(w.expr(), elems, aliasPort)
            if (semiAnti != null) {
                elems.clear()
                elems += semiAnti
            } else {
                elems +=
                    opCall(
                        "filter",
                        listOf(namedArg(null, exprFolder.fold(w.expr(), aliasPort), loc.of(w.expr()))),
                        null,
                        loc.of(w),
                    )
            }
        }

        // GROUP BY (+ HAVING) → aggregate + trailing filter.
        val group = core.groupByClause()
        var projectedByAggregate = false
        if (group != null || selectHasAggregate(core.selectList())) {
            val keys = groupKeys(core.selectList(), group, aliasPort, operands)
            elems += aggregateElem(core.selectList(), group, aliasPort, keys, operands)
            group?.having?.let {
                val condition =
                    outsideCalls(exprFolder.fold(it, aliasPort)) { ref -> ofGroups(ref, keys, operands) }
                elems += opCall("filter", listOf(namedArg(null, condition, loc.of(it))), null, loc.of(it))
            }
            // DISTINCT and a set operation compare whole rows, so those have the selected columns and no other.
            val combined = (core.parent as? P.QueryExpressionContext)?.setOp().orEmpty().isNotEmpty()
            val whole = ofProgram || core.DISTINCT() != null || combined
            if (compiled) projectOverGroups(core.selectList(), aliasPort, keys, operands, whole)?.let { elems += it }
            projectedByAggregate = true
        }

        // SELECT list → project/calc (unless the aggregate produced the output columns).
        if (!projectedByAggregate) {
            if (compiled) refuseOneNameTwice(core.selectList(), aliasPort, operands)
            elems += projectElem(core.selectList(), aliasPort)
        }

        noteOperands()
        // The groups of a program have the names of their keys, not those that the SELECT gives them.
        scope = if (compiled || !projectedByAggregate) scopeOf(core.selectList(), aliasPort, operands) else null
        tables = operands.toMap()

        // DISTINCT → distinct.
        if (core.DISTINCT() != null) elems += opCall("distinct", emptyList(), null, loc.of(core))

        return elems
    }

    // ---- clause elements ----

    private fun projectElem(
        list: P.SelectListContext,
        ap: Map<String, String>,
    ): ChainElem {
        // A select item's `AS alias` names the projected column (AU-core-P1: it was dropped, so a computed column
        // reached the graph unnamed); it rides as the argument's name, which the graph builder reads as the alias.
        val cols = mutableListOf<Pair<String?, Expression>>()
        for (item in list.selectItem()) {
            when (item) {
                is P.StarAllContext -> cols += expandStar(null, item).map { null to it }
                is P.StarQualifiedContext -> cols += expandStar(sqlName(item.qualifier.text), item).map { null to it }
                is P.ExprItemContext -> {
                    val e = exprFolder.fold(item.expr(), ap)
                    cols += item.alias?.text?.let { sqlName(it) } to e
                }
            }
        }
        return opCall("project", cols.map { (alias, e) -> namedArg(alias, e, e.location) }, null, loc.of(list))
    }

    private fun expandStar(
        qualifier: String?,
        at: org.antlr.v4.runtime.ParserRuleContext,
    ): List<Expression> {
        val key = qualifier ?: schemas.keys.firstOrNull()
        val cols = key?.let { schemas[it] }
        return if (cols != null) {
            cols.map { ColumnRef(port = null, column = it, location = loc.of(at)) }
        } else {
            // Schema not known at this stage — keep a `*` sentinel (expansion is internal, C2-b-iii β).
            listOf(ColumnRef(port = qualifier, column = "*", location = loc.of(at)))
        }
    }

    private fun aggregateElem(
        list: P.SelectListContext,
        group: P.GroupByClauseContext?,
        ap: Map<String, String>,
        keys: List<GroupKey>,
        operands: Map<String, String>,
    ): ChainElem {
        val entries = mutableListOf<org.tatrman.ttrp.ast.ConfigEntry>()
        if (keys.isNotEmpty()) {
            // After a join a key keeps the table that its text names; a key with a name of its own keeps its column.
            val sources = keys.filter { it.table != null || it.name != it.ref.column }.associate { it.name to it.ref }
            entries += GroupByEntry(keys.map { it.name }, loc.of(group!!), sources)
        }
        for (item in list.selectItem()) {
            if (item is P.ExprItemContext) {
                val e = exprFolder.fold(item.expr(), ap)
                if (containsAggregate(e)) {
                    val name = aggregateName(item, e, entries.size)
                    entries += AssignEntry(name, overKeys(e, keys, operands), loc.of(item))
                }
            }
        }
        return OpCall("aggregate", emptyList(), ConfigBlock(entries, loc.of(list)), loc.of(list))
    }

    private fun aggregateName(
        item: P.ExprItemContext,
        e: Expression,
        at: Int,
    ): String = item.alias?.text?.let { sqlName(it) } ?: (e as? AggregateCall)?.function?.name ?: "agg$at"

    /**
     * The keys of [group]. A recipe's rows hold a name once, so of two grouped columns of one name each needs the name
     * that the SELECT gives it.
     */
    private fun groupKeys(
        list: P.SelectListContext,
        group: P.GroupByClauseContext?,
        ap: Map<String, String>,
        operands: Map<String, String>,
    ): List<GroupKey> {
        val refs = group?.groupItem().orEmpty().mapNotNull { keyColumn(it.expr(), ap, TtrpDiagnosticId.SQL_016) }
        val keys = refs.map { GroupKey(it, tableOf(it, operands), it.column) }
        if (!compiled) return keys
        val distinct = keys.distinctBy { it.table to it.name }
        val names = mutableSetOf<String>()
        return distinct.map { key ->
            if (distinct.count { it.name == key.name } == 1) return@map key
            val given =
                scopeOf(list, ap, operands)
                    ?.items
                    ?.firstOrNull { it.column == key.ref.column && it.table == key.table }
                    ?.name
                    ?.takeIf { names.add(it) }
            if (given == null) lost += TtrpDiagnosticId.SQL_022 to key.ref.location
            GroupKey(key.ref, key.table, given ?: key.name)
        }
    }

    private fun tableOf(
        ref: ColumnRef,
        operands: Map<String, String>,
    ): String? = exprFolder.qualifiers[ref.location]?.let { operands[it] }

    /** A recipe's rows hold a name once, so whoever reads them gets one of two columns with one name. */
    private fun refuseOneNameTwice(
        list: P.SelectListContext,
        ap: Map<String, String>,
        operands: Map<String, String>,
    ) {
        val named = mutableMapOf<String, Any>()
        for (item in list.selectItem().filterIsInstance<P.ExprItemContext>()) {
            val ref = exprFolder.fold(item.expr(), ap) as? ColumnRef
            val name = item.alias?.text?.let { sqlName(it) } ?: ref?.column ?: continue
            // One column that is written twice is one column.
            val column: Any = ref?.let { tableOf(it, operands) to it.column } ?: item
            if (named.getOrPut(name) { column } != column) lost += TtrpDiagnosticId.SQL_022 to loc.of(item)
        }
    }

    /**
     * What [ref] in a `HAVING` reads: a key by the name it has after the grouping, or an aggregate by its name. In a
     * recipe a column of a table that is no key is refused; its name alone would read the key of another table.
     */
    private fun ofGroups(
        ref: ColumnRef,
        keys: List<GroupKey>,
        operands: Map<String, String>,
    ): Expression {
        val key = keyOf(ref, keys, operands)
        if (!compiled) return key?.takeIf { it.name != ref.column }?.after(ref) ?: ref
        if (key == null && ref.port != null) lost += TtrpDiagnosticId.SQL_023 to ref.location
        return key?.after(ref) ?: ref
    }

    private fun keyOf(
        ref: ColumnRef,
        keys: List<GroupKey>,
        operands: Map<String, String>,
    ): GroupKey? {
        val table = tableOf(ref, operands)
        val same = keys.filter { it.ref.column == ref.column }
        // The name alone of two grouped columns says neither.
        if (compiled && table == null && same.distinctBy { it.table }.size > 1) {
            lost += TtrpDiagnosticId.SQL_022 to ref.location
        }
        return same.firstOrNull { it.table == table } ?: same.firstOrNull { it.table == null || table == null }
    }

    /** What [ref] reads after the grouping: the key's column, which has no table any more. */
    private fun GroupKey.after(ref: ColumnRef) = ColumnRef(null, name, ref.location)

    /** In a recipe: [e] with its keys read after the grouping, and what is no key refused. */
    private fun overKeys(
        e: Expression,
        keys: List<GroupKey>,
        operands: Map<String, String>,
    ): Expression =
        if (!compiled) {
            e
        } else {
            outsideCalls(e) { ref ->
                keyOf(ref, keys, operands)?.after(ref) ?: ref.also { lost += TtrpDiagnosticId.SQL_023 to it.location }
            }
        }

    /**
     * The SELECT of a grouped query as a projection over the groups, where it is more than the keys by their names and
     * the aggregates: a key with an alias, an expression of keys, a constant. Null where the groups are the result.
     */
    private fun projectOverGroups(
        list: P.SelectListContext,
        ap: Map<String, String>,
        keys: List<GroupKey>,
        operands: Map<String, String>,
        whole: Boolean,
    ): ChainElem? {
        var more = false
        var entry = if (keys.isEmpty()) 0 else 1
        val aggregates = mutableListOf<String>()
        val columns = mutableListOf<Arg>()
        for (item in list.selectItem()) {
            if (item !is P.ExprItemContext) {
                lost += TtrpDiagnosticId.SQL_023 to loc.of(item)
                continue
            }
            val e = exprFolder.fold(item.expr(), ap)
            val at = loc.of(item)
            if (containsAggregate(e)) {
                val name = aggregateName(item, e, entry++)
                aggregates += name
                columns += namedArg(name, ColumnRef(null, name, at), at)
                continue
            }
            val alias = item.alias?.text?.let { sqlName(it) }
            val read = overKeys(e, keys, operands)
            val name = alias ?: (e as? ColumnRef)?.column
            if (read !is ColumnRef || read.column != name) more = true
            columns += namedArg(name, read, at)
        }
        val rowsDiffer = columns.map { it.name } != keys.map { it.name } + aggregates
        return if (more || (whole && rowsDiffer)) opCall("project", columns, null, loc.of(list)) else null
    }

    private fun scopeOf(
        list: P.SelectListContext,
        ap: Map<String, String>,
        operands: Map<String, String>,
    ): SelectScope? {
        val items =
            list.selectItem().map { item ->
                if (item !is P.ExprItemContext) return null
                val ref = exprFolder.fold(item.expr(), ap) as? ColumnRef
                Selected(
                    item.alias?.text?.let { sqlName(it) } ?: ref?.column,
                    ref?.let { tableOf(it, operands) },
                    ref?.column,
                )
            }
        return SelectScope(items, operands)
    }

    private fun sortElem(
        ob: P.OrderByClauseContext,
        scope: SelectScope?,
        tables: Map<String, String>,
    ): ChainElem {
        val keys =
            ob.sortKey().mapNotNull { key ->
                val column = keyColumn(key.expr(), emptyMap(), TtrpDiagnosticId.SQL_017)
                // `ASC` and `NULLS LAST` say what every emitter does anyway.
                key.FIRST()?.let { lost += TtrpDiagnosticId.SQL_019 to placeOf(key.NULLS().symbol, it.symbol) }
                column?.let { sortName(it, scope) }?.let { name ->
                    val keepsTable = (!compiled || ofProgram) && name == column.column
                    ExprArg(
                        ColumnRef(null, name, loc.of(ob)),
                        loc.of(ob),
                        descending = compiled && key.DESC() != null,
                        written = if (keepsTable) writtenKey(column, tables) else null,
                    )
                }
            }
        return opCall("sort", keys.map { Arg(null, it, loc.of(ob)) }, null, loc.of(ob))
    }

    /** The key [ref] with the word that the text has for its table, and its operand noted; null where it has none. */
    private fun writtenKey(
        ref: ColumnRef,
        tables: Map<String, String>,
    ): ColumnRef? {
        val word = exprFolder.qualifiers[ref.location] ?: return null
        refOperands[ref.location] = tables[word] ?: return null
        return ref.copy(port = word)
    }

    /**
     * The sort stands after the SELECT, so it reads the name that the SELECT gives to the column of [ref]: its own
     * names first, as SQL has it. In a recipe a column that is not selected is refused.
     */
    private fun sortName(
        ref: ColumnRef,
        scope: SelectScope?,
    ): String? {
        if (scope == null) return ref.column
        val written = exprFolder.qualifiers[ref.location]
        if (written == null && scope.items.any { it.name == ref.column }) return ref.column
        val table = written?.let { scope.operands[it] }
        val same = scope.items.filter { it.column == ref.column }
        val near = same.filter { it.table == null || table == null }
        val item =
            same.firstOrNull { it.table == table }
                ?: near.firstOrNull()?.takeIf { first -> near.all { it.table == first.table } }
        if (item == null) lost += TtrpDiagnosticId.SQL_024 to ref.location
        return item?.name ?: ref.column.takeIf { !compiled }
    }

    private fun placeOf(
        first: Token,
        last: Token,
    ): SourceLocation {
        val end = loc.of(last)
        return loc.of(first).copy(endLine = end.endLine, endColumn = end.endColumn, offsetEnd = end.offsetEnd)
    }

    /** The column that a key names, or null for anything else, which [id] refuses in a recipe. */
    private fun keyColumn(
        key: P.ExprContext,
        ap: Map<String, String>,
        id: TtrpDiagnosticId,
    ): ColumnRef? {
        val column = exprFolder.fold(key, ap) as? ColumnRef
        if (column == null) lost += id to loc.of(key)
        return column
    }

    private fun limitElem(lc: P.LimitClauseContext): ChainElem {
        val n = lc.count.text
        lc.off?.takeIf { it.text.any { digit -> digit in '1'..'9' } }?.let {
            lost += TtrpDiagnosticId.SQL_020 to placeOf(lc.OFFSET().symbol, it)
        }
        return opCall(
            "limit",
            listOf(namedArg(null, Literal(LiteralValue.Num(n), loc.of(lc)), loc.of(lc))),
            null,
            loc.of(lc),
        )
    }

    // ---- semi/anti desugar (T6.1.6) ----

    private fun trySemiAntiDesugar(
        where: P.ExprContext,
        baseElems: List<ChainElem>,
        ap: Map<String, String>,
    ): List<ChainElem>? {
        // Only a WHERE that is EXACTLY an EXISTS / NOT EXISTS / x IN (subquery) / x NOT IN (subquery).
        val unwrapped = unwrapPredicate(where) ?: return null
        val leftName = baseRefName(baseElems) ?: return null
        val pred = unwrapped.pred
        return when (pred) {
            is P.ExistsPredicateContext -> {
                // A leading `NOT EXISTS` is an ANTI join; a bare `EXISTS` is SEMI. (The EXISTS
                // correlation lives inside the subquery's own WHERE — outside the structural cut —
                // so `on` stays null: an unconditioned existence match.)
                val sub = materialize(decomposeQuery(pred.queryExpression()), loc.of(pred))
                val type = if (unwrapped.negated) "anti" else "semi"
                listOf(semiAntiJoin(leftName, sub, type, null, loc.of(pred)))
            }
            is P.InPredicateContext -> {
                val subQ = pred.queryExpression() ?: return null
                val sub = materialize(decomposeQuery(subQ), loc.of(pred))
                // `x NOT IN` and an outer `NOT (x IN …)` both negate; either one alone ⇒ ANTI (XOR).
                val type = if (unwrapped.negated != (pred.NOT() != null)) "anti" else "semi"
                // `x IN (SELECT y …)` carries a real correlation `left.x = right.y` (unlike EXISTS).
                val equal = inCorrelation(pred, subQ, ap)
                val on = if (compiled && type == "anti") equal?.let(::orEmpty) else equal
                listOf(semiAntiJoin(leftName, sub, type, on, loc.of(pred)))
            }
            else -> null
        }
    }

    /** A single-level-unwrapped WHERE predicate plus whether a leading `NOT` negated it. */
    private data class Unwrapped(
        val pred: P.PredicateContext,
        val negated: Boolean,
    )

    private fun unwrapPredicate(where: P.ExprContext): Unwrapped? {
        val or = where.orExpr()
        if (or.andExpr().size != 1) return null
        val and = or.andExpr(0)
        if (and.notExpr().size != 1) return null
        val notE = and.notExpr(0)
        val neg = notE.NOT() != null
        // One clean level: `NOT <pred>` unwraps to the inner predicate; a bare predicate is itself.
        val pred = if (neg) notE.notExpr()?.predicate() else notE.predicate()
        return pred?.let { Unwrapped(it, neg) }
    }

    /**
     * The correlation for `x IN (SELECT y …)`: `left.x = right.y`, where `y` is the subquery's
     * single output column. Null (unconditioned) when either side isn't a plain single column.
     */
    private fun inCorrelation(
        pred: P.InPredicateContext,
        subQ: P.QueryExpressionContext,
        ap: Map<String, String>,
    ): FunctionCall? {
        val lhs = exprFolder.foldAdd(pred.addExpr(), ap) as? ColumnRef ?: return null
        val rightCol = singleOutputColumn(subQ) ?: return null
        return FunctionCall(
            CatalogId.EQ,
            listOf(
                ColumnRef(port = "left", column = lhs.column, location = lhs.location),
                ColumnRef(port = "right", column = rightCol, location = lhs.location),
            ),
            lhs.location,
        )
    }

    /**
     * The condition by which a recipe's `x NOT IN (SELECT y …)` leaves a row out: [equal], `x = y`, or one of the two
     * is empty. An empty `y` leaves out every row and an empty `x` its own, unless the subquery has no row at all.
     */
    private fun orEmpty(equal: FunctionCall): Expression =
        equal.args.fold(equal as Expression) { condition, side ->
            FunctionCall(CatalogId.OR, listOf(condition, IsNull(side, negated = false, side.location)), equal.location)
        }

    /** The single projected column of a `SELECT col FROM …` subquery, or null if it isn't one. */
    private fun singleOutputColumn(qe: P.QueryExpressionContext): String? {
        val core = qe.selectCore().singleOrNull() as? P.SelectQueryContext ?: return null
        val item = core.selectList().selectItem().singleOrNull() as? P.ExprItemContext ?: return null
        return (exprFolder.fold(item.expr(), emptyMap()) as? ColumnRef)?.column
    }

    private fun semiAntiJoin(
        leftName: String,
        rightName: String,
        type: String,
        on: Expression?,
        at: SourceLocation,
    ): ChainElem =
        opCall(
            "join",
            listOfNotNull(
                refArg("left", leftName, at),
                refArg("right", rightName, at),
                on?.let { namedArg("on", it, at) },
                refArg("type", type, at),
            ),
            null,
            at,
        )

    private fun baseRefName(elems: List<ChainElem>): String? =
        (elems.singleOrNull() as? DottedRef)?.parts?.firstOrNull()

    // ---- helpers ----

    private fun materialize(
        chain: Chain,
        at: SourceLocation,
    ): String {
        (chain.elements.singleOrNull() as? DottedRef)?.let { return it.parts.first() }
        val name = synthName()
        pre += assign(name, chain, at)
        return name
    }

    private fun selectHasAggregate(list: P.SelectListContext): Boolean =
        list.selectItem().any { it is P.ExprItemContext && containsAggregate(exprFolder.fold(it.expr(), emptyMap())) }

    private fun containsAggregate(e: Expression): Boolean =
        when (e) {
            is AggregateCall -> true
            is FunctionCall -> e.args.any { containsAggregate(it) }
            is Cast -> containsAggregate(e.expr)
            is CaseWhen ->
                compiled &&
                    (e.branches.flatMap { listOf(it.first, it.second) } + listOfNotNull(e.elseExpr))
                        .any { containsAggregate(it) }
            is InList -> compiled && (e.items + e.expr).any { containsAggregate(it) }
            is IsNull -> compiled && containsAggregate(e.expr)
            else -> false
        }

    /** [e] with every column reference outside an aggregate call mapped by [f]. */
    private fun outsideCalls(
        e: Expression,
        f: (ColumnRef) -> Expression,
    ): Expression =
        when (e) {
            is ColumnRef -> f(e)
            is FunctionCall -> e.copy(args = e.args.map { outsideCalls(it, f) })
            is Cast -> e.copy(expr = outsideCalls(e.expr, f))
            is CaseWhen ->
                e.copy(
                    branches = e.branches.map { (w, then) -> outsideCalls(w, f) to outsideCalls(then, f) },
                    elseExpr = e.elseExpr?.let { outsideCalls(it, f) },
                )
            is InList -> e.copy(expr = outsideCalls(e.expr, f), items = e.items.map { outsideCalls(it, f) })
            is IsNull -> e.copy(expr = outsideCalls(e.expr, f))
            else -> e
        }

    private fun fromItemName(fi: P.FromItemContext): Pair<String, String?> {
        val ref = fi.tableRef()
        val name = (listOf(sqlName(ref.identifier().text)) + ref.namePart().map { sqlName(it.text) }).joinToString(".")
        val alias = fi.alias?.text?.let { sqlName(it) }
        return name to alias
    }

    /** A table only counts as a derived in-port when it is a bare name (not a CTE, not a qname). */
    private fun noteExternal(
        name: String,
        item: P.FromItemContext,
    ) {
        if (!isCte(name) && !name.contains(".")) derived.putIfAbsent(name, loc.of(item.tableRef()))
    }

    /** The chain head for a FROM-single-table: a qname → `load(qname)`; a bare name (in-port/CTE) → a ref. */
    private fun baseHead(
        name: String,
        at: SourceLocation,
    ): ChainElem = if (name.contains(".") && !isCte(name)) loadCall(name, at) else dref(name, at)

    /** A join operand: a bare in-port/CTE name is referenced directly; a qname is loaded to a synth name. */
    private fun operandRef(
        name: String,
        at: SourceLocation,
    ): String {
        if (!name.contains(".") || isCte(name)) return name
        val n = synthName()
        pre += assign(n, Chain(listOf(loadCall(name, at)), at), at)
        return n
    }

    private fun loadCall(
        qname: String,
        at: SourceLocation,
    ): OpCall {
        val parts = qname.split(".")
        val ref =
            ColumnRef(port = parts.dropLast(1).joinToString(".").ifEmpty { null }, column = parts.last(), location = at)
        return opCall("load", listOf(Arg(null, ExprArg(ref, at), at)), null, at)
    }

    private fun joinKind(jc: P.JoinClauseContext): String {
        val k = jc.joinKind() ?: return "inner"
        return when {
            k.LEFT() != null -> "left"
            k.RIGHT() != null -> "right"
            k.FULL() != null -> "full"
            k.CROSS() != null -> "cross"
            else -> "inner"
        }
    }

    private fun isCte(name: String): Boolean = name in cteNames

    private fun synthName(): String = "${SqlOperands.SYNTHETIC}${synth++}"

    private fun drainPre(): List<Statement> {
        val p = pre.toList()
        pre.clear()
        return p
    }

    // ---- canonical AST builders ----

    private fun assign(
        target: String,
        chain: Chain,
        at: SourceLocation,
    ): Assignment = Assignment(target = target, targetLocation = at, chain = chain, location = at)

    private fun opCall(
        name: String,
        args: List<Arg>,
        config: ConfigBlock?,
        at: SourceLocation,
    ): OpCall = OpCall(name, args, config, at)

    private fun dref(
        name: String,
        at: SourceLocation,
    ): DottedRef = DottedRef(name.split("."), at)

    private fun namedArg(
        name: String?,
        expr: Expression,
        at: SourceLocation,
    ): Arg = Arg(name, ExprArg(expr, at), at)

    private fun refArg(
        name: String?,
        ref: String,
        at: SourceLocation,
    ): Arg = Arg(name, ExprArg(ColumnRef(port = null, column = ref, location = at), at), at)
}
