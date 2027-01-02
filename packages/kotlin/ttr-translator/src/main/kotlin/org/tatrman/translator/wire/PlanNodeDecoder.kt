// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.tatrman.plan.v1.AggregateNode
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.JoinNode
import org.tatrman.plan.v1.JoinType
import org.tatrman.plan.v1.LimitOffsetNode
import org.tatrman.plan.v1.ParameterRef
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.SortKey
import org.tatrman.plan.v1.SortNode
import org.tatrman.plan.v1.UnionNode
import org.tatrman.plan.v1.ValuesNode
import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.JoinRelType
import org.apache.calcite.rel.hint.Hintable
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlAggFunction
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.rel.RelCollations
import org.apache.calcite.rel.logical.LogicalProject
import org.apache.calcite.rel.logical.LogicalSort
import org.apache.calcite.tools.RelBuilder
import org.tatrman.translator.framework.TranslatorFramework
import org.tatrman.translator.functions.FunctionCatalog
import org.tatrman.translator.joiner.JoinerPlanWalker
import org.tatrman.plan.v1.schemaCodeToToken

/**
 * Decode a v1 proto [PlanNode] back into a Calcite [RelNode] using the
 * framework's [RelBuilder]. Inverse of [PlanNodeEncoder].
 *
 * The decoder threads a single [RelBuilder] through the recursive descent;
 * each branch leaves its sub-tree on the builder's stack and the parent
 * pops it. RelBuilder enforces stack discipline, so a buggy decoder fails
 * loudly with `IllegalStateException` ("expected exactly one rel on the
 * stack") rather than producing a wrong tree.
 */
object PlanNodeDecoder {
    /** Decode [plan]; a failure throws the decoder's or Calcite's own exception or error, unchanged (see [decodeNamed]). */
    fun decode(
        plan: PlanNode,
        framework: TranslatorFramework,
    ): RelNode =
        try {
            decodeNamed(plan, framework)
        } catch (ex: DecodeException) {
            throw ex.cause
        }

    /**
     * As [decode], but a failure is a [DecodeException] naming the innermost node that failed, its cause the original
     * exception (ttr-core#407: REL_NODE re-entry reported a Calcite `IllegalArgumentException` with no message as an
     * unresolved schema, and nothing said where).
     */
    fun decodeNamed(
        plan: PlanNode,
        framework: TranslatorFramework,
    ): RelNode {
        val builder = framework.newRelBuilder()
        push(builder, plan, framework.functionCatalog)
        return builder.build()
    }

    /**
     * A [decodeNamed] failure: [nodeCase] is the innermost plan node whose decode threw [cause] — an exception or a
     * Calcite `AssertionError` (an engine invariant). The message is the one REL_NODE failure format,
     * `"<Class>: <message|no message> at <nodeCase>"` ([describe]).
     */
    class DecodeException(
        val nodeCase: PlanNode.NodeCase,
        override val cause: Throwable,
    ) : RuntimeException(describe(cause, nodeCase), cause)

    /** The REL_NODE decode failure text: `"<Class>: <message|no message> at <nodeCase>"`. */
    fun describe(
        cause: Throwable,
        nodeCase: PlanNode.NodeCase,
    ): String = "${cause.javaClass.simpleName}: ${cause.message ?: "no message"} at $nodeCase"

    /**
     * Build a [PlanNode] embedded as an expression-level subquery (see [SubqueryExpression]) into
     * a standalone [RelNode], sharing [builder]'s cluster. Pushes the subtree onto the builder and
     * pops it with [RelBuilder.build], so the outer builder stack is left exactly as it was found —
     * the subquery becomes a detached rel suitable for `RexSubQuery.scalar/exists/in`.
     *
     * Cluster sharing is mandatory: a `RexSubQuery`'s `rel` must live in the same
     * [org.apache.calcite.plan.RelOptCluster] as the outer expression it sits in, so we reuse the
     * caller's builder rather than spinning up a fresh one.
     */
    internal fun decodeSubrel(
        builder: RelBuilder,
        plan: PlanNode,
        catalog: FunctionCatalog,
    ): RelNode {
        pushUnordered(builder, plan, catalog)
        return builder.build()
    }

