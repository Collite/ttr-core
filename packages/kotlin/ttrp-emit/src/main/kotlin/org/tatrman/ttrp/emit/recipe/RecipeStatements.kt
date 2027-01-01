// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.translate.v1.SqlDialect
import org.tatrman.ttr.semantics.ParameterType
import org.tatrman.ttrp.emit.sql.EmitColumn
import org.tatrman.ttrp.emit.sql.PlanParam
import org.tatrman.ttrp.emit.sql.SqlIslandEmitter
import org.tatrman.ttrp.emit.sql.SqlTextPlanner
import org.tatrman.ttrp.emit.sql.SqlTier
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.collapse.Island
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Calc
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortKind
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.recipe.RecipeModel

/**
 * One statement of a recipe bundle (AU-core-P2; contracts §5.2): the self-contained SELECT of one island output —
 * `islands/<island>.<port>.sql` — in the engine's dialect, with every `:name` it binds left as a placeholder the
 * runner fills (`:as_of`, the parameters, a value the run binds).
 */
data class RecipeStatement(
    val island: String,
    val port: String,
    val sql: String,
    val columns: List<EmitColumn>,
    val params: List<String>,
    val parts: List<RecipePart> = emptyList(),
    val storage: String? = null,
    /** The engine [storage] is read through, when the statement reads one storage. */
    val engine: String? = null,
    /** The contexts it reads as tables of their own name, filled by the run: a given set, the answers of an LLM call. */
    val contexts: List<String> = emptyList(),
) {
    /** It runs on DuckDB, over what the run has put there. */
    val combined: Boolean get() = parts.isNotEmpty() || contexts.isNotEmpty()

    val file: String get() = "islands/$island.$port" + if (combined) ".duckdb.sql" else ".sql"
}

/**
 * Plans every output of a recipe (AU-core-P2 · S2.1): each role container's OUT ports — the candidates', each
 * context's, the decision's routes and their `detail` outputs — as ONE self-contained statement through the
 * [SqlTextPlanner] (the output's whole cone inlined: a statement runs through the door on its own). The program's key
 * filter is not in any of them: the runner applies the port to every keyed output it runs (06 A-2).
 */
object RecipeStatements {
    /** The reserved `:as_of` (06 A-6): the instant the run binds — a timestamp. */
    const val AS_OF = "as_of"

    /**
     * Every output's statement. [tier] [SqlTier.ER] is the bundle's (the door translates it); [SqlTier.DB] renders the
     * same plan over the physical tables — what a test runs on a database of the model's shape. [dialect] overrides the
     * island engine's (S2.4: the same plan rendered for DuckDB, the native runner's second engine, D-18/D-40).
     */
    fun plan(
        plan: TtrpPipeline.PlanResult,
        tier: SqlTier = SqlTier.ER,
        dialect: SqlDialect? = null,
        splitStorage: Boolean = tier == SqlTier.ER,
    ): List<RecipeStatement> {
        val graph = requireNotNull(plan.graph) { "a recipe compiles only from a checked plan" }
        val exec = requireNotNull(plan.exec)
        val bound = requireNotNull(plan.bound)
        val model = requireNotNull(plan.recipe) { "${plan.fileName} holds no recipe" }
        val params = params(model, graph)
        val cache = HashMap<Pair<String, org.tatrman.plan.v1.PlanNode>, RecipePart>()
        return exec.islands.flatMap { island ->
            statements(island, plan, model, graph, bound, params, tier, dialect, splitStorage, cache)
        }
    }

    /** The statements of [island]; a decision that names a rule set has one, over the islands it reads. */
    private fun statements(
        island: Island,
        plan: TtrpPipeline.PlanResult,
        model: RecipeModel,
        graph: TtrpGraph,
        bound: org.tatrman.ttrp.graph.capability.BoundWorld,
        params: Map<String, PlanParam>,
        tier: SqlTier,
        dialect: SqlDialect?,
        splitStorage: Boolean,
        cache: MutableMap<Pair<String, org.tatrman.plan.v1.PlanNode>, RecipePart>,
    ): List<RecipeStatement> {
        if (island.name in RuleDecision.filledByTheRun(model)) return emptyList()

        fun of(i: Island) = islandStatements(i, graph, bound, params, tier, dialect, splitStorage, cache)
        val rules = model.rules?.takeIf { island.name == model.decision } ?: return of(island)
        return listOf(
            RuleDecision.statement(island.name, model, rules, splitStorage) { role ->
                of(requireNotNull(plan.exec).islands.single { it.name == role }).single()
            },
        )
    }

    private fun islandStatements(
        island: Island,
        graph: TtrpGraph,
        bound: org.tatrman.ttrp.graph.capability.BoundWorld,
        params: Map<String, PlanParam>,
        tier: SqlTier,
        dialect: SqlDialect?,
        splitStorage: Boolean = tier == SqlTier.ER,
        cache: MutableMap<Pair<String, org.tatrman.plan.v1.PlanNode>, RecipePart> = HashMap(),
    ): List<RecipeStatement> {
        val container = graph.containers.getValue(island.id)
        val planner =
            SqlTextPlanner(
                graph,
                bound,
                dialect ?: SqlIslandEmitter(bound).dialect(island),
                params,
                fragmentsAsMembers = true,
                tier = tier,
                dropSynthesized = true,
                textKeys = true,
                cutStorage = splitStorage,
                partDialect = dialect,
                partCache = cache,
            )
        return container.declaredPorts
            .filter { it.direction == PortDirection.OUT && it.kind == PortKind.DATA && it.name != "rejects" }
            .map { port ->
                val out = planner.emit(container, port.name)
                RecipeStatement(
                    island.name,
                    port.name,
                    out.sql,
                    out.columns,
                    out.params,
                    planner.parts.values.toList(),
                    planner.storage,
                    planner.storage?.takeIf { splitStorage }?.let { planner.storageEngine(it) },
                )
            }
    }

