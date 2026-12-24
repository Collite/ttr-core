// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.rules.RuleCandidates
import org.tatrman.ttrp.emit.rules.RuleInputBinding
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.emit.sql.EmitColumn
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.graph.recipe.RecipeRuleInput
import org.tatrman.ttrp.graph.recipe.RecipeRules
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.rules.RuleType

/**
 * The island of a decision that names a rule set: one statement, one row per candidate. In a bundle it runs on DuckDB
 * and reads what the islands of the candidates and the contexts returned, each a named part; elsewhere the statements of
 * those islands stand inside it. A context the run fills is a table of its own name.
 */
internal object RuleDecision {
    /** The island's one output. */
    const val PORT = "verdict"

    /** The contexts that have no statement: a given set is handed over, an LLM call's answers are asked for. */
    fun filledByTheRun(model: RecipeModel): Set<String> =
        model.contexts
            .filter { it.kind == "given" || it.kind == "llm" }
            .map { it.name }
            .toSet()

    fun statement(
        island: String,
        model: RecipeModel,
        rules: RecipeRules,
        parts: Boolean,
        read: (role: String) -> RecipeStatement,
    ): RecipeStatement {
        val used = linkedMapOf<String, RecipePart>()
        val params = linkedSetOf<String>()
        val sources = mutableMapOf<String, Pair<String, List<EmitColumn>>>()

        val filled = filledByTheRun(model)
        val contexts = linkedSetOf<String>()

        fun source(role: String) =
            sources.getOrPut(role) {
                if (role in filled) {
                    contexts += role
                    return@getOrPut quoted(role) to emptyList()
                }
                val s = read(role)
                val from =
                    if (parts && s.parts.isEmpty()) {
                        val part = part(role, s)
                        used[part.name] = part
                        quoted(part.name)
                    } else {
                        s.parts.forEach { used[it.name] = it }
                        params += s.params
                        "(\n${s.sql.prependIndent("  ")}\n)"
                    }
                from to s.columns
            }
        val key = model.keyColumns
        val candidates = requireNotNull(model.candidates)
        val (from, columns) = source(candidates)
        val inputs =
            rules.inputs.mapValues { (_, input) ->
                when (input) {
                    is RecipeRuleInput.Parameter -> {
                        params += input.name
                        RuleInputBinding.Value(":${input.name}")
                    }
                    is RecipeRuleInput.Rows ->
                        RuleInputBinding.Rows(source(input.context ?: candidates).first, key, input.columns)
                }
            }
        val out =
            key.map { k -> columns.single { it.name == k }.let { EmitColumn(k, it.type) } } +
                listOf("route", "because").map { EmitColumn(it, "text") } +
                rules.ruleSet.values.map { (name, type) -> EmitColumn(name, tag(type)) } +
                listOf("ttr_refused", "ttr_refused_names", "ttr_explain").map { EmitColumn(it, "text") }
        return RecipeStatement(
            island,
            PORT,
            RuleSetSql.lower(rules.ruleSet, RuleCandidates(from, key), inputs),
            out,
            params.toList(),
            used.values.toList(),
            contexts = contexts.toList(),
        )
    }

    private fun part(
        role: String,
        s: RecipeStatement,
    ): RecipePart {
        val storage = s.storage
        val engine = s.engine
        if (storage == null || engine == null) {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail = "the decision reads `$role`, which reads no storage",
                island = role,
            )
        }
        return RecipePart.of(storage, engine, s.sql, s.columns.map { EmitColumn(it.name, it.type) }, s.params)
    }

    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    private fun tag(t: RuleType): String =
        when (t.column.kind) {
            ColumnType.Kind.BIGINT -> "int"
            ColumnType.Kind.TIMESTAMP -> "datetime"
            else ->
                t.column.kind.name
                    .lowercase()
        }
}
