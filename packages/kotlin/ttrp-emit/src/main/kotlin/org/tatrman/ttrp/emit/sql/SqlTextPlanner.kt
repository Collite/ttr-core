// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.plan.v1.ColumnRef as PbColumnRef
import org.tatrman.plan.v1.Expression as PbExpression
import org.tatrman.plan.v1.FunctionCall as PbFunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.core.DisplayTypes
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.resolve.DisplaySchema
import org.tatrman.ttrp.resolve.columns
import org.tatrman.ttrp.rules.PaddedText

/**
 * One `sql-text` island output (AG-P0): a single self-contained SELECT in the engine's dialect.
 * [params] are the runtime params it binds, as `:name` placeholders in [sql] (order of first use).
 */
data class SqlTextOutput(
    val port: String,
    val sql: String,
    val columns: List<EmitColumn>,
    val params: List<String>,
)

/**
 * Plans a `sql-text` island output (AG-P0, contracts AG C-12) as **one statement**: the output's
 * whole dependency cone — the container's own nodes, the model tables it loads, and every
 * same-engine container it reads, transitively — is built into ONE `plan.v1` tree and unparsed once
 * by the translator. No CTE stitching and no session temp tables: a host can hand each output to a
 * plan-based SQL door (parse → validate → execute) on its own, the way it runs any other query.
 *
 *  - a model-object Load scans its physical table (`[dbo].[T]`) and renames physical → logical
 *    columns, so the program's names hold downstream; a Load bound to an **inline** source (a db
 *    `query`/`view`, e.g. a YAML `source: {table, where}` entity's `__filter` query) scans a
 *    placeholder table that is substituted by its SQL text as a derived table after unparse;
 *  - a runtime param lowers to a `?` the translator reports by name, rendered back as `:name`.
 *
 * Shared sub-cones are re-inlined per consumer (a nested statement has no names to share them by);
 * that is the price of self-containment, and the right one for a door that validates statements.
 */