    /**
     * Every island planned on its own, the ones whose planning fails with why — island name → the emit failure
     * (review-119 M5: `check` and `ttrp/validate` refuse what [plan] refuses, island by island).
     */
    data class Compilation(
        val statements: List<RecipeStatement>,
        val failures: Map<String, org.tatrman.ttrp.emit.TtrpEmitException>,
    )

    fun failures(
        plan: TtrpPipeline.PlanResult,
        skip: Set<String> = emptySet(),
    ): Map<String, org.tatrman.ttrp.emit.TtrpEmitException> = compile(plan, skip).failures

    /** Retain successfully compiled statements so validation and bundling share the same rendering. */
    fun compile(
        plan: TtrpPipeline.PlanResult,
        skip: Set<String> = emptySet(),
    ): Compilation {
        val graph = plan.graph ?: return Compilation(emptyList(), emptyMap())
        val exec = plan.exec ?: return Compilation(emptyList(), emptyMap())
        val bound = plan.bound ?: return Compilation(emptyList(), emptyMap())
        val model = plan.recipe ?: return Compilation(emptyList(), emptyMap())
        val params = params(model, graph)
        val out = LinkedHashMap<String, org.tatrman.ttrp.emit.TtrpEmitException>()
        val compiled = mutableListOf<RecipeStatement>()
        val cache = HashMap<Pair<String, org.tatrman.plan.v1.PlanNode>, RecipePart>()
        for (island in exec.islands.filter { it.name !in skip }) {
            try {
                compiled +=
                    statements(island, plan, model, graph, bound, params, SqlTier.ER, null, true, cache)
            } catch (e: org.tatrman.ttrp.emit.TtrpEmitException) {
                out[island.name] = e
            }
        }
        return Compilation(compiled, out)
    }

    /**
     * Every `:name` the recipe's statements may bind, typed (the plan.v1 surface tag) and indexed: `:as_of` first,
     * then the parameters in `parameters:` order, then any other name the islands read (a value the run binds), by
     * name. A `days`/`working_days` parameter is its count of days. `:as_of`, what is derived from it and a declared
     * parameter always have a value: the checker refuses a parameter without one (`TTRP-REC-021`).
     */
    fun params(
        model: RecipeModel,
        graph: TtrpGraph,
    ): Map<String, PlanParam> {
        val declared = model.parameterDecls.associateBy { it.name }
        val derived = model.derivedParams.map { it.name }
        val names =
            listOf(AS_OF) + model.parameters + derived +
                graph.nodes.values
                    .flatMap { expressionsOf(it) }
                    .flatMap { paramNames(it) }
                    .filter { it != AS_OF && it !in model.parameters && it !in derived }
                    .distinct()
                    .sorted()
        return names.distinct().withIndex().associate { (i, n) ->
            val tag =
                when {
                    n == AS_OF -> "datetime"
                    n in derived -> "datetime"
                    else -> declared[n]?.let { typeTag(it.type) } ?: "text"
                }
            // `n in declared` has to go if a recipe can ever get an empty parameter: its checks for NULL would be lost.
            n to PlanParam(i, tag, alwaysSet = n == AS_OF || n in derived || n in declared)
        }
    }

    /** A `def parameter` type → the plan.v1 surface tag; `days`/`working_days` are counts. */
    fun typeTag(type: String?): String =
        when (ParameterType.checked(type)) {
            ParameterType.INT, ParameterType.DAYS, ParameterType.WORKING_DAYS -> "int"
            ParameterType.DECIMAL -> "decimal"
            ParameterType.DATE -> "date"
            ParameterType.BOOL -> "bool"
            ParameterType.TEXT -> "text"
        }

    private fun expressionsOf(n: Node): List<Expression> =
        when (n) {
            is Filter -> listOfNotNull(n.predicate)
            is Calc -> n.assignments.map { it.value }
            is Project -> n.columns
            is Join -> listOfNotNull(n.on)
            is Aggregate -> n.aggregations.map { it.value } + listOfNotNull(n.having)
            is org.tatrman.ttrp.graph.model.TimeSugar -> n.args.map { it.second }
            else -> emptyList()
        }

    private fun paramNames(e: Expression): List<String> =
        when (e) {
            is ParamRef -> listOf(e.name)
            is org.tatrman.ttrp.expr.DurationParam -> listOf(e.param)
            is FunctionCall -> e.args.flatMap { paramNames(it) }
            is org.tatrman.ttrp.expr.AggregateCall -> e.args.flatMap { paramNames(it) }
            is Cast -> paramNames(e.expr)
            is CaseWhen ->
                e.branches.flatMap { paramNames(it.first) + paramNames(it.second) } +
                    (e.elseExpr?.let { paramNames(it) } ?: emptyList())
            is InList -> paramNames(e.expr) + e.items.flatMap { paramNames(it) }
            is IsNull -> paramNames(e.expr)
            else -> emptyList()
        }
}