    /** Decode one node onto [builder]; a failure below is named by the innermost node (see [DecodeException]). */
    private fun push(
        builder: RelBuilder,
        plan: PlanNode,
        catalog: FunctionCatalog,
    ) {
        try {
            pushNode(builder, plan, catalog)
        } catch (ex: DecodeException) {
            throw ex
        } catch (ex: Exception) {
            throw DecodeException(plan.nodeCase, ex)
        } catch (ex: AssertionError) {
            // A Calcite engine assertion (e.g. a Filter whose decoded condition breaks an invariant) — named like any.
            throw DecodeException(plan.nodeCase, ex)
        }
    }

    /**
     * The input of a node that does not hand its order on. A limit node without a limit and with no offset above 0 (the
     * first page by name, an empty limit) leaves its order with nothing to do, and SQL Server takes no ORDER BY in a
     * derived table then. The parser drops such an order in a text with the numbers, so it goes here too. Below a
     * projection or a limit it stays: that can be the answer's own.
     */
    private fun pushUnordered(
        builder: RelBuilder,
        plan: PlanNode,
        catalog: FunctionCatalog,
    ) = push(builder, withoutIdleOrder(plan, false), catalog)

    /** [idle]: [plan] stands under a limit node that does nothing. */
    private fun withoutIdleOrder(
        plan: PlanNode,
        idle: Boolean,
    ): PlanNode =
        when (plan.nodeCase) {
            PlanNode.NodeCase.PROJECT -> {
                val input = withoutIdleOrder(plan.project.input, idle)
                if (input === plan.project.input) {
                    plan
                } else {
                    plan.toBuilder().setProject(plan.project.toBuilder().setInput(input)).build()
                }
            }
            PlanNode.NodeCase.LIMIT_OFFSET ->
                if (doesNothing(plan.limitOffset)) withoutIdleOrder(plan.limitOffset.input, true) else plan
            PlanNode.NodeCase.SORT -> if (idle) withoutIdleOrder(plan.sort.input, true) else plan
            else -> plan
        }

    private fun doesNothing(lo: LimitOffsetNode): Boolean =
        !lo.hasLimit() && !lo.hasLimitParameter() && !lo.hasOffsetParameter() && lo.offset <= 0

    private fun pushNode(
        builder: RelBuilder,
        plan: PlanNode,
        catalog: FunctionCatalog,
    ) {
        when (plan.nodeCase) {
            PlanNode.NodeCase.TABLE_SCAN ->
                pushTableScan(builder, plan.tableScan.table, plan.tableScan.outputColumnsList, plan.tableScan.hintsList)

            PlanNode.NodeCase.SCAN ->
                pushTableScan(builder, plan.scan.getObject(), plan.scan.outputColumnsList, plan.scan.hintsList)

            PlanNode.NodeCase.PROJECT -> pushProject(builder, plan.project, catalog)
            PlanNode.NodeCase.FILTER -> pushFilter(builder, plan.filter, catalog)
            PlanNode.NodeCase.JOIN -> pushJoin(builder, plan.join, catalog)
            PlanNode.NodeCase.AGGREGATE -> pushAggregate(builder, plan.aggregate, catalog)
            PlanNode.NodeCase.SORT -> pushSort(builder, plan.sort, catalog)
            PlanNode.NodeCase.LIMIT_OFFSET -> pushLimitOffset(builder, plan.limitOffset, catalog)
            PlanNode.NodeCase.VALUES -> pushValues(builder, plan.values)
            PlanNode.NodeCase.UNION -> pushUnion(builder, plan.union, catalog)
            // A StoreNode is a write root with no query-RelNode form; it is intercepted by the DML
            // unparse path (StoreDmlUnparser) before reaching the generic decoder. Its `input` is
            // decoded there, never inline here (that would break RelBuilder stack discipline).
            PlanNode.NodeCase.STORE, PlanNode.NodeCase.ROW_WRITES -> throw UnsupportedOperationException(
                "Write plans have no RelNode form; use their SQL DML unparser",
            )
            PlanNode.NodeCase.PROCEDURE_CALL -> throw UnsupportedOperationException(
                "A procedure call has no RelNode form; it passes the translator as it came",
            )
            else -> throw UnsupportedOperationException(
                "PlanNode case '${plan.nodeCase}' is not in the v1 wire format",
            )
        }
    }