class SqlTextPlanner(
    private val graph: TtrpGraph,
    private val world: BoundWorld,
    private val dialect: SqlDialect,
    /** The program's runtime params (name → positional index + surface tag). */
    private val params: Map<String, PlanParam>,
    /** AU-core-P2: a recipe's decomposed `"""sql` fragments emit from their members ([SqlGraphEmitter]). */
    private val fragmentsAsMembers: Boolean = false,
    /**
     * AU-core-P2: the tier the statement names its sources in. [SqlTier.DB] (the AG-P0 rule) scans physical tables
     * and renames to the logical names; [SqlTier.ER] names each entity and its attributes — SQL over E-R, which the
     * door translates (a recipe's statements: the door owns the binding, the row rules and the engine).
     */
    private val tier: SqlTier = SqlTier.DB,
    /**
     * AU-core-P2: an output never carries a synthesized `_ttrp_` column (reserved, RJ-103) — the recipe lowering's
     * helper columns (a calendar count, a latest marker) are projected away at the statement's end.
     */
    private val dropSynthesized: Boolean = false,
    /** AU-core-P2: a text = integer equality compares the integer as text ([SqlGraphEmitter]'s `textKeys`). */
    private val textKeys: Boolean = false,
    /** S2.5: cut at storage boundaries; ordinary programs and DB-tier oracles keep their old plan. */
    private val cutStorage: Boolean = false,
    private val partDialect: SqlDialect? = null,
    /** Shared by the outputs of one compilation; source storage, dialect and inline definitions are fixed. */
    private val partCache: MutableMap<Pair<String, PlanNode>, org.tatrman.ttrp.emit.recipe.RecipePart> = HashMap(),
    private val materialized: Map<org.tatrman.ttrp.graph.model.PortRef, Pair<String, List<EmitColumn>>> = emptyMap(),
    private val omitReason: Boolean = false,
    /** The engine that runs the statement, where a server makes the text for it of one in [dialect]. */
    private val runsOn: SqlDialect = dialect,
) {
    private data class Built(
        val plan: PlanNode,
        val columns: List<EmitColumn>,
        val storages: Set<String> = emptySet(),
        val combined: Boolean = false,
        val node: Node? = null,
        val inputs: List<Built> = emptyList(),
        val joinKeep: Set<String> = emptySet(),
    )

    val parts = linkedMapOf<String, org.tatrman.ttrp.emit.recipe.RecipePart>()
    var storage: String? = null
        private set

    private val tables = LinkedHashMap<Pair<String, String>, LinkedHashMap<String, String>>()
    private val inlineSql = LinkedHashMap<String, String>()

    /**
     * The statement for [container]'s OUT [port]. With a [projection] (an action display's row schema, grammar
     * 0.14) the statement's columns are exactly the schema's, in schema order, each CAST to the schema column's type
     * ([DisplayTypes.sqlText]) — a column the port carries as `CAST("c" AS …)`, an absent `optional` one as
     * `CAST(NULL AS …)` — so every source of one display returns the same row type; an absent required one is an
     * emit error (the frontend reports it first as TTRP-DSP-001). Columns the schema does not name are dropped
     * (TTRP-DSP-003). The output's columns report the schema's own type spelling.
     */
    fun emit(
        container: Container,
        port: String,
        projection: DisplaySchema? = null,
    ): SqlTextOutput {
        val built = build(container, port, projection)
        storage = built.storages.singleOrNull()
        val target =
            when {
                built.combined -> SqlDialect.DUCKDB
                cutStorage && storage != null && partDialect == null -> storageDialect(requireNotNull(storage))
                else -> dialect
            }
        return render(built, port, target, container.label)
    }

    private fun render(
        built: Built,
        port: String,
        target: SqlDialect,
        label: String,
    ): SqlTextOutput {
        val model = modelTables()
        val facade = TranslatorFacade(IslandModelHandle(model), target)
        val (raw, order) = facade.unparseNamed(built.plan, params.mapValues { it.value.typeTag }, label)
        val named = SqlTextRender.namePlaceholders(raw, order)
        // DuckDB's rendering names a table without its schema.
        val others = tables.keys.filter { it.first != INLINE_NS }.map { it.second }
        val inlined = SqlTextRender.inlineSources(named, INLINE_NS, inlineSql, bare = inlineSql.keys - others.toSet())
        // The door dialect (F-AG-17): the host's SQL door parses the statement back with default quoting
        // and resolves DB-tier tables unqualified — so tables lose the schema, identifiers use "…".
        val sql =
            SqlTextRender.doubleQuoted(
                SqlTextRender.unqualify(SqlTextRender.unqualify(inlined, TABLE_NS), ENTITY_NS),
            )
        return SqlTextOutput(port, sql.trim(), built.columns, order.distinct())
    }

    /** The plan.v1 tree of [container]'s OUT [port] and the tables it scans — what [emit] unparses (a test's view). */
    fun planOf(
        container: Container,
        port: String,
    ): Pair<PlanNode, List<ModelTable>> {
        val built = build(container, port, null)
        return built.plan to modelTables()
    }

    private fun build(
        container: Container,
        port: String,
        projection: DisplaySchema?,
    ): Built {
        parts.clear()
        tables.clear()
        inlineSql.clear()
        val full = output(container, port, HashMap())
        val cut = if (cutStorage) cut(pushPredicates(full), container.label) else full
        val portPlan = cut.let { if (dropSynthesized || omitReason) withoutSynthesized(it) else it }
        return projection?.let { project(portPlan, it, container, port) } ?: portPlan
    }

    /** [built] without its `_ttrp_` columns (unchanged when it has none). */
    private fun withoutSynthesized(built: Built): Built {
        val kept =
            built.columns.filterNot {
                it.name.startsWith(SYNTHESIZED_PREFIX) ||
                    (omitReason && it.name == "verdict_reason")
            }
        if (kept.size == built.columns.size) return built
        val project = ProjectNode.newBuilder().setInput(built.plan)
        kept.forEach { c ->
            project.addExpressions(
                NamedExpression
                    .newBuilder()
                    .setExpression(PbExpression.newBuilder().setColumnRef(PbColumnRef.newBuilder().setName(c.name)))
                    .setAlias(c.name),
            )
        }
        return built.copy(plan = PlanNode.newBuilder().setProject(project).build(), columns = kept)
    }

    private fun modelTables(): List<ModelTable> =
        tables.map { (key, cols) ->
            ModelTable(
                qname =
                    QualifiedName
                        .newBuilder()
                        .setSchemaCode(SchemaCode.DB)
                        .setNamespace(key.first)
                        .setName(key.second)
                        .build(),
                columns = cols.map { (n, t) -> ModelColumn(n, TypeMapping.surfaceType(t)) },
            )
        }

    /** [built] projected to an action display's [schema] columns, in schema order, each cast (see [emit]). */
    private fun project(
        built: Built,
        schema: DisplaySchema,
        container: Container,
        port: String,
    ): Built {
        val byName = built.columns.associateBy { it.name }
        val project = ProjectNode.newBuilder().setInput(built.plan)
        val columns =
            schema.columns.map { c ->
                val operand =
                    when {
                        c.name in byName ->
                            PbExpression.newBuilder().setColumnRef(PbColumnRef.newBuilder().setName(c.name)).build()
                        c.optional -> PbExpression.newBuilder().setLiteral(Literal.newBuilder().setIsNull(true)).build()
                        else ->
                            throw TtrpEmitException(
                                EmitDiagnosticId.UNSUPPORTED_NODE,
                                detail =
                                    "island '${container.label}' OUT port '$port' feeds action display schema " +
                                        "`${schema.qualifiedName}` but has no column `${c.name}` (TTRP-DSP-001)",
                                island = container.label,
                            )
                    }
                val cast =
                    PbExpression
                        .newBuilder()
                        .setFunction(PbFunctionCall.newBuilder().setOperation("cast").addOperands(operand))
                        .setResultType(DisplayTypes.sqlText(DisplayTypes.of(c)))
                        .build()
                project.addExpressions(NamedExpression.newBuilder().setExpression(cast).setAlias(c.name))
                EmitColumn(c.name, c.spelling)
            }
        return built.copy(plan = PlanNode.newBuilder().setProject(project).build(), columns = columns)
    }

    /** The plan of [container]'s OUT [port] — its node chain over model scans and upstream outputs. */
    private fun output(
        container: Container,
        port: String,
        memo: HashMap<Pair<String, String>, Built>,
    ): Built =
        memo.getOrPut(container.id to port) {
            if (!fragmentsAsMembers || container.memberIds.isEmpty()) {
                container.databaseText(ofRecipe = fragmentsAsMembers)?.let {
                    return@getOrPut fragmentSource(container, port, it.statement)
                }
            }
            val chain =
                SqlGraphEmitter(
                    graph,
                    world,
                    sqlText = true,
                    fragmentsAsMembers = fragmentsAsMembers,
                    textKeys = textKeys,
                    materializedColumns = materialized.mapValues { it.value.second },
                    parameters = params.mapValues { it.value.typeTag },
                ).plansByOutput(container)[port]
                    ?: throw TtrpEmitException(
                        EmitDiagnosticId.UNSUPPORTED_NODE,
                        detail = "island '${container.label}' has no emittable OUT port '$port'",
                        island = container.label,
                    )
            if (chain.isEmpty()) {
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail =
                        "`${container.label}.$port` is an input that goes out as it came, and the statement of an " +
                            "output needs a step",
                    island = container.label,
                    location = container.location,
                )
            }
            val built = HashMap<String, Built>()
            for (en in chain) {
                val original = en.inputs.map { input(it, built, memo, container) }
                val storages = original.flatMap { it.storages }.toSet()
                val ins = original
                val rows = ins.map { it.columns }
                val engine = engineOf(storages)
                val rounded = EngineRounding(engine, params, rows).of(en.node)
                val columns = ParameterFloats(engine, params).mark(rounded, rows, en.outputColumns, en.joinKeep)
                val body =
                    PlanNodeBuilder(params = params, existenceAsJoin = true).body(
                        rounded,
                        ins.map { it.plan },
                        ins.map { i ->
                            i.columns.map { it.name }
                        },
                        en.joinKeep,
                    )
                built[en.node.id] =
                    Built(body, columns, storages, node = en.node, inputs = ins, joinKeep = en.joinKeep)
            }
            built.getValue(chain.last().node.id)
        }

    private fun input(
        input: EmitInput,
        built: Map<String, Built>,
        memo: HashMap<Pair<String, String>, Built>,
        container: Container,
    ): Built =
        when (input) {
            is EmitInput.Cte -> built.getValue(input.producerNodeId)
            is EmitInput.Model -> modelScan(input)
            is EmitInput.Upstream -> {
                val ref =
                    org.tatrman.ttrp.graph.model
                        .PortRef(input.containerId, input.port)
                materialized[ref]?.let { (name, columns) ->
                    val registered = tables.getOrPut(TABLE_NS to name) { LinkedHashMap() }
                    columns.forEach { registered[it.name] = it.type }
                    Built(scan(TABLE_NS, name, columns.map { it.name }), columns)
                } ?: output(graph.containers.getValue(input.containerId), input.port, memo)
            }
            is EmitInput.BaseTable ->
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail =
                        "island '${container.label}' reads '${input.name}', which is not a model object — " +
                            "a sql-text island reads only model tables/entities and other islands' outputs",
                    island = container.label,
                )
        }

    /**
     * A model Load: scan the physical relation, then rename physical → logical columns. In [SqlTier.ER], and for an
     * entity the world's automation storage holds ([org.tatrman.ttrp.resolve.LoadSource.unbound]), the scan names
     * the entity itself with its logical columns — no rename.
     */
    private fun modelScan(m: EmitInput.Model): Built {
        val src = m.source
        val storage = src.storage?.let { setOf(it) }.orEmpty()
        if (tier == SqlTier.ER || src.unbound) {
            val name = if (tier == SqlTier.ER) src.objectQname.substringAfterLast('.') else src.name
            val registered = tables.getOrPut(ENTITY_NS to name) { LinkedHashMap() }
            src.columns.forEach { registered.putIfAbsent(it.name, it.type) }
            return Built(scan(ENTITY_NS, name, src.columns.map { it.name }.distinct()), m.columns, storage)
        }
        val inline = src.sql
        val ns = if (inline != null) INLINE_NS else TABLE_NS
        if (inline != null) inlineSql[src.name] = inline
        val physical = src.columns.map { it.physical to it.type }.distinctBy { it.first }
        val registered = tables.getOrPut(ns to src.name) { LinkedHashMap() }
        physical.forEach { (n, t) -> registered.putIfAbsent(n, t) }
        val scan = scan(ns, src.name, physical.map { it.first })
        val project = ProjectNode.newBuilder().setInput(scan)
        src.columns.forEach { c ->
            project.addExpressions(
                NamedExpression
                    .newBuilder()
                    .setExpression(PbExpression.newBuilder().setColumnRef(PbColumnRef.newBuilder().setName(c.physical)))
                    .setAlias(c.name),
            )
        }
        return Built(PlanNode.newBuilder().setProject(project).build(), m.columns, storage)
    }

    internal fun storageEngine(storage: String): String =
        world.storages.singleOrNull { it.qname.name == storage }?.via ?: throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail = "storage `$storage` needs a via engine",
        )

    /** Rebuild a relational node after rewriting its inputs, preserving its declared output shape. */
    private fun rebuild(
        source: Built,
        inputs: List<Built>,
        node: Node = requireNotNull(source.node),
    ): Built {
        val storages = inputs.flatMap { it.storages }.toSet()
        val plan =
            PlanNodeBuilder(params = params, existenceAsJoin = true).body(
                EngineRounding(engineOf(storages), params, inputs.map { it.columns }).of(node),
                inputs.map { it.plan },
                inputs.map { it.columns.map { c -> c.name } },
                source.joinKeep,
            )
        return source.copy(
            plan = plan,
            inputs = inputs,
            node = node,
            storages = storages,
            combined = inputs.any { it.combined },
        )
    }

    private fun conjuncts(e: Expression): List<Expression> =
        if (e is FunctionCall && e.function == CatalogId.AND) e.args.flatMap { conjuncts(it) } else listOf(e)

    private fun refs(e: Expression): List<ColumnRef> = NodeExpressions.walk(e).filterIsInstance<ColumnRef>()

    /** Push filters before cutting: shared parts then contain the maximal safe source sub-plan. */
    private fun pushPredicates(source: Built): Built {
        if (source.node == null) return source
        var current = rebuild(source, source.inputs.map { pushPredicates(it) })
        val node = current.node
        if (node is Join && node.on != null && current.storages.size > 1) {
            val inputs = current.inputs.toMutableList()
            for (predicate in conjuncts(requireNotNull(node.on))) {
                val columns = refs(predicate)
                val side =
                    columns
                        .map { r ->
                            when (r.port) {
                                "left" -> 0
                                "right" -> 1
                                else ->
                                    inputs.indices.singleOrNull { i ->
                                        inputs[i].columns.any { it.name == r.column }
                                    }
                            }
                        }.distinct()
                        .singleOrNull()
                val safe =
                    when (node.type) {
                        JoinType.INNER, JoinType.CROSS, JoinType.SEMI -> side != null
                        JoinType.LEFT, JoinType.ANTI -> side == 1
                        JoinType.RIGHT -> side == 0
                        else -> false
                    }
                if (columns.isNotEmpty() && side != null && safe) {
                    val local = NodeExpressions.rewrite(predicate) { e -> (e as? ColumnRef)?.copy(port = null) }
                    inputs[side] = pushFilter(inputs[side], local)
                }
            }
            // Keep the original ON shape for key deduplication. Redundant pushed conjuncts are harmless.
            current = rebuild(current, inputs)
        }
        if (node is Filter && node.predicate != null && current.storages.size > 1) {
            var input = current.inputs.single()
            for (predicate in conjuncts(requireNotNull(node.predicate))) input = pushFilter(input, predicate)
            return input
        }
        return current
    }

    private fun pushFilter(
        source: Built,
        predicate: Expression,
    ): Built {
        val node = source.node
        if (source.storages.size > 1 && node is Project) {
            val mapping =
                node.columns
                    .mapIndexedNotNull { i, e ->
                        (e as? ColumnRef)?.let { (node.aliasOf(i) ?: it.column) to it }
                    }.toMap()
            val columns = refs(predicate)
            if (columns.all {
                    it.column in mapping ||
                        (
                            node.passthrough &&
                                source.inputs
                                    .single()
                                    .columns
                                    .any { c -> c.name == it.column } &&
                                node.columns.indices.none { i -> node.aliasOf(i) == it.column }
                        )
                }
            ) {
                val local =
                    NodeExpressions.rewrite(predicate) { e ->
                        (e as? ColumnRef)?.let { mapping[it.column]?.copy(location = it.location) }
                    }
                return rebuild(source, listOf(pushFilter(source.inputs.single(), local)))
            }
        }
        if (source.storages.size > 1 && node is Filter) {
            return rebuild(source, listOf(pushFilter(source.inputs.single(), predicate)))
        }
        if (source.storages.size > 1 && node is Join && source.inputs.size == 2) {
            val left = source.inputs[0].columns.map { it.name }
            val right = source.inputs[1].columns.map { it.name }
            val keys = node.on?.let { JoinDedup.rightEquiKeys(it) }.orEmpty()
            val survivors = JoinDedup.survivors(left, right, keys, source.joinKeep)
            val mapping =
                survivors.associate { (ordinal, name) ->
                    name to (if (ordinal < left.size) 0 to left[ordinal] else 1 to right[ordinal - left.size])
                }
            val columns = refs(predicate)
            val side = columns.map { mapping[it.column]?.first }.distinct().singleOrNull()
            val safe =
                when (node.type) {
                    JoinType.INNER, JoinType.CROSS -> side != null
                    JoinType.LEFT, JoinType.SEMI, JoinType.ANTI -> side == 0
                    JoinType.RIGHT -> side == 1
                    else -> false
                }
            if (columns.isNotEmpty() && side != null && safe) {
                val local =
                    NodeExpressions.rewrite(predicate) { e ->
                        (e as? ColumnRef)?.let {
                            mapping[it.column]?.let { (_, name) ->
                                it.copy(column = name, port = null)
                            }
                        }
                    }
                val inputs = source.inputs.toMutableList()
                inputs[side] = pushFilter(inputs[side], local)
                return rebuild(source, inputs)
            }
        }
        val filter = Filter("part-filter", "part-filter", predicate.location, predicate)
        val plan =
            PlanNodeBuilder(params = params).body(
                EngineRounding(engineOf(source.storages), params, listOf(source.columns)).of(filter),
                listOf(source.plan),
                listOf(source.columns.map { it.name }),
            )
        return Built(plan, source.columns, source.storages, node = filter, inputs = listOf(source))
    }

    private fun cut(
        source: Built,
        label: String,
    ): Built {
        if (source.storages.size <= 1) return source
        // This node is computed by the service, over texts that have lost the blanks at their end.
        val computed = source.node?.let(NodeExpressions::of).orEmpty()
        computed.firstNotNullOfOrNull(NodeExpressions::paddedText)?.let { (text, at) ->
            throw TtrpEmitException(EmitDiagnosticId.PADDED_TEXT, PaddedText.said(text), island = label, location = at)
        }
        val inputs =
            source.inputs.map { input ->
                when {
                    input.storages.size == 1 -> part(input, label)
                    input.storages.isEmpty() -> throw TtrpEmitException(
                        EmitDiagnosticId.UNSUPPORTED_NODE,
                        detail = "cross-storage input has no storage",
                        island = label,
                        location = source.node?.location,
                    )
                    else -> cut(input, label)
                }
            }
        return rebuild(source, inputs).copy(combined = true)
    }

    /** The engine that computes a node over [storages]: the storage's own, and DuckDB where several meet. */
    private fun engineOf(storages: Set<String>): SqlDialect =
        when {
            !cutStorage -> runsOn
            storages.size > 1 -> SqlDialect.DUCKDB
            else -> partDialect ?: storages.singleOrNull()?.let { storageDialect(it) } ?: dialect
        }

    private fun storageDialect(storage: String): SqlDialect {
        val engine = storageEngine(storage)
        val resolved =
            world.engines[engine]?.engine ?: throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail = "storage `$storage` has no bound engine `$engine`",
            )
        return DialectRegistry.forEngine(resolved.type ?: "postgres", resolved.version)
    }

    /** Replace a maximal single-storage input with its content-addressed table in the combine. */
    private fun part(
        source: Built,
        label: String,
    ): Built {
        val storage = source.storages.single()
        val engine = storageEngine(storage)
        val part =
            partCache.getOrPut(storage to source.plan) {
                val target = storageDialect(storage)
                val rendered = render(source, "", partDialect ?: target, label)
                // A named projection fixes the part's shape even when Calcite collapses the inner scan to SELECT *.
                val names = source.columns.joinToString(", ") { "\"" + it.name.replace("\"", "\"\"") + "\"" }
                val statement =
                    rendered.copy(
                        sql = "SELECT $names\nFROM (\n${rendered.sql.prependIndent("  ")}\n) AS \"_ttrp_part\"",
                    )
                org.tatrman.ttrp.emit.recipe.RecipePart.of(
                    storage,
                    engine,
                    statement.sql,
                    source.columns.map { EmitColumn(it.name, it.type) },
                    statement.params,
                )
            }
        val name = part.name
        val prior = parts.putIfAbsent(name, part)
        require(prior == null || prior == part) { "part hash collision: $name: $prior versus $part" }
        val registered = tables.getOrPut(TABLE_NS to name) { LinkedHashMap() }
        source.columns.forEach { registered[it.name] = it.type }
        return Built(scan(TABLE_NS, name, source.columns.map { it.name }), source.columns, source.storages, true)
    }

    /** An opaque `"""sql` fragment producer: its verbatim text as an inline source, typed by the world schema. */
    private fun fragmentSource(
        container: Container,
        port: String,
        text: String,
    ): Built {
        if (cutStorage) {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail = "fragment `${container.label}` has no resolved storage; decompose its source reads",
                island = container.label,
                location = container.location,
            )
        }
        val name = "${container.label}__$port"
        val cols =
            world.world.storages
                .flatMap { it.schemas }
                .firstOrNull { it.qname.name.substringAfterLast('.') == port }
                ?.columns
                ?.map { EmitColumn(it.key, it.value) }
                ?: throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail =
                        "fragment island '${container.label}' feeds '$port' but no schema '$port' " +
                            "is declared in the world",
                    island = container.label,
                )
        inlineSql[name] = text
        val registered = tables.getOrPut(INLINE_NS to name) { LinkedHashMap() }
        cols.forEach { registered.putIfAbsent(it.name, it.type) }
        return Built(scan(INLINE_NS, name, cols.map { it.name }), cols)
    }

    private fun scan(
        ns: String,
        name: String,
        columns: List<String>,
    ): PlanNode {
        val scan =
            TableScanNode
                .newBuilder()
                .setTable(
                    QualifiedName
                        .newBuilder()
                        .setSchemaCode(SchemaCode.DB)
                        .setNamespace(ns)
                        .setName(name),
                )
        columns.forEach { scan.addOutputColumns(PbColumnRef.newBuilder().setName(it)) }
        return PlanNode.newBuilder().setTableScan(scan).build()
    }

    companion object {
        /** Namespace of the placeholder tables that stand for inline (query/view/fragment) sources. */
        const val INLINE_NS = "_ttrp_inline"

        /** Namespace physical tables register under for the translator; removed from the text (unqualified). */
        const val TABLE_NS = "_ttrp_table"

        /** Namespace an entity read by its own name registers under ([SqlTier.ER], an unbound entity); unqualified. */
        const val ENTITY_NS = "_ttrp_entity"

        /** The reserved prefix of a synthesized column (RJ-103). */
        const val SYNTHESIZED_PREFIX = "_ttrp_"
    }
}

