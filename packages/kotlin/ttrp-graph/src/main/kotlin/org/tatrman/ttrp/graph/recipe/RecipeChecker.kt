// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AutomationAction
import org.tatrman.ttr.metadata.model.AutomationApproval
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.metadata.model.AutomationRole
import org.tatrman.ttr.metadata.model.AutomationService
import org.tatrman.ttr.metadata.model.Relation
import org.tatrman.ttr.metadata.model.World
import org.tatrman.ttr.semantics.RemovedConstructs
import org.tatrman.ttr.semantics.RemovedConstructs.Cut
import org.tatrman.ttrp.ast.ActionsBlock
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.PackageDecl
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.WiringValue
import org.tatrman.ttr.parser.loader.TtrLoader
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.build.GraphBuilder
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Except
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Intersect
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortKind
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.RecipeGraph
import org.tatrman.ttrp.graph.model.Switch
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.model.Union
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ImportScope
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.resolve.TtrpChecker
import org.tatrman.ttrp.resolve.ActionResolution
import org.tatrman.ttrp.resolve.TargetResolution
import org.tatrman.ttrp.rules.RuleType

/**
 * The recipe checker (AU-core-P1; AU contracts §4): a pass over the built graph and the resolved model, run after
 * `StructureValidator`. It checks:
 * - the role shape and wiring (REC-000);
 * - the candidates (REC-004 / 005);
 * - key lineage and the mode verdict (REC-010…012);
 * - parameters (REC-020 / 021);
 * - time typing ([RecipeTime], REC-050);
 * - the orchestration constructs the grammar cut removed (D-142, TTRP-CUT-001…016): every one in the model the
 *   recipe is checked against (the whole model, as the 0.22 metadata load refuses it), once per recipe check.
 *
 * The document-level shape (one recipe, DML, the decision body) is checked at parse time (`TtrpChecks`): a DML
 * island's TTRP-SQL-001 stops the compile before this pass would run.
 */