    private fun pushTableScan(
        builder: RelBuilder,
        tableQname: org.tatrman.plan.v1.QualifiedName,
        outputColumns: List<ColumnRef>,
        hints: List<org.tatrman.plan.v1.TableHint> = emptyList(),
    ) {
        val parts =
            listOfNotNull(
                schemaCodeToToken(tableQname.schemaCode).takeUnless { it.isEmpty() },
                tableQname.namespace.takeUnless { it.isEmpty() },
                tableQname.name,
            )
        builder.scan(parts)

        // NX-A.S4 (calcite-ext, D9) — reattach T-SQL table hints as Calcite RelHints on the raw
        // scan, *before* the alias-projection wrap below, so the hint sits on the `TableScan` (the
        // only Hintable leaf) where RelToSqlConverter expects it. The stock
        // `RelToSqlConverter.visit(TableScan)` turns getHints() into a SqlTableRef the MSSQL dialect
        // renders as `WITH (NOLOCK)` (other dialects drop). Option-bearing hints (`INDEX(0)`) are
        // folded into the hint *name* because `RelToSqlConverter.toSqlHint` always routes through its
        // `kvOptions` branch, so list-options never reach unparse and would emit invalid `WITH
        // (INDEX)`. The structured name/options split stays intact on the proto wire (source of
        // truth); the decoded RelHint is terminal — unparsed, never re-encoded.
        if (hints.isNotEmpty()) {
            builder.hints(
                hints.map { h ->
                    val name = if (h.optionsList.isEmpty()) h.name else "${h.name}(${h.optionsList.joinToString(", ")})"
                    org.apache.calcite.rel.hint.RelHint
                        .builder(name)
                        .build()
                },
            )
        }

        // v1.x — alias-at-boundary. When MapToPhysical emitted a TableScan whose
        // output_columns carry aliases (name=DB column, alias=ER attribute), we need to
        // wrap the raw Calcite scan with a Project that aliases the columns. Downstream
        // operators (Filter, Project, …) reference columns by ER attribute name; those
        // references resolve to the alias-projected fields. Without this, RelBuilder.field
        // would throw "field [er_attr] not found" because the catalog exposes DB column names.
        //
        // Skip the wrap when no output_column declares an alias (v1.0 default path) — keeps
        // round-trips structurally stable and emitted SQL free of unnecessary subqueries.
        val needsAliasing = outputColumns.any { it.alias.isNotEmpty() && it.alias != it.name }
        if (needsAliasing) {
            val fields = outputColumns.map { builder.field(it.name) }
            val aliases = outputColumns.map { it.alias.ifEmpty { it.name } }
            builder.project(fields, aliases, true)
        }
    }

    private fun pushProject(
        builder: RelBuilder,
        project: ProjectNode,
        catalog: FunctionCatalog,
    ) {
        push(builder, project.input, catalog)
        val nodes = project.expressionsList.map { Expressions.decode(builder, it.expression, catalog) }
        val aliases =
            project.expressionsList.mapIndexed { i, expression ->
                expression.alias.ifEmpty { KeptCast.inferredName(nodes[i], builder.peek()) }
            }
        // `force = true` — preserve identity Projects. A `ProjectNode` in the wire form must
        // round-trip to a Calcite `Project`; without `force`, RelBuilder silently elides projects
        // whose nodes equal the input's row type, which breaks structure-preserving round-trips
        // (e.g. encode/decode/encode byte stability) and the two-half pipeline's byte-equality
        // contract between single-call target=DB and (target=ER → REL_NODE → target=DB).
        // LQ (L-10, L-11) — a logical-query boundary (a Project stamped `expanded_from`) is never merged: not
        // with the body's root Project below it, nor into the Project above it. RelBuilder merges adjacent
        // Projects; the option-off path never meets them adjacent (MAP_TO_PHYSICAL builds the boundary after
        // the decode), so a merge here would make the two physical plans differ. The stamp rides the decoded
        // Project as a hint; the encoder restores it. A Project straight above a boundary is otherwise built
        // like any — RelBuilder simplifies its expressions and infers its aliases, as it does over the entity
        // scan the option-off path meets there — only with merging off (`bloat < 0`).
        when {
            project.hasExpandedFrom() ->
                builder.push(
                    LogicalProject.create(
                        builder.build(),
                        listOf(ExpandedFromHint.of(project.expandedFrom)),
                        nodes,
                        aliases,
                    ),
                )
            isBoundary(project.input) -> {
                val noMerge = builder.transform { it.withBloat(-1) }.push(builder.build())
                noMerge.project(nodes, aliases, true)
                builder.push(noMerge.build())
            }
            else -> builder.project(nodes, aliases, true)
        }
    }

