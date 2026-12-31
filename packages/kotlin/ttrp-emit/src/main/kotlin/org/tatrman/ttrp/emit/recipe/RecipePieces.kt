// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.bundle.NamedFingerprint
import org.tatrman.ttrp.bundle.OutputColumn
import org.tatrman.ttrp.bundle.RecipeDecision
import org.tatrman.ttrp.bundle.RecipeGiven
import org.tatrman.ttrp.bundle.RecipeLlmCall
import org.tatrman.ttrp.bundle.RecipeLlmColumn
import org.tatrman.ttrp.bundle.RecipeLlmInput
import org.tatrman.ttrp.bundle.RecipeLlmOutput
import org.tatrman.ttrp.bundle.RecipeLlmParam
import org.tatrman.ttrp.bundle.RecipePer
import org.tatrman.ttrp.bundle.RecipeRuleSet
import org.tatrman.ttrp.bundle.RecipeSharedContext
import org.tatrman.ttrp.bundle.UsedPiece
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.recipe.ContextInfo
import org.tatrman.ttrp.graph.recipe.LlmContext
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleType

/** The pieces a recipe names, as its manifest records them: each approved on its own fingerprint, not the recipe's. */
class RecipePieces private constructor(
    val decision: RecipeDecision?,
    val shared: Map<String, RecipeSharedContext>,
    val llmCalls: List<RecipeLlmCall>,
    val given: List<RecipeGiven>,
    val uses: List<UsedPiece>,
) {
    companion object {
        fun of(
            plan: TtrpPipeline.PlanResult,
            model: RecipeModel,
        ): RecipePieces {
            val index = requireNotNull(plan.frontendReport?.modelIndex) { "a recipe compiles against a model" }
            val automation = AutomationSchema(index.automationAll().associateBy { it.qname })
            val shared =
                model.contexts
                    .mapNotNull { c -> c.shared?.let { c.name to shared(it, index) } }
                    .toMap()
            val calls = model.llmCalls.map { llm(it, model, automation) }
            val given = given(plan, model)
            val uses =
                model.rules
                    ?.all
                    .orEmpty()
                    .map { UsedPiece("rule_set", it.name, it.fingerprint) } +
                    shared.values.map { UsedPiece("context", it.query, it.fingerprint) } +
                    calls.map { UsedPiece("llm_call", it.llmCall.name, it.llmCall.fingerprint) } +
                    lists(model, automation).map { UsedPiece(it.kind, it.qname.name, AutomationFingerprints.list(it)) }
            return RecipePieces(
                decision(model),
                shared,
                calls,
                given,
                uses.distinct().sortedWith(compareBy({ it.kind }, { it.name })),
            )
        }

        private fun decision(model: RecipeModel): RecipeDecision? {
            val name = model.decision ?: return null
            val rules =
                model.rules
                    ?: return RecipeDecision(
                        emptyList(),
                        explain = false,
                        mode = mapOf(name to if (model.switchMode == "overlapping") "all" else "exclusive"),
                    )
            return RecipeDecision(
                rules.all.map {
                    RecipeRuleSet(it.name, it.fingerprint, listsOf(it).ifEmpty { null }, RuleSetTable.of(it))
                },
                engine = "duckdb",
                explain = true,
                mode = rules.all.associate { it.name to it.mode.spelling },
            )
        }

        private fun shared(
            c: org.tatrman.ttrp.ast.SharedContext,
            index: ModelIndex,
        ): RecipeSharedContext {
            val entity =
                index.objectsByQname.values
                    .filterIsInstance<Entity>()
                    .single { it.qname.name == c.entity && (index.bindingTarget(it) as? Query)?.qname?.name == c.query }
            return RecipeSharedContext(
                c.query,
                c.entity,
                c.per.map { (key, column) -> RecipePer(key, column) },
                fingerprint(entity, index.snapshot.model),
            )
        }

        /**
         * The entity with every attribute, the query's column behind each and the condition of its binding; the query; and
         * what these read themselves ([ModelReads]).
         */
        fun fingerprint(
            entity: Entity,
            model: Model,
        ): String = AutomationFingerprints.sha256("ttrp-shared-context/2\n${ModelReads(model).of(entity)}\n")

        private fun llm(
            c: LlmContext,
            model: RecipeModel,
            automation: AutomationSchema,
        ): RecipeLlmCall {
            val returns = requireNotNull(c.call.returns)
            return RecipeLlmCall(
                c.island,
                NamedFingerprint(c.call.qname.name, AutomationFingerprints.llmCall(c.call, automation)),
                LlmSchema.of(
                    c.call,
                    { automation.named<AutomationClosedList>(it, c.call) },
                    { automation.named<AutomationTemplateList>(it, c.call) },
                ),
                RecipeLlmInput(
                    requireNotNull(c.source ?: model.candidates),
                    c.params.map { (name, column) -> RecipeLlmParam(name, column, c.call.params.getValue(name)) },
                ),
                RecipeLlmOutput(
                    returns.rows,
                    // The rows of the run have the key's own type; where nothing says it here, it is a text.
                    model.keyColumns.map { k -> RecipeLlmColumn(k, c.keys[k]?.let { type(k, it) } ?: "text", "key") } +
                        returns.fields.map { (name, f) ->
                            val of =
                                when (f) {
                                    is LlmFieldClass.ClosedList -> "closed"
                                    is LlmFieldClass.TemplateList -> "templated"
                                    LlmFieldClass.FreeText -> "free"
                                }
                            RecipeLlmColumn(name, "text", of)
                        },
                ),
            )
        }

        private fun given(
            plan: TtrpPipeline.PlanResult,
            model: RecipeModel,
        ): List<RecipeGiven> {
            val forms =
                plan.frontendReport
                    ?.document
                    ?.statements
                    .orEmpty()
                    .filterIsInstance<RecipeDecl>()
                    .flatMap { it.contexts }
                    .associate { it.name to it.form }
            return model.contexts.mapNotNull { c: ContextInfo ->
                (forms[c.name] as? IslandForm.Given)?.let { form ->
                    RecipeGiven(
                        c.name,
                        form.schema,
                        c.row.orEmpty().map { (n, t) -> OutputColumn(n, type(n, t)) },
                    )
                }
            }
        }

        /** The lists that a call of the recipe answers from, and those that an input of its rule sets is an item of. */
        private fun lists(
            model: RecipeModel,
            automation: AutomationSchema,
        ): List<AutomationObject> {
            val answered =
                model.llmCalls.flatMap { c ->
                    c.fields.values.mapNotNull { f ->
                        when (f) {
                            is LlmFieldClass.ClosedList -> automation.named<AutomationClosedList>(f.name, c.call)
                            is LlmFieldClass.TemplateList -> automation.named<AutomationTemplateList>(f.name, c.call)
                            LlmFieldClass.FreeText -> null
                        }
                    }
                }
            val asked =
                model.rules
                    ?.all
                    .orEmpty()
                    .flatMap { listsOf(it).values }
                    .map { automation.named<AutomationClosedList>(it, null) }
            return (answered + asked).distinctBy { it.qname }
        }

        /** The closed list that each input of [rules], or a column of it, is an item of. */
        private fun listsOf(rules: CheckedRuleSet): Map<String, String> =
            rules.inputs
                .flatMap { i ->
                    listOf(i.name to i.type) + i.columns.orEmpty().map { (column, type) -> "${i.name}.$column" to type }
                }.mapNotNull { (name, type) -> type?.closedList?.let { name to it } }
                .toMap()

        private inline fun <reified T : AutomationObject> AutomationSchema.named(
            name: String,
            near: AutomationObject?,
        ): T {
            val found = objects.values.filterIsInstance<T>().filter { it.qname.name == name }
            return found.firstOrNull { it.qname.`package` == near?.qname?.`package` } ?: found.first()
        }

        /** The type of a row's [column] as the manifest says it. A float is a `decimal` there. */
        private fun type(
            column: String,
            t: TtrpType?,
        ): String {
            val known = requireNotNull(t?.let { RuleType.of(it) }) { "the column '$column' is of no known type" }
            return when (known.column.kind) {
                ColumnType.Kind.BIGINT -> "int"
                ColumnType.Kind.DECIMAL, ColumnType.Kind.FLOAT -> "decimal"
                ColumnType.Kind.TEXT, ColumnType.Kind.BOOL, ColumnType.Kind.DATE, ColumnType.Kind.TIMESTAMP ->
                    known.column.kind.name
                        .lowercase()
                else -> error("a rule set has no type ${known.column.kind}")
            }
        }
    }
}