/** The tier a `sql-text` statement names its sources in (AU-core-P2): physical tables, or E-R entities. */
enum class SqlTier { DB, ER }

/** Text post-processing of an unparsed `sql-text` statement (pure; unit-tested on its own). */
object SqlTextRender {
    /**
     * Rename the translator's positional `?` placeholders to `:name`, in appearance order ([names] has
     * one entry per `?`). Skips `'…'` string literals, `[…]` and `"…"` quoted identifiers.
     */
    fun namePlaceholders(
        sql: String,
        names: List<String>,
    ): String {
        if (names.isEmpty()) return sql
        val out = StringBuilder()
        var i = 0
        var n = 0
        while (i < sql.length) {
            val c = sql[i]
            when (c) {
                '\'', '[', '"' -> {
                    val close = if (c == '[') ']' else c
                    var j = i + 1
                    while (j < sql.length) {
                        if (sql[j] == close) {
                            if (j + 1 < sql.length && sql[j + 1] == close) {
                                j += 2
                                continue
                            }
                            break
                        }
                        j++
                    }
                    out.append(sql, i, minOf(j + 1, sql.length))
                    i = j + 1
                }
                '?' -> {
                    val name =
                        names.getOrNull(n++)
                            ?: throw TtrpEmitException(
                                EmitDiagnosticId.UNSUPPORTED_NODE,
                                detail = "more `?` placeholders than reported parameters (${names.size})",
                            )
                    out.append(':').append(name)
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** Drop the `[<ns>].` qualifier from every table reference in [ns] (the door resolves tables unqualified). */
    fun unqualify(
        sql: String,
        ns: String,
    ): String = sql.replace("[$ns].", "")

    /**
     * `[ident]` → `"ident"` outside string literals (a `"` inside becomes `""`; `]]` becomes `]`). Both
     * SQL Server (QUOTED_IDENTIFIER ON) and the host door's parser read double-quoted identifiers; the
     * door's parser does not read brackets.
     */
    fun doubleQuoted(sql: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when (c) {
                '\'' -> {
                    var j = i + 1
                    while (j < sql.length) {
                        if (sql[j] == '\'') {
                            if (j + 1 < sql.length && sql[j + 1] == '\'') {
                                j += 2
                                continue
                            }
                            break
                        }
                        j++
                    }
                    out.append(sql, i, minOf(j + 1, sql.length))
                    i = j + 1
                }
                '[' -> {
                    val name = StringBuilder()
                    var j = i + 1
                    while (j < sql.length) {
                        if (sql[j] == ']') {
                            if (j + 1 < sql.length && sql[j + 1] == ']') {
                                name.append(']')
                                j += 2
                                continue
                            }
                            break
                        }
                        name.append(sql[j])
                        j++
                    }
                    out.append('"').append(name.toString().replace("\"", "\"\"")).append('"')
                    i = j + 1
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * Substitute each inline-source placeholder table `[<ns>].[<name>]` (with or without a following
     * `AS [alias]`) by its SQL text as a derived table — `(<sql>) AS [alias-or-name]`. A name of [bare] is also
     * substituted where it stands in double quotes without its schema, after `FROM` or `JOIN`.
     */
    fun inlineSources(
        sql: String,
        ns: String,
        sources: Map<String, String>,
        bare: Set<String> = emptySet(),
    ): String {
        var out = sql
        for ((name, text) in sources) {
            val ref = Regex("\\[" + Regex.escape(ns) + "]\\.\\[" + Regex.escape(name) + "](\\s+AS\\s+(\\[[^\\]]+]))?")
            val derived = "(\n" + text.trim().prependIndent("    ") + "\n) AS "
            out = ref.replace(out) { m -> derived + (m.groups[2]?.value ?: "[$name]") }
            if (name !in bare) continue
            val quoted = Regex("\\b(FROM|JOIN)(\\s+)\"" + Regex.escape(name) + "\"(\\s+AS\\s+(\"[^\"]+\"))?")
            out =
                quoted.replace(out) { m ->
                    m.groupValues[1] + m.groupValues[2] + derived + (m.groups[4]?.value ?: "\"$name\"")
                }
        }
        return out
    }
}