    /** LQ — a logical-query boundary: a Project stamped `expanded_from`. */
    private fun isBoundary(plan: PlanNode): Boolean =
        plan.nodeCase == PlanNode.NodeCase.PROJECT && plan.project.hasExpandedFrom()

    private fun pushFilter(
        builder: RelBuilder,
        filter: FilterNode,
        catalog: FunctionCatalog,
    ) {
        pushUnordered(builder, filter.input, catalog)
        val cond = Expressions.decode(builder, filter.condition, catalog)
        builder.filter(cond)
    }

    private fun pushJoin(
        builder: RelBuilder,
        join: JoinNode,
        catalog: FunctionCatalog,
    ) {
        pushUnordered(builder, join.left, catalog)
        pushUnordered(builder, join.right, catalog)
        val type =
            when (join.joinType) {
                JoinType.INNER -> JoinRelType.INNER
                JoinType.LEFT -> JoinRelType.LEFT
                JoinType.RIGHT -> JoinRelType.RIGHT
                JoinType.FULL -> JoinRelType.FULL
                // NX-A: existence tests — inverse of PlanNodeEncoder's SEMI/ANTI arms.
                JoinType.SEMI -> JoinRelType.SEMI
                JoinType.ANTI -> JoinRelType.ANTI
                else -> throw UnsupportedOperationException(
                    "Join type '${join.joinType}' is not in the v1 wire format",
                )
            }
        if (join.hasCondition()) {
            val cond = Expressions.decode(builder, join.condition, catalog)
            builder.join(type, cond)
        } else {
            builder.join(type, builder.literal(true))
            // ttr-server#232 — the mark of a bare join rides the decoded Join as a hint; the encoder restores it.
            if (join.conditionRequired && builder.peek() is Hintable) builder.hints(ConditionRequiredHint.of())
        }
    }

    private fun pushUnion(
        builder: RelBuilder,
        union: UnionNode,
        catalog: FunctionCatalog,
    ) {
        // Push each input in order, then collapse the top `n` stack entries into a
        // single set-op node (RelBuilder.union pops n rels and pushes the Union).
        union.inputsList.forEach { pushUnordered(builder, it, catalog) }
        val halves = List(union.inputsList.size) { builder.peek(union.inputsList.size - 1 - it) }
        val typed = EmptyBesideDecimal.typed(halves)
        if (typed !== halves) {
            repeat(halves.size) { builder.build() }
            typed.forEach { builder.push(it) }
        }
        builder.union(union.all, union.inputsList.size)
    }

    private fun pushAggregate(
        builder: RelBuilder,
        aggregate: AggregateNode,
        catalog: FunctionCatalog,
    ) {
        pushUnordered(builder, aggregate.input, catalog)
        // LQ (L-10, L-12) — over a logical-query boundary RelBuilder would (a) prune the stamped Project, or drop
        // it, when it is the Aggregate's direct input, and (b) drop an Aggregate whose keys it can prove unique
        // (or whose input it can prove single-row) through the expanded body, wherever the boundary sits below.
        // The option-off path meets an entity scan there, where neither happens, so this Aggregate is built with
        // (a) off for a direct boundary input and (b) off whenever a boundary is below.
        val directBoundary = isBoundary(aggregate.input)
        val boundaryBelow = JoinerPlanWalker.anyNode(aggregate.input, ::isBoundary)
        val b =
            if (boundaryBelow) {
                builder
                    .transform { it.withPruneInputOfAggregate(!directBoundary).withAggregateUnique(true) }
                    .push(builder.build())
            } else {
                builder
            }
        val groupKey = b.groupKey(aggregate.groupKeysList.map { Expressions.field(b, it) })
        val aggCalls = aggregate.aggregatesList.map { decodeAggCall(b, it) }
        b.aggregate(groupKey, aggCalls)
        if (boundaryBelow) builder.push(b.build())
    }

