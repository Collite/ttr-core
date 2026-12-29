// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.LlmFieldClass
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
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.recipe.ContextInfo
import org.tatrman.ttrp.graph.recipe.LlmContext
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.CheckedRuleSet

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
                rules.all.map { RecipeRuleSet(it.name, it.fingerprint, listsOf(it).ifEmpty { null }) },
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
            val query = index.bindingTarget(entity) as Query
            return RecipeSharedContext(
                c.query,
                c.entity,
                c.per.map { (key, column) -> RecipePer(key, column) },
                fingerprint(query, entity, index),
            )
        }

        /**
         * The query's text, what the entity says of it (its key, its columns and the query's column behind each) and what
         * the query reads itself ([ModelReads]).
         */
        fun fingerprint(
            query: Query,
            entity: Entity,
            index: ModelIndex,
        ): String =
            AutomationFingerprints.sha256(
                buildString {
                    append("ttrp-shared-context/2\n")
                    append("query ${query.qname.name} ${query.sourceLanguage} ${query.dialect ?: ""}\n")
                    append(query.sourceText.trim()).append('\n')
                    append("entity ${entity.qname.name}\n")
                    entity.attributes.forEach { a ->
                        val name = a.qname.name.substringAfterLast('.')
                        val column =
                            index
                                .erToDb(a.qname)
                                .dbQname
                                ?.name
                                ?.substringAfterLast('.') ?: name
                        append("$name ${a.type} ${a.length ?: ""} ${a.precision ?: ""} ")
                        append("${if (a.isKey) "key " else ""}${if (a.nullable) "optional " else ""}<- $column\n")
                    }
                    append(ModelReads(index.snapshot.model).of(query)).append('\n')
                },
            )

        private fun llm(
            c: LlmContext,
            model: RecipeModel,
            automation: AutomationSchema,
        ): RecipeLlmCall {
            val returns = requireNotNull(c.call.returns)
            val row =
                model.contexts
                    .single { it.name == c.island }
                    .row
                    .orEmpty()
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
                    model.keyColumns.map { RecipeLlmColumn(it, type(row[it]?.toString()), "key") } +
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
                        c.row.orEmpty().map { (n, t) -> OutputColumn(n, type(t?.toString())) },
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

        /** A row type as a column type of the manifest. */
        private fun type(t: String?): String =
            when (t?.substringBefore('(')?.lowercase()) {
                "int", "integer", "bigint" -> "int"
                "decimal", "numeric", "number", "float", "double" -> "decimal"
                "date" -> "date"
                "timestamp", "datetime" -> "timestamp"
                "bool", "boolean" -> "bool"
                else -> "text"
            }
    }
}