class RecipeChecker(
    private val report: TtrpChecker.Report,
    private val build: GraphBuilder.BuildResult,
    private val fileName: String,
) {
    data class Result(
        val model: RecipeModel?,
        val diagnostics: List<TtrpDiagnostic>,
    )

    private val diags = mutableListOf<TtrpDiagnostic>()
    private val model: ModelIndex? = report.modelIndex
    private val graph: TtrpGraph = build.graph
    private val imports: List<ImportScope> = report.imports
    private val actionScope = report.automationScope

    fun check(): Result {
        val rg = build.recipe ?: return Result(null, emptyList())
        val recipe = rg.recipe
        val name = RecipeCatalog.recipeName(recipe, fileName)
        val keyColumns = recipe.key.map { it.parts.last() }
        val keyEntity =
            recipe.key
                .firstOrNull()
                ?.parts
                ?.let { if (it.size >= 2) it[it.size - 2] else null }
        // A program names its recipe; the recipe imports nothing of it (review-115 M2) — so the whole model.
        val programs =
            model
                ?.automationAll()
                .orEmpty()
                .filterIsInstance<AutomationProgram>()
                .filter { it.recipe == name }

        val forms =
            rg.roles
                .mapNotNull { (n, id) -> recipe.roleContainers.firstOrNull { it.name == n }?.let { id to it.form } }
                .toMap()
        val opaqueOut: (Container) -> Row? = { c ->
            when (val form = forms[c.id]) {
                null -> null
                // the key of the row it was asked for, and the answer's fields
                is IslandForm.Llm ->
                    llmCalls().firstOrNull { it.qname.name == form.call }?.let { call ->
                        keyColumns.zip(recipe.key).associate { (k, path) ->
                            k to attribute(path.text)?.let { TtrpType.parse(it.type, it.length, it.precision) }
                        } +
                            call.returns
                                ?.fields
                                .orEmpty()
                                .mapValues { TtrpType.Str }
                    }
                else -> declaredRow(form)
            }
        }
        val time = RecipeTime(report, build, rg, imports, programs)
        val rows = RecipeRows(graph, report.loadSchemas, opaqueOut) { e, row -> time.scalarType(e, row) }
        val candidatesId = recipe.candidates.firstOrNull()?.let { rg.roles[it.name] }
        val lineage =
            KeyLineage(
                graph,
                rows,
                candidatesId,
                keyColumns,
                rg.decision,
                forms,
                opaqueOut,
                relationKey = { rel -> relationKey(rel, keyEntity, keyColumns) },
                relationJoins = rg.relationJoins,
            )

        checkShape(recipe)
        checkPackageName()
        checkRemoved(recipe)
        model?.let { diags += EngineAttributes.check(it) }
        checkIslandSchemas(recipe)
        checkContextForms(recipe, candidatesId?.let { id -> container(id)?.let { outRow(rows, it) } })
        checkRoleWiring(rg)
        checkSetOperations(rg)
        val candidatesRow = candidatesId?.let { id -> container(id)?.let { outRow(rows, it) } }
        checkCandidates(recipe, rg, candidatesRow, keyColumns)

        val contexts = recipe.contexts.map { classify(it, rg, lineage, rows) }
        val mode = modeOf(contexts)
        checkMode(recipe, contexts, mode, programs)
        checkWindowBy(recipe, rg, rows, keyColumns)
        checkDecisionLineage(rg, lineage, keyColumns)

        val routeRow = routeRows(rg, rows)
        checkKeyCarried(recipe, rg, rows, contexts, routeRow, keyColumns)
        checkRelationJoins(rg, rows)
        val routeOrigin =
            rg.switch?.let { rows.inputOrigin(it) }
                ?: candidatesId?.takeIf { rg.decision == null }?.let { id ->
                    container(id)?.let { outOrigin(rows, it) }
                }
                ?: emptyMap()
        val turns =
            rg.roles
                .filter { (n, _) ->
                    recipe.contexts.any { it.name == n && it.form is IslandForm.Turn }
                }.values
                .toSet()
        val taint = TurnTaint(graph, rows, turns, keyColumns)
        val turnFed = turnFedRoutes(recipe, rg, taint)
        checkRouteAttributes(recipe, routeRow)
        val rules =
            recipe.decisions.firstOrNull()?.rules?.let { call ->
                val connected =
                    DecisionRules(
                        recipe,
                        report.ruleLibrary,
                        candidatesRow,
                        contexts,
                        keyColumns,
                        { context, column -> closedListOf(recipe, context, column) },
                    ) { p -> model?.parameterInScope(p, imports) }
                connected.check(call).also { diags += connected.diagnostics }
            }
        val llm =
            LlmCalls(recipe, llmCalls(), keyColumns, candidatesRow, contexts) { model?.templateError(it) }
        val asked = llm.check()
        rules?.let { llm.decided(asked, it) }
        diags += llm.diagnostics
        checkParameters(recipe, rg, programs, keyColumns, rules)
        diags += time.check(rows)

        val sw = recipe.decisions.firstOrNull()?.switch
        val recipeModel =
            RecipeModel(
                name = name,
                keyAttributes = recipe.key.map { it.text },
                keyColumns = keyColumns,
                computedKeys = computedKeys(candidatesId?.let { container(it) }, rows, keyColumns),
                candidates = recipe.candidates.firstOrNull()?.name,
                candidateKind = recipe.candidates.firstOrNull()?.let(::roleKind),
                contexts = contexts,
                decision = recipe.decisions.firstOrNull()?.name,
                routes =
                    rules
                        ?.let { r ->
                            DecisionRules.routes(r.ruleSet).map { RouteInfo(it, null, emptyList(), false) }
                        }.orEmpty() +
                        sw?.routes.orEmpty().map {
                            RouteInfo(it.name, it.because, it.detail.map { d -> d.text }, it.name in turnFed)
                        } +
                        listOfNotNull(
                            sw?.elseRoute?.let { e ->
                                e.name?.let { n ->
                                    RouteInfo(
                                        n,
                                        e.because,
                                        e.detail.map { d ->
                                            d.text
                                        },
                                        n in turnFed,
                                        isElse = true,
                                    )
                                }
                            },
                        ),
                switchMode = sw?.mode?.spelling,
                rules = rules,
                llmCalls = asked,
                writeMayFollowTyping = recipe.writeMayFollowTyping,
                parameters = recipe.parameters.map { it.text },
                mode = mode,
                programs = programs.map { it.qname.name },
                routeRow = routeRow,
                calendarSkWithins = time.calendarSkWithins.toSet(),
                implicitLatestDates = time.implicitLatestDates.toMap(),
                latestDateEntries = time.latestDateEntries.toMap(),
                dateArithmetic = time.dateArithmetic.toMap(),
                roundedTypes = time.roundedTypes.toMap(),
                elseNone = sw?.elseRoute?.let { it.name == null } ?: false,
                kinds =
                    recipe.roleContainers
                        .map {
                            when (it.form) {
                                is IslandForm.Target -> "sql"
                                is IslandForm.Builtin -> "builtin"
                                is IslandForm.Foreign -> "foreign"
                                is IslandForm.Call -> "call"
                                is IslandForm.Turn -> "turn"
                                is IslandForm.SharedQuery -> "query"
                                is IslandForm.Given -> "given"
                                is IslandForm.Llm -> "llm"
                            }
                        }.distinct()
                        .sorted(),
                packageName =
                    report.document.statements
                        .filterIsInstance<PackageDecl>()
                        .firstOrNull()
                        ?.qname
                        ?.text,
                document = recipe.document,
                asOf =
                    when (val a = recipe.asOf) {
                        org.tatrman.ttrp.ast.AsOf.Now -> "now"
                        is org.tatrman.ttrp.ast.AsOf.Instant -> a.text
                    },
                protocol = recipe.protocol?.spelling ?: "always",
                parameterDecls =
                    recipe.parameters.map { p ->
                        val decl = model?.parameterInScope(p.text, imports)
                        ParameterInfo(p.text, decl?.type, decl?.value?.let { autoValueText(it) }, decl?.scale)
                    },
            )
        return Result(recipeModel, diags.toList())
    }

    /** What is generated for the recipe is a text of the model's language, where not every word can be in a name. */
    private fun checkPackageName() {
        val line = report.document.statements.firstNotNullOfOrNull { it as? PackageDecl } ?: return
        val word = line.qname.parts.firstOrNull { !TtrLoader.parseString("package $it\n").ok } ?: return
        diags +=
            TtrpDiagnostic(
                TtrpDiagnosticId.PRS_012,
                Severity.ERROR,
                "`$word` in `package ${line.qname.text}` is a word of the model's own language, " +
                    "which no package can have",
                line.location,
                "choose another name for the package",
            )
    }

    // ---- the grammar cut (D-142) --------------------------------------------------------------------------

    /**
     * Grammar 0.22 and 0.23: every construct the process engine or a workflow took over is refused once, where it was
     * written. The scope is the whole model the recipe is checked against, as the 0.22 metadata load refuses it — every
     * service, program, action and role, every world's removed members and deployment entries ([World.removed], which keeps
     * those of a deployment that did not load; not only the manifest's world) — plus this recipe's `call` islands and
     * its wiring. Once per recipe check.
     */
    private fun checkRemoved(recipe: RecipeDecl) {
        val idx = model ?: return
        for (obj in idx.automationAll()) {
            if (obj is AutomationApproval && obj.qname.name == RemovedConstructs.APPROVAL_OF_PROGRAM) {
                obj.sourceLocation?.let { removed(Cut.APPROVAL_PROGRAM, "approval `${obj.qname.name}`", it) }
            }
            val kind =
                when (obj) {
                    is AutomationService -> "service"
                    is AutomationProgram -> "program"
                    is AutomationAction -> "action"
                    is AutomationRole -> "role"
                    else -> continue
                }
            RemovedConstructs.ofKind(kind)?.let { c ->
                obj.sourceLocation?.let { removed(c, "$kind `${obj.qname.name}`", it) }
            }
            for (hit in RemovedConstructs.inProperties(kind, obj.properties)) {
                removed(hit.cut, "$kind `${obj.qname.name}`", hit.at)
            }
        }
        for (world in idx.objectsByQname.values.filterIsInstance<World>()) {
            for (m in world.removed) {
                val c = RemovedConstructs.ofWorldMember(m.keyword, m.key) ?: continue
                (m.sourceLocation ?: world.sourceLocation)?.let { removed(c, "${m.keyword} `${m.name}`", it) }
            }
        }
        for (role in recipe.roleContainers) {
            if (role.form is IslandForm.Call) {
                diags += cut(Cut.CALL_ISLAND, "`${role.name}`", role.form.location)
            }
            if (role.form is IslandForm.Turn) {
                diags += cut(Cut.TURN_ISLAND, "`${role.name}`", role.form.location)
            }
        }
        for (block in recipe.members.filterIsInstance<ActionsBlock>()) {
            diags += cut(Cut.ACTIONS, "the recipe", block.location)
        }
        for (w in recipe.wirings) {
            for (a in w.args.filter { it.name == REMOVED_WIRING }) {
                diags +=
                    cut(Cut.ON_DUE, "wiring `${w.action}`", a.location)
            }
        }
    }

    private fun removed(
        c: Cut,
        what: String,
        at: org.tatrman.ttr.parser.model.SourceLocation,
    ) {
        diags +=
            cut(
                c,
                what,
                SourceLocation(at.file, at.line, at.column, at.endLine, at.endColumn, at.offsetStart, at.offsetEnd),
            )
    }

    private fun cut(
        c: Cut,
        what: String,
        at: SourceLocation,
    ) = err(TtrpDiagnosticId.of(c), "$what: ${c.message}", at)

    // ---- roles -------------------------------------------------------------------------------------------

    /**
     * 06 §1.2's shape:
     * - exactly one `candidates`, with no `in` port and one `out` (the one that carries the key);
     * - at most one `decision`;
     * - every role named once, and one out port per context.
     */
    private fun checkShape(recipe: RecipeDecl) {
        when (recipe.candidates.size) {
            1 -> Unit
            0 -> diags += err(TtrpDiagnosticId.REC_000, "the recipe has no `candidates` island", recipe.location)
            else ->
                recipe.candidates.drop(1).forEach {
                    diags +=
                        err(TtrpDiagnosticId.REC_000, "a second `candidates` island — a recipe has one", it.location)
                }
        }
        recipe.candidates.firstOrNull()?.let { c ->
            c.ports.firstOrNull { it.kind == org.tatrman.ttrp.ast.PortKind.IN }?.let {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_000,
                        "the candidates read nothing of the recipe — no `in` port",
                        it.location,
                    )
            }
            c.ports.filter { it.kind == org.tatrman.ttrp.ast.PortKind.OUT }.drop(1).forEach {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_000,
                        "a second `out` port on the candidates — one port carries the key; a computation over the " +
                            "candidates is a `context`",
                        it.location,
                    )
            }
        }
        recipe.contexts.forEach { c ->
            c.ports.filter { it.kind == org.tatrman.ttrp.ast.PortKind.OUT }.drop(1).forEach {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_000,
                        "context `${c.name}` has a second `out` port — a context has one",
                        it.location,
                    )
            }
        }
        recipe.roleContainers.groupBy { it.name }.filterValues { it.size > 1 }.forEach { (n, cs) ->
            cs.drop(1).forEach {
                diags +=
                    err(TtrpDiagnosticId.REC_000, "a second role container named `$n`", it.location)
            }
        }
        val candidatesOut =
            recipe.candidates.flatMap { c ->
                c.ports
                    .filter {
                        it.kind ==
                            org.tatrman.ttrp.ast.PortKind.OUT
                    }.map { it.name }
            }
        recipe.contexts.filter { it.name in candidatesOut }.forEach {
            diags +=
                err(
                    TtrpDiagnosticId.REC_000,
                    "context `${it.name}` has the name of the candidates' out port",
                    it.location,
                )
        }
        recipe.decisions.drop(1).forEach {
            diags += err(TtrpDiagnosticId.REC_000, "a second `decision` — a recipe decides once", it.location)
        }
    }

    /** A `foreign … schema s`, `turn … answer s` or `call` service must resolve — an island's declared rows. */
    private fun checkIslandSchemas(recipe: RecipeDecl) {
        for (role in recipe.roleContainers) {
            val f = role.form
            val missing =
                when (f) {
                    is IslandForm.Given ->
                        f.schema
                            .takeIf {
                                rowSchema(
                                    it,
                                ) == null
                            }?.let { "no `def schema $it` in the imports" }
                    is IslandForm.Foreign ->
                        f.schema
                            .takeIf {
                                rowSchema(
                                    it,
                                ) == null
                            }?.let { "no `def schema $it` in the imports" }
                    is IslandForm.Turn ->
                        f.answerSchema
                            .takeIf {
                                rowSchema(
                                    it,
                                ) == null
                            }?.let { "no `def schema $it` in the imports for the answer" }
                    // a `call` island is refused by [checkRemoved], whatever it names
                    else -> null
                }
            missing?.let { diags += err(TtrpDiagnosticId.RES_001, "`${role.name}`: $it", f.location) }
        }
    }

    /** What a shared context is bound to, the types of a given one, and that it is read by a rule set only. */
    private fun checkContextForms(
        recipe: RecipeDecl,
        candidatesRow: Row?,
    ) {
        for (role in recipe.contexts) {
            role.shared?.let { checkPer(it, candidatesRow) }
            val form = role.form as? IslandForm.Given ?: continue
            val row = declaredRow(form).orEmpty()
            for ((column, type) in row) {
                if (type?.let { RuleType.of(it) } != null) continue
                diags +=
                    given(
                        "the column `$column` of `${form.schema}` has the type `${type?.canonical ?: "?"}`, " +
                            "which a recipe does not take",
                        role,
                    )
            }
            for (key in recipe.key.map { it.parts.last() }) {
                val given = row[key] ?: continue
                val wanted = candidatesRow?.get(key) ?: continue
                if (ColumnType.sameKey(given, wanted)) continue
                diags +=
                    given(
                        "the key `$key` is ${ColumnType.spelled(wanted)} in the candidates and " +
                            "${ColumnType.spelled(given)} in the given context `${role.name}`",
                        role,
                    )
            }
            val readers =
                recipe.contexts
                    .filter { c ->
                        c.form !is IslandForm.Llm && c.ports.any { it.name == role.name }
                    }.map { it.name } +
                    recipe.decisions
                        .filter { d -> d.rules == null && d.ports.any { it.name == role.name } }
                        .map { it.name }
            readers.forEach {
                diags +=
                    given(
                        "`$it` reads the given context `${role.name}`; only a decision that names a rule set, or an LLM call, does",
                        role,
                    )
            }
        }
    }

    private fun given(
        message: String,
        role: RoleContainer,
    ) = err(TtrpDiagnosticId.REC_106, message, role.location)

    private fun checkPer(
        shared: org.tatrman.ttrp.ast.SharedContext,
        candidatesRow: Row?,
    ) {
        if (candidatesRow == null) return
        val entity = model?.entitiesNamed(shared.entity)?.firstOrNull() ?: return
        for ((key, column) in shared.per) {
            val wanted =
                entity.attributes
                    .firstOrNull { it.qname.name.substringAfterLast('.') == key }
                    ?.let { TtrpType.parse(it.type, it.length, it.precision) }
            val given = candidatesRow[column]
            val message =
                when {
                    column !in candidatesRow ->
                        "`${shared.query}` is bound to `$column`, which the candidates' rows do not have"
                    given == null || wanted == null || !ColumnType.sameKey(given, wanted) ->
                        "`${shared.query}` is per `$key`, ${ofType(wanted)}, and it is bound to " +
                            "`$column`, ${ofType(given)}"
                    else -> continue
                }
            diags += err(TtrpDiagnosticId.REC_105, message, shared.location)
        }
    }

    private fun ofType(t: TtrpType?) = t?.let { "of the type ${ColumnType.spelled(it)}" } ?: "of no known type"

    /** A recipe's statement has no union, intersect or except yet. The build would end in an error without a place. */
    private fun checkSetOperations(rg: RecipeGraph) {
        for (id in rg.roles.values + listOfNotNull(rg.decision)) {
            for (node in container(id)?.memberIds.orEmpty().mapNotNull { graph.nodes[it] }) {
                val (name, way) =
                    when (node) {
                        is Union -> "union" to "give each table a context of its own"
                        is Intersect -> "intersect" to "join the other table with `kind: semi`, in SQL `IN (SELECT …)`"
                        is Except ->
                            "except" to
                                "join the other table with `kind: anti`; " +
                                "in SQL `NOT IN (SELECT …)`, where the inner column is never NULL"
                        else -> continue
                    }
                val message = "`$name` does not run in a recipe yet"
                diags += TtrpDiagnostic(TtrpDiagnosticId.CAP_006, Severity.ERROR, message, node.location, way)
            }
        }
    }

    /** Every `in` port of a context or the decision is fed — by the candidates' `out` of that name, or a context. */
    private fun checkRoleWiring(rg: RecipeGraph) {
        val consumers = rg.roles.values + listOfNotNull(rg.decision)
        for (id in consumers) {
            val c = container(id) ?: continue
            for (p in c.declaredPorts.filter { it.direction == PortDirection.IN && it.kind == PortKind.DATA }) {
                if (graph.edges.none { it.to == PortRef(c.id, p.name) }) {
                    diags +=
                        err(
                            TtrpDiagnosticId.REC_000,
                            "`${c.label}` reads `${p.name}`, which neither the candidates' out port nor a context provides",
                            c.location,
                        )
                }
            }
        }
    }

    // ---- the key on every keyed output (REC-004, review-119 B4) ------------------------------------------

    /**
     * A per-candidate context's rows and the routes' rows are filtered on the run's key by the runner (D-135,
     * AU-C-3), so each carries every key column under its own name — key lineage follows a rename (`order_number AS
     * onum` stays per candidate), the runner's filter does not.
     */
    private fun checkKeyCarried(
        recipe: RecipeDecl,
        rg: RecipeGraph,
        rows: RecipeRows,
        contexts: List<ContextInfo>,
        routeRow: Row?,
        keyColumns: List<String>,
    ) {
        for (info in contexts.filter { it.contextClass == ContextClass.PER_CANDIDATE }) {
            val role = recipe.contexts.firstOrNull { it.name == info.name } ?: continue
            val row = rg.roles[info.name]?.let { container(it) }?.let { outRow(rows, it) } ?: continue
            val missing = keyColumns.filter { it !in row.keys }
            if (missing.isNotEmpty()) {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_004,
                        "the context `${info.name}` is per candidate but its rows do not carry the key " +
                            "`${missing.joinToString(", ")}` under that name — the runner filters them on it",
                        role.location,
                    )
            }
        }
        val decision = recipe.decisions.firstOrNull() ?: return
        val missing = keyColumns.filter { routeRow != null && it !in routeRow.keys }
        if (missing.isNotEmpty()) {
            diags +=
                err(
                    TtrpDiagnosticId.REC_004,
                    "the rows entering `${decision.name}`'s switch do not carry the key `${missing.joinToString(
                        ", ",
                    )}` " +
                        "under that name — every route's rows must",
                    decision.location,
                )
        }
    }

    // ---- `on: relation R` over a port's rows (RES-004, review-119 m5) -----------------------------------------

    /**
     * A join whose condition is inferred from a relation reads the relation's attribute names on the side a port
     * feeds (the other side is a `load` of the entity, read by its bound columns), so that side's rows must carry
     * them — else the condition names a column no row has. The front half cannot tell: it does not know a role's
     * input rows. Only the names are checked, not that the rows ARE the relation's entity: 17's return lines carry
     * the request's `customer` for `rel_line_customer`.
     */
    private fun checkRelationJoins(
        rg: RecipeGraph,
        rows: RecipeRows,
    ) {
        for ((joinId, relation) in rg.relationJoins) {
            val join = graph.nodes[joinId] as? org.tatrman.ttrp.graph.model.Join ?: continue
            val on = join.on ?: continue
            for (side in listOf(PortNames.LEFT, PortNames.RIGHT)) {
                val feed = rows.feed(PortRef(joinId, side)) ?: continue
                if (graph.nodes[feed.nodeId] is org.tatrman.ttrp.graph.model.Load) continue
                val row = rows.of(feed) ?: continue
                val missing =
                    NodeExpressions
                        .walk(on)
                        .filterIsInstance<ColumnRef>()
                        .filter { it.port == side && it.column !in row.keys }
                        .map { it.column }
                        .distinct()
                if (missing.isNotEmpty()) {
                    diags +=
                        err(
                            TtrpDiagnosticId.RES_004,
                            "`on: relation $relation` joins on `${missing.joinToString(
                                "`, `",
                            )}`, which the $side rows " +
                                "do not carry — they are not that relation's rows; write the `on:` condition",
                            join.location,
                        )
                }
            }
        }
    }

    // ---- candidates (REC-004 compile half, REC-005) ------------------------------------------------------

    private fun checkCandidates(
        recipe: RecipeDecl,
        rg: RecipeGraph,
        row: Row?,
        keyColumns: List<String>,
    ) {
        val cand = recipe.candidates.firstOrNull() ?: return
        if (row != null) {
            val missing = keyColumns.filter { it !in row.keys }
            if (missing.isNotEmpty()) {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_004,
                        "the candidates `${cand.name}` do not project the key `${missing.joinToString(", ")}`",
                        cand.location,
                    )
            }
            for (key in keyColumns) {
                val type = row[key] ?: continue
                if (RuleType.of(type) != null) continue
                diags +=
                    TtrpDiagnostic(
                        TtrpDiagnosticId.REC_004,
                        Severity.ERROR,
                        "the key `$key` has the type `${type.canonical}`, which a recipe does not take",
                        cand.location,
                        "give it a type that a column of the verdict can have, or cast it in the candidates",
                    )
            }
        }
        val c = rg.roles[cand.name]?.let { container(it) } ?: return
        for (id in c.memberIds) {
            val f = graph.nodes[id] as? Filter ?: continue
            val pred = f.predicate ?: continue
            for (e in walk(pred)) {
                val keyCompare =
                    when (e) {
                        is FunctionCall ->
                            e.function == CatalogId.EQ &&
                                e.args.any { it is ColumnRef && it.column in keyColumns } &&
                                e.args.any { it is ParamRef }
                        is InList -> (e.expr as? ColumnRef)?.column in keyColumns && e.items.any { it is ParamRef }
                        else -> false
                    }
                if (keyCompare) {
                    diags +=
                        err(
                            TtrpDiagnosticId.REC_005,
                            "the candidates `${cand.name}` filter on the key `${keyColumns.joinToString(", ")}` — " +
                                "a recipe selects by state; the program's port picks single keys",
                            e.location,
                        )
                }
            }
        }
    }

    // ---- key lineage + the mode verdict (REC-010…012) -----------------------------------------------------

    private fun roleKind(role: RoleContainer): String =
        when (val f = role.form) {
            is IslandForm.Target ->
                when (val b = role.body) {
                    is org.tatrman.ttrp.ast.FragmentBody -> b.tag
                    else -> "canonical"
                }
            is IslandForm.Builtin -> "builtin"
            is IslandForm.Foreign -> "foreign:${f.language}"
            is IslandForm.Call -> "call"
            is IslandForm.Turn -> "turn"
            is IslandForm.SharedQuery -> "query"
            is IslandForm.Given -> "given"
            is IslandForm.Llm -> "llm"
        }

    private fun classify(
        role: RoleContainer,
        rg: RecipeGraph,
        lineage: KeyLineage,
        rows: RecipeRows,
    ): ContextInfo {
        val kind = roleKind(role)
        val c = rg.roles[role.name]?.let { container(it) }
        val out = c?.let { outPort(it) }?.let { lineage.of(PortRef(c.id, it)) } ?: Lineage.LOOKUP
        val cls =
            when {
                out.keyed -> ContextClass.PER_CANDIDATE
                out.readsCandidates -> ContextClass.SET_LEVEL
                else -> ContextClass.LOOKUP
            }
        val lost = out.lostAt.takeIf { cls == ContextClass.SET_LEVEL }
        return ContextInfo(
            role.name,
            kind,
            cls,
            role.window,
            lost?.what,
            lost?.location,
            c?.let {
                outRow(rows, it)
            },
            role.shared,
        )
    }

    private fun modeOf(contexts: List<ContextInfo>): RecipeMode {
        val setLevel = contexts.filter { it.contextClass == ContextClass.SET_LEVEL }
        return when {
            setLevel.isEmpty() -> RecipeMode.PER_CANDIDATE
            setLevel.all { it.window != null } -> RecipeMode.SET_LEVEL_WINDOWED
            else -> RecipeMode.SET_LEVEL_BATCH_ONLY
        }
    }

    private fun checkMode(
        recipe: RecipeDecl,
        contexts: List<ContextInfo>,
        mode: RecipeMode,
        programs: List<AutomationProgram>,
    ) {
        val perKey = programs.filter { it.mode == "on_event" || it.port == "key" || it.port == "keys" }
        for (ctx in contexts) {
            val role = recipe.contexts.first { it.name == ctx.name }
            when (ctx.contextClass) {
                ContextClass.SET_LEVEL ->
                    if (ctx.window == null) {
                        val loc = ctx.lostKeyLocation ?: role.location
                        val why = ctx.lostKeyAt ?: "an op loses the key"
                        val base = "context `${ctx.name}` reads the candidates but $why → set-level"
                        diags +=
                            if (perKey.isNotEmpty()) {
                                err(
                                    TtrpDiagnosticId.REC_010,
                                    "$base, and program `${perKey.first().qname.name}` runs it per event or per " +
                                        "key — " +
                                        "declare `window` or restate",
                                    loc,
                                )
                            } else {
                                warn(
                                    TtrpDiagnosticId.REC_010,
                                    "$base, no `window` → batch only; declare `window` or restate",
                                    loc,
                                )
                            }
                    } else {
                        checkWindow(ctx, programs)
                    }
                else ->
                    if (ctx.window != null) {
                        diags +=
                            warn(
                                TtrpDiagnosticId.REC_010,
                                "context `${ctx.name}` is ${ctx.contextClass.spelling}; its `window` is unnecessary",
                                ctx.window.location,
                            )
                    }
            }
        }
        if (mode != RecipeMode.PER_CANDIDATE) {
            // 06 A-5: a set-level recipe cannot run for one key, nor for an arbitrary set of keys (only an unwindowed
            // one; a windowed recipe's key-set batch is REC-011's).
            val refused =
                programs.filter { it.port == "key" || (it.port == "keys" && mode == RecipeMode.SET_LEVEL_BATCH_ONLY) }
            for (p in refused) {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_012,
                        "program `${p.qname.name}` runs the recipe for " +
                            "${if (p.port == "key") "one key" else "a set of keys"} " +
                            "(`port: ${p.port}`), but the recipe is ${mode.spelling}",
                        recipe.location,
                    )
            }
        }
    }

    /** D-104's compile-time half: a window's `by:` columns are columns of the context's rows (or the key). */
    private fun checkWindowBy(
        recipe: RecipeDecl,
        rg: RecipeGraph,
        rows: RecipeRows,
        keyColumns: List<String>,
    ) {
        for (role in recipe.contexts) {
            val window = role.window ?: continue
            val row = rg.roles[role.name]?.let { container(it) }?.let { outRow(rows, it) } ?: continue
            for (by in window.by) {
                if (by.text !in row.keys && by.text !in keyColumns) {
                    diags +=
                        err(
                            TtrpDiagnosticId.REC_010,
                            "context `${role.name}`'s window groups `by: ${by.text}`, which its rows do not carry " +
                                "(${row.keys.joinToString(", ")})",
                            by.location,
                        )
                }
            }
        }
    }

    /**
     * REC-011: a batch run must cover whole windows (a period `over:` only — D-28). D-142 took `schedule:`: the engine's
     * timer starts a batch run and the Server bounds a period window from the ledger's watermark (D-143), so a batch
     * program fails on a key list (`port: keys`) or on a count / gap window (gated until an event stream, D-143).
     */
    private fun checkWindow(
        ctx: ContextInfo,
        programs: List<AutomationProgram>,
    ) {
        val window = ctx.window ?: return
        val period = window.over is org.tatrman.ttrp.ast.WindowOver.Calendar
        for (p in programs.filter { it.mode == "batch" && (it.port == "keys" || !period) }) {
            val why = if (p.port == "keys") "`port: keys`" else "a count or gap window"
            diags +=
                err(
                    TtrpDiagnosticId.REC_011,
                    "batch program `${p.qname.name}` ($why) does not cover whole windows of context `${ctx.name}`",
                    window.location,
                )
        }
    }

    /** T5: the decision's switch reads keyed rows — one per candidate, never one built from several. */
    private fun checkDecisionLineage(
        rg: RecipeGraph,
        lineage: KeyLineage,
        keyColumns: List<String>,
    ) {
        val sid = rg.switch ?: return
        val sw = graph.nodes[sid] as? Switch ?: return
        val inp = lineage.input(sid)
        if (!inp.keyed) {
            val where = inp.lostAt
            diags +=
                err(
                    TtrpDiagnosticId.REC_010,
                    "the decision's switch reads rows not keyed by `${keyColumns.joinToString(", ")}`" +
                        (where?.let { " — ${it.what}" } ?: ""),
                    where?.location ?: sw.location,
                )
        }
    }

    // ---- the action wiring (REC-001…003, REC-030, REC-040) -------------------------------------------------

    /** The rows a route carries: the switch's input, or — for a decision-less recipe — the candidates'. */
    private fun routeRows(
        rg: RecipeGraph,
        rows: RecipeRows,
    ): Row? =
        if (rg.switch != null) {
            rows.input(rg.switch)
        } else if (rg.decision == null) {
            rg.recipe.candidates
                .firstOrNull()
                ?.let { rg.roles[it.name] }
                ?.let {
                    container(
                        it,
                    )
                }?.let { outRow(rows, it) }
        } else {
            null
        }

    /** The routes decided on an agent's answer: the switch's rows are turn-chosen, or the condition reads an answer. */
    private fun turnFedRoutes(
        recipe: RecipeDecl,
        rg: RecipeGraph,
        taint: TurnTaint,
    ): Set<String> {
        val sw = recipe.decisions.firstOrNull()?.switch ?: return emptySet()
        val inp = rg.switch?.let { taint.input(it) }.orEmpty()
        val fed =
            sw.routes
                .filter { taint.reads(it.condition, inp) }
                .map { it.name }
                .toMutableSet()
        // The else route takes what no condition took — decided on the answer when any condition was.
        sw.elseRoute?.name?.let { if (fed.isNotEmpty() || TurnTaint.ALL in inp) fed += it }
        return fed
    }

    /** A route's `detail:` names a role container; a `because:` fill names a column of its rows or a parameter. */
    private fun checkRouteAttributes(
        recipe: RecipeDecl,
        routeRow: Row?,
    ) {
        val sw = recipe.decisions.firstOrNull()?.switch ?: return
        val attrs =
            sw.routes.map { Triple(it.name, it.detail, it.because) } +
                listOfNotNull(sw.elseRoute?.let { Triple(it.name ?: "else", it.detail, it.because) })
        for ((route, detail, because) in attrs) {
            detail.filter { it.text !in roleNames }.forEach {
                diags +=
                    err(TtrpDiagnosticId.REC_000, "route `$route`'s `detail: ${it.text}` names no context", it.location)
            }
            if (because == null || routeRow == null) continue
            for (fill in FILL.findAll(because).map { it.groupValues[1] }) {
                if (fill !in routeRow.keys && recipe.parameters.none { it.text == fill }) {
                    diags +=
                        err(
                            TtrpDiagnosticId.REC_020,
                            "route `$route`'s `because:` fills `{$fill}`, which is neither a column of its rows nor a parameter",
                            sw.routes.firstOrNull { it.name == route }?.location ?: sw.location,
                        )
                }
            }
        }
    }

    // ---- parameters (REC-020/021) --------------------------------------------------------------------------

    private fun checkParameters(
        recipe: RecipeDecl,
        rg: RecipeGraph,
        programs: List<AutomationProgram>,
        keyColumns: List<String>,
        rules: RecipeRules?,
    ) {
        val declared = recipe.parameters.map { it.text }.toSet()
        val runtime = mutableSetOf(AS_OF)
        if (programs.any { it.port == "key" || it.port == "keys" }) runtime += keyColumns
        // D-142: a program still on the removed `port: event` bound its event's columns; its CUT-009/010 already fail
        // the recipe, so its `:<event column>` reads are not refused a second time. The question is CUT-009's own (the
        // identifier `event`): a quoted `port: "event"` raises no CUT, so its unbound reads are REC-020.
        val eventPort =
            programs.any { p ->
                p.properties.any { (key, value) -> key == "port" && RemovedConstructs.isEventPort(value) }
            }
        val refs = paramRefs(recipe, rg)
        for (r in refs) {
            if (r.name !in declared && r.name !in runtime && !eventPort) {
                diags +=
                    err(
                        TtrpDiagnosticId.REC_020,
                        "`:${r.name}` is neither a parameter of the recipe (`parameters:`) nor a value the run binds" +
                            if (programs.isEmpty()) " — declare the parameter, or the program that supplies it" else "",
                        r.location,
                    )
            }
        }
        val connected =
            rules
                ?.inputs
                ?.values
                .orEmpty()
                .filterIsInstance<RecipeRuleInput.Parameter>()
        val used = refs.map { it.name }.toSet() + becauseFills(recipe) + connected.map { it.name }
        // Which parameters a rule set takes is not known while an input of it is wrong.
        val known = rules != null || recipe.decisions.none { it.rules != null }
        for (p in recipe.parameters) {
            val defined = model?.parametersInScope(p.text, imports).orEmpty()
            val parameter = defined.singleOrNull()
            val wrong = parameter?.let { model?.parameterError(it) }
            when {
                defined.size > 1 -> {
                    val packages = defined.mapNotNull { d -> model?.packageOf(d)?.let { "`$it`" } }.sorted()
                    diags +=
                        TtrpDiagnostic(
                            TtrpDiagnosticId.REC_021,
                            Severity.ERROR,
                            "parameter `${p.text}` is defined in several packages of the imports, " +
                                "${packages.joinToString(" and ")}, and a recipe takes it by its name alone",
                            p.location,
                            "import only the package whose parameter is meant, or give one of them another name",
                        )
                }
                parameter == null ->
                    diags +=
                        err(
                            TtrpDiagnosticId.REC_021,
                            "parameter `${p.text}` is no `def parameter` of the imports",
                            p.location,
                        )
                wrong != null ->
                    diags +=
                        TtrpDiagnostic(
                            TtrpDiagnosticId.REC_021,
                            Severity.ERROR,
                            wrong,
                            p.location,
                            "write the type and the value in its `def parameter`; the digits of a decimal stand in " +
                                "`type: { type: decimal, length: 12, precision: 2 }`",
                        )
                known && p.text !in used ->
                    diags +=
                        warn(
                            TtrpDiagnosticId.REC_021,
                            "parameter `${p.text}` is declared but no island uses it",
                            p.location,
                        )
            }
        }
    }

    /** Every `:name` the recipe's islands and routes read (a `days(:p)` duration included). */
    private fun paramRefs(
        recipe: RecipeDecl,
        rg: RecipeGraph,
    ): List<ParamRef> {
        val exprs = mutableListOf<Expression>()
        val ids = (rg.roles.values + listOfNotNull(rg.decision)).flatMap { container(it)?.memberIds.orEmpty() }
        for (id in ids) exprs += nodeExpressions(graph.nodes[id])
        return exprs.flatMap { walk(it) }.mapNotNull { e ->
            when (e) {
                is ParamRef -> e
                is org.tatrman.ttrp.expr.DurationParam -> ParamRef(e.param, e.location)
                else -> null
            }
        }
    }

    /** `because: "… {return_window} …"` names a parameter (or a column) by its `{fill}`. */
    private fun becauseFills(recipe: RecipeDecl): Set<String> {
        val sw = recipe.decisions.firstOrNull()?.switch ?: return emptySet()
        val texts = sw.routes.mapNotNull { it.because } + listOfNotNull(sw.elseRoute?.because)
        return texts.flatMap { t -> FILL.findAll(t).map { it.groupValues[1] } }.toSet()
    }

    // ---- the model -----------------------------------------------------------------------------------------

    private val roleNames: Set<String> by lazy {
        build.recipe
            ?.recipe
            ?.roleContainers
            ?.map { it.name }
            ?.toSet()
            .orEmpty()
    }

    /** The closed list that [column] of the LLM call [context] answers from. */
    private fun closedListOf(
        recipe: RecipeDecl,
        context: String,
        column: String,
    ): String? =
        recipe.contexts
            .firstOrNull { it.name == context }
            ?.let { it.form as? IslandForm.Llm }
            ?.let { form -> llmCalls().firstOrNull { it.qname.name == form.call } }
            ?.returns
            ?.fields
            ?.get(column)
            ?.let { it as? org.tatrman.ttr.metadata.model.LlmFieldClass.ClosedList }
            ?.name

    private fun llmCalls() = automation<org.tatrman.ttr.metadata.model.AutomationLlmCall>()

    private inline fun <reified T> automation(): List<T> =
        model?.automationInScope(imports)?.filterIsInstance<T>().orEmpty()

    private fun action(name: String): AutomationAction? =
        (actionScope?.action(name) as? ActionResolution.Resolved)?.action

    /** `order.state` → the attribute of the entity the recipe sees by that name (imports, then the stdlib). */
    private fun attribute(path: String): Attribute? =
        (actionScope?.target(path) as? TargetResolution.Resolved)?.attribute

    private fun rowSchema(name: String): Row? =
        model
            ?.findRowSchemas(name.removePrefix("schema."), imports)
            ?.firstOrNull()
            ?.columns
            ?.associate { it.name to TtrpType.parse(it.type, it.length, it.precision) }

    /** An opaque island's declared out row: `foreign … schema s`, `turn … answer s`, a `call`'s service response. */
    private fun declaredRow(form: IslandForm): Row? =
        when (form) {
            is IslandForm.Foreign -> rowSchema(form.schema)
            is IslandForm.Turn -> rowSchema(form.answerSchema)
            is IslandForm.Given -> rowSchema(form.schema)
            is IslandForm.Call ->
                automation<AutomationService>()
                    .firstOrNull { it.qname.name == form.service.parts.last() }
                    ?.response
                    ?.let { rowSchema(it) }
            else -> null
        }

    /**
     * For `on: relation r` (D-103): when `r` runs from the key's entity to a side whose rows each have exactly one
     * of it (`from: "1"`), the joined side's join columns equate to the key — per key component, that column.
     */
    private fun relationKey(
        name: String,
        keyEntity: String?,
        keyColumns: List<String>,
    ): List<String>? {
        if (keyEntity == null) return null
        val rel: Relation = model?.findRelations(name, imports)?.firstOrNull() ?: return null
        val pairs =
            when {
                rel.fromEntity.name == keyEntity && rel.cardinality.fromMax == 1 ->
                    rel.joinPairs.map {
                        it.fromAttr.name.substringAfterLast('.') to
                            it.toAttr.name.substringAfterLast('.')
                    }
                rel.toEntity.name == keyEntity && rel.cardinality.toMax == 1 ->
                    rel.joinPairs.map {
                        it.toAttr.name.substringAfterLast('.') to
                            it.fromAttr.name.substringAfterLast('.')
                    }
                else -> return null
            }
        return keyColumns.map { k -> pairs.firstOrNull { it.first == k }?.second ?: return null }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private fun container(id: String): Container? = graph.containers[id]

    private fun outPort(c: Container): String? = c.defaultOut()

    private fun outRow(
        rows: RecipeRows,
        c: Container,
    ): Row? = outPort(c)?.let { rows.of(PortRef(c.id, it)) }

    /** The [keys] that are no column of a table in the row of the candidates [c]: what they are, the checks alone say. */
    private fun computedKeys(
        c: Container?,
        rows: RecipeRows,
        keys: List<String>,
    ): Row {
        val row = c?.let { outRow(rows, it) } ?: return emptyMap()
        val origin = outOrigin(rows, c).orEmpty()
        return row.filterKeys { it in keys && it !in origin }
    }

    private fun outOrigin(
        rows: RecipeRows,
        c: Container,
    ): Map<String, String>? = outPort(c)?.let { rows.origin(PortRef(c.id, it)) }

    /** A `def parameter`'s value as written — what manifest v3 records and the `values` fingerprint hashes (D-13). */
    private fun autoValueText(v: org.tatrman.ttr.parser.model.AutoValue): String? =
        when (v) {
            is org.tatrman.ttr.parser.model.AutoValue.Str -> v.raw
            is org.tatrman.ttr.parser.model.AutoValue.Num -> v.text
            is org.tatrman.ttr.parser.model.AutoValue.Bool -> v.raw.toString()
            // the amount as written (`2.5 days` stays 2.5 — review-119 m7)
            is org.tatrman.ttr.parser.model.AutoValue.Duration ->
                (if (v.amount % 1.0 == 0.0) v.amount.toLong().toString() else v.amount.toString()) + " ${v.unit}"
            is org.tatrman.ttr.parser.model.AutoValue.Id -> v.parts.joinToString(".")
            else -> null
        }

    /** A wiring value in TTR-P's spelling, a call with its arguments (manifest v3 `wiring[].columns`). */
    private fun render(v: WiringValue): String =
        when (v) {
            is WiringValue.Expr ->
                org.tatrman.ttrp.expr.ExprText
                    .render(v.expression)
            is WiringValue.Values ->
                v.items.joinToString(", ") {
                    org.tatrman.ttrp.expr.ExprText
                        .render(it)
                }
            is WiringValue.Call -> "${v.action} { ${v.args.joinToString(", ") { "${it.name}: ${render(it.value)}" }} }"
        }

    private fun err(
        id: TtrpDiagnosticId,
        message: String,
        loc: SourceLocation,
    ) = TtrpDiagnostic(id, Severity.ERROR, message, loc)

    private fun warn(
        id: TtrpDiagnosticId,
        message: String,
        loc: SourceLocation,
    ) = TtrpDiagnostic(id, Severity.WARNING, message, loc)

    companion object {
        /** The run's instant — always bound (D-29); never a parameter. */
        const val AS_OF = "as_of"

        /** The wiring argument D-142 removed (`on_due:` — a timer boundary on the engine's user task now). */
        private const val REMOVED_WIRING = "on_due"

        /** A `because:` fill — `{column}` or `{parameter}` (D-108); shared with the switch lowering (AU-core-P2). */
        internal val FILL = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)}")

        /** Every expression of a node the checker reads for `:name` and types. */
        fun nodeExpressions(n: org.tatrman.ttrp.graph.model.Node?): List<Expression> =
            when (n) {
                is Filter -> listOfNotNull(n.predicate)
                is org.tatrman.ttrp.graph.model.Branch -> listOfNotNull(n.predicate)
                is org.tatrman.ttrp.graph.model.Project -> n.columns
                is org.tatrman.ttrp.graph.model.Calc -> n.assignments.map { it.value }
                is org.tatrman.ttrp.graph.model.Aggregate -> n.aggregations.map { it.value } + listOfNotNull(n.having)
                is org.tatrman.ttrp.graph.model.Join -> listOfNotNull(n.on)
                is Switch -> n.cases.mapNotNull { it.second }
                is org.tatrman.ttrp.graph.model.TimeSugar -> n.args.map { it.second }
                else -> emptyList()
            }

        /** An expression and every sub-expression, depth first. */
        fun walk(e: Expression): Sequence<Expression> =
            sequence {
                yield(e)
                when (e) {
                    is FunctionCall -> e.args.forEach { yieldAll(walk(it)) }
                    is org.tatrman.ttrp.expr.AggregateCall -> e.args.forEach { yieldAll(walk(it)) }
                    is org.tatrman.ttrp.expr.Cast -> yieldAll(walk(e.expr))
                    is org.tatrman.ttrp.expr.CaseWhen -> {
                        e.branches.forEach { (c, v) ->
                            yieldAll(walk(c))
                            yieldAll(walk(v))
                        }
                        e.elseExpr?.let { yieldAll(walk(it)) }
                    }
                    is InList -> {
                        yieldAll(walk(e.expr))
                        e.items.forEach { yieldAll(walk(it)) }
                    }
                    is org.tatrman.ttrp.expr.IsNull -> yieldAll(walk(e.expr))
                    else -> Unit
                }
            }
    }
}