    private fun decodeAggCall(
        builder: RelBuilder,
        call: org.tatrman.plan.v1.AggregateCall,
    ): RelBuilder.AggCall {
        val fn: SqlAggFunction =
            when (call.function.lowercase()) {
                "count" -> org.apache.calcite.sql.`fun`.SqlStdOperatorTable.COUNT
                "sum" -> org.apache.calcite.sql.`fun`.SqlStdOperatorTable.SUM
                "min" -> org.apache.calcite.sql.`fun`.SqlStdOperatorTable.MIN
                "max" -> org.apache.calcite.sql.`fun`.SqlStdOperatorTable.MAX
                "avg" -> org.apache.calcite.sql.`fun`.SqlStdOperatorTable.AVG
                // TF-P1.S3 (contracts §5.4) — STRING_AGG; the MSSQL dialect renders the name back.
                "listagg" -> org.apache.calcite.sql.`fun`.SqlStdOperatorTable.LISTAGG
                else -> throw UnsupportedOperationException(
                    "Aggregate function '${call.function}' is not in the v1 wire format",
                )
            }
        val columns: List<RexNode> = call.argsList.map { Expressions.field(builder, it) }
        val args = if (call.hasSeparator()) columns + separatorArg(builder, call.separator.stringValue) else columns
        val unordered = builder.aggregateCall(fn, args)
        val agg =
            if (call.withinGroupCount >
                0
            ) {
                unordered.sort(call.withinGroupList.map { sortKeyToRex(builder, it) })
            } else {
                unordered
            }
        val withDistinct = if (call.distinct) agg.distinct() else agg
        return if (call.alias.isNotEmpty()) withDistinct.`as`(call.alias) else withDistinct
    }

    /**
     * TF-P1.S3 — the listagg separator operand. The encoder read it from the constant column Calcite
     * projects below the aggregate, and that column is still on the wire in the input `Project`: reuse it
     * rather than projecting a second copy (which `RelBuilder` would name `$f<n+1>`, so every round trip
     * renamed it).
     */
    private fun separatorArg(
        builder: RelBuilder,
        separator: String,
    ): RexNode {
        val input = builder.peek() as? org.apache.calcite.rel.core.Project
        val ordinal =
            input?.projects?.indexOfFirst {
                it is org.apache.calcite.rex.RexLiteral && it.getValueAs(String::class.java) == separator
            } ?: -1
        return if (ordinal >= 0) builder.field(ordinal) else builder.literal(separator)
    }

    private fun pushSort(
        builder: RelBuilder,
        sort: SortNode,
        catalog: FunctionCatalog,
    ) {
        pushUnordered(builder, sort.input, catalog)
        val sortNodes = sort.sortKeysList.map { sortKeyToRex(builder, it) }
        builder.sort(sortNodes)
    }

    private fun sortKeyToRex(
        builder: RelBuilder,
        key: SortKey,
    ): RexNode {
        val field = Expressions.field(builder, key.column)
        val descending = if (key.descending) builder.desc(field) else field
        return when {
            key.nullsFirst -> builder.nullsFirst(descending)
            else -> builder.nullsLast(descending)
        }
    }

    private fun pushLimitOffset(
        builder: RelBuilder,
        lo: LimitOffsetNode,
        catalog: FunctionCatalog,
    ) {
        push(builder, lo.input, catalog)
        val limit = if (lo.hasLimit()) lo.limit.toInt() else -1
        val offset = if (lo.hasOffset()) lo.offset.toInt() else 0
        // LQ (L-10) — RelBuilder pushes a pure limit through a Project into a Sort straight below it
        // (`sortLimit`); over a logical-query boundary that would move the limit inside the stacked entity's
        // body, which the option-off path (an entity scan there) never does. The same Sort, built directly.
        // Offset and fetch as `sortLimit` reads them; a bare `LIMIT 0` (→ empty) and a no-op limit take
        // RelBuilder's own path — neither merges.
        val byName = lo.hasLimitParameter() || lo.hasOffsetParameter()
        val offsetNode =
            when {
                lo.hasOffsetParameter() -> wholeNumber(builder, lo.offsetParameter)
                offset > 0 -> builder.literal(offset)
                else -> null
            }
        val fetchNode =
            when {
                lo.hasLimitParameter() -> wholeNumber(builder, lo.limitParameter)
                limit >= 0 -> builder.literal(limit)
                else -> null
            }
        val emptyOrNoOp = offsetNode == null && (limit == 0 || fetchNode == null)
        if (isBoundary(lo.input) && !emptyOrNoOp) {
            builder.push(LogicalSort.create(builder.build(), RelCollations.EMPTY, offsetNode, fetchNode))
            return
        }
        if (byName) builder.sortLimit(offsetNode, fetchNode, emptyList<RexNode>()) else builder.limit(offset, limit)
    }

    private fun wholeNumber(
        builder: RelBuilder,
        parameter: ParameterRef,
    ): RexNode =
        builder.rexBuilder.makeDynamicParam(
            builder.typeFactory.createSqlType(SqlTypeName.BIGINT),
            parameter.positionalIndex,
        )

    private fun pushValues(
        builder: RelBuilder,
        values: ValuesNode,
    ) {
        if (values.rowsCount == 0) {
            pushEmptyValues(builder, values)
            return
        }
        // RelBuilder.values takes a flat array of cells laid out row-major,
        // with the field names supplied separately.
        val fieldNames = values.outputColumnsList.map { it.name }.toTypedArray()
        val cells =
            values.rowsList
                .flatMap { row ->
                    row.cellsList.map { decodeLiteralValue(it) }
                }.toTypedArray()
        builder.values(fieldNames, *cells)
    }

    /**
     * ttr-core#148 — an empty relation: `RelBuilder.filter` folds a filter it proves always false
     * (`a = 'x' AND a = 'y'`) into a `Values` that keeps the row type and has no tuples, and
     * [PlanNodeEncoder] writes it as a `ValuesNode` with `output_columns` and no `rows`. The cell-array
     * overload of [RelBuilder.values] infers the row type from the cells and needs a positive multiple of
     * the field count, so zero cells threw "Value count must be a positive multiple of field count".
     * With no rows to infer from, the row type comes from `output_columns`: each tag maps to the type
     * the encoder took it from ([Expressions.sqlTypeNameFor]), nullable since no row says otherwise.
     * The operators above (a Project, an Aggregate) are rebuilt against this row type, and the unparser
     * casts each column's NULL to it, so the result keeps the plan's columns.
     */
    private fun pushEmptyValues(
        builder: RelBuilder,
        values: ValuesNode,
    ) {
        val typeFactory = builder.typeFactory
        val rowType =
            typeFactory
                .builder()
                .apply {
                    values.outputColumnsList.forEach { column ->
                        add(column.name, Expressions.sqlTypeNameFor(column.type)).nullable(true)
                    }
                }.build()
        builder.values(rowType)
    }

    private fun decodeLiteralValue(lit: org.tatrman.plan.v1.Literal): Any? =
        when {
            lit.isNull -> null
            lit.valueCase == org.tatrman.plan.v1.Literal.ValueCase.STRING_VALUE -> lit.stringValue
            lit.valueCase == org.tatrman.plan.v1.Literal.ValueCase.INT_VALUE -> lit.intValue
            lit.valueCase == org.tatrman.plan.v1.Literal.ValueCase.FLOAT_VALUE -> lit.floatValue
            lit.valueCase == org.tatrman.plan.v1.Literal.ValueCase.BOOL_VALUE -> lit.boolValue
            lit.valueCase == org.tatrman.plan.v1.Literal.ValueCase.DATETIME_VALUE -> lit.datetimeValue
            else -> null
        }

    /** Public hook listing the PlanNode cases this decoder handles. */
    fun supportedNodeCases(): Set<PlanNode.NodeCase> =
        setOf(
            PlanNode.NodeCase.TABLE_SCAN,
            PlanNode.NodeCase.SCAN,
            PlanNode.NodeCase.PROJECT,
            PlanNode.NodeCase.FILTER,
            PlanNode.NodeCase.JOIN,
            PlanNode.NodeCase.AGGREGATE,
            PlanNode.NodeCase.SORT,
            PlanNode.NodeCase.LIMIT_OFFSET,
            PlanNode.NodeCase.VALUES,
        )
}
