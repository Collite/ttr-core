// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttrp.ast.Grain
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.rules.RuleType

/** A context that asks an LLM: one call per row of [source], or of the candidates when it is null. */
data class LlmContext(
    val island: String,
    val call: AutomationLlmCall,
    /** The `in` port the rows come by. */
    val port: String,
    val source: String?,
    /** The call's parameter → the column it is filled from. */
    val params: Map<String, String>,
    /** The recipe's key → its type; without a key whose type nothing says. */
    val keys: Map<String, TtrpType>,
) {
    /** The answer's fields, each with its class: what may be read of it depends on that. */
    val fields: Map<String, LlmFieldClass> get() = call.returns?.fields.orEmpty()
}

/**
 * Connects the contexts of the form `llm <def llm_call> per candidate (…)` (TTRP-REC-107), and holds what a decision
 * reads of their answers to its class: free text is no input of a rule set (TTRP-REC-108), and a recipe that lets a
 * write follow its typing decides on items of closed lists only (TTRP-REC-109).
 */
internal class LlmCalls(
    private val recipe: RecipeDecl,
    private val calls: List<AutomationLlmCall>,
    private val keyColumns: List<String>,
    private val candidatesRow: Row?,
    private val contexts: List<ContextInfo>,
    /** Why nobody can be asked for an answer of a call; null when nothing is wrong with it. */
    private val wrong: (AutomationLlmCall) -> String? = { null },
) {
    val diagnostics = mutableListOf<TtrpDiagnostic>()

    private val roles = recipe.contexts.filter { it.form is IslandForm.Llm }

    fun check(): List<LlmContext> = roles.mapNotNull { connect(it, it.form as IslandForm.Llm) }

    private fun connect(
        role: RoleContainer,
        form: IslandForm.Llm,
    ): LlmContext? {
        val before = diagnostics.size
        val call = calls.firstOrNull { it.qname.name == form.call }
        if (call == null) {
            fail("no `def llm_call` of the imports is named `${form.call}`", form.location)
            return null
        }
        wrong(call)?.let { fail("`${form.call}` cannot be asked — $it", form.location) }
        if (form.grain != Grain.PER_CANDIDATE) {
            fail("`${role.name}` asks once per row; write `llm ${form.call} per candidate`", form.location)
        }
        if (role.body != null) {
            fail("`${role.name}` is the answer of `${form.call}` and has no text of its own", role.location)
        }
        for (reader in readers(role)) {
            fail(
                "`$reader` reads the answers `${role.name}`; only a decision that names a rule set does",
                role.location,
            )
        }
        val port = role.ports.filter { it.kind == PortKind.IN }.singleOrNull()
        if (port == null) {
            fail("`${role.name}` asks for the rows of one `in` port", role.location)
            return null
        }
        val source = port.name.takeIf { n -> recipe.contexts.any { it.name == n } }
        val fields =
            call.returns
                ?.fields
                .orEmpty()
                .keys
        fields.firstOrNull { f -> keyColumns.any { it.equals(f, ignoreCase = true) } }?.let {
            fail(
                "`${form.call}` answers a field `$it`, the name of the recipe's key, which each answer carries too",
                form.location,
            )
        }
        val asked = source?.let { s -> contexts.firstOrNull { it.name == s } ?: return null }
        val row = (if (asked == null) candidatesRow else asked.row) ?: return null
        val lacking = keyColumns.filter { it !in row }
        if (asked != null && (asked.contextClass != ContextClass.PER_CANDIDATE || lacking.isNotEmpty())) {
            val names = lacking.joinToString(", ") { "`$it`" }
            val why = if (lacking.isEmpty()) "are not per candidate" else "have no key column $names"
            fail(
                "`${role.name}` asks for the rows of `$source`, which $why, so no answer says whose it is",
                role.location,
            )
        }
        // The key names no import, so its attribute may not be found: then the rows say its type, if anything does.
        val answered = contexts.firstOrNull { it.name == role.name }?.row.orEmpty()
        val keys =
            keyColumns
                .mapNotNull { key -> (answered[key] ?: row[key])?.let { key to it } }
                .toMap()
        for ((key, type) in keys) {
            if (RuleType.of(type) != null) continue
            fail(
                "the key `$key`, which each answer carries, has the type `${type.canonical}`, " +
                    "which a recipe does not take",
                form.location,
            )
        }
        val params = params(form, call, port.name, row)
        return LlmContext(role.name, call, port.name, source, params, keys).takeIf { diagnostics.size == before }
    }

    private fun readers(role: RoleContainer): List<String> =
        recipe.contexts.filter { c -> c.ports.any { it.name == role.name } }.map { it.name } +
            recipe.decisions
                .filter { d -> d.rules == null && d.ports.any { it.name == role.name } }
                .map { it.name }

    private fun params(
        form: IslandForm.Llm,
        call: AutomationLlmCall,
        port: String,
        row: Row,
    ): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for ((name, args) in form.args.groupBy { it.name }) {
            if (name !in call.params) fail("`${form.call}` has no parameter `$name`", args.first().location)
            args.drop(1).forEach { fail("the parameter `$name` of `${form.call}` is bound twice", it.location) }
        }
        for ((name, type) in call.params) {
            val arg = form.args.firstOrNull { it.name == name }
            if (arg == null) {
                fail("nothing is bound to the parameter `$name` of `${form.call}`", form.location)
                continue
            }
            val value = arg.value as? ColumnRef
            val wanted = TtrpType.parse(type)
            when {
                value == null || value.port != port ->
                    fail(
                        "`$name` is given `${ExprText.render(
                            arg.value,
                        )}`; it takes a column of the port: `$port.<column>`",
                        arg.location,
                    )
                value.column !in row ->
                    fail(
                        "`$name` is given `$port.${value.column}`, and the rows of `$port` have no such column",
                        arg.location,
                    )
                !fits(row[value.column], wanted) ->
                    fail(
                        "`$name` is `$type`, and `$port.${value.column}` is " +
                            (row[value.column]?.let { ColumnType.spelled(it) } ?: "of no known type") +
                            toWhole(row[value.column], wanted),
                        arg.location,
                    )
                else -> out[name] = value.column
            }
        }
        return out
    }

    /** How a number with a point becomes a whole one: in the recipe, where its text says which way it is rounded. */
    private fun toWhole(
        given: TtrpType?,
        wanted: TtrpType,
    ): String {
        val number = given?.let { ColumnType.plain(it).kind } == TtrpType.Kind.NUMERIC
        if (wanted != TtrpType.Integer || !number) return ""
        return "; round and cast it in the recipe, `cast(round(…) as int)`"
    }

    /**
     * A parameter has one of six plain types. An `int` takes whole numbers alone, for any other would be cut; that goes
     * for a `decimal` without digits after the point too.
     */
    private fun fits(
        given: TtrpType?,
        wanted: TtrpType,
    ): Boolean {
        val from = ColumnType.plain(given ?: return false)
        return if (wanted == TtrpType.Integer) from == wanted else from.kind == wanted.kind
    }

    /** What [rules] reads of the answers of [contexts]. */
    fun decided(
        contexts: List<LlmContext>,
        rules: RecipeRules,
    ) {
        val call = recipe.decisions.firstOrNull()?.rules ?: return
        val byIsland = contexts.associateBy { it.island }
        for ((input, bound) in rules.inputs) {
            val rows = bound as? RecipeRuleInput.Rows ?: continue
            val source = byIsland[rows.context] ?: continue
            val at = call.args.firstOrNull { it.name == input }?.location ?: call.location
            for (column in rows.columns.values) {
                val field = "`$column` of `${source.island}`"
                when (source.fields[column]) {
                    LlmFieldClass.FreeText ->
                        error(
                            TtrpDiagnosticId.REC_108,
                            "$field is free text that an LLM wrote; no rule set reads it, and `$input` of `${call.name}` is given it",
                            at,
                        )
                    is LlmFieldClass.TemplateList ->
                        if (recipe.writeMayFollowTyping) {
                            error(
                                TtrpDiagnosticId.REC_109,
                                "the recipe says `write_may_follow_typing: true`, and `${call.name}` reads $field, " +
                                    "a template and no item of a closed list",
                                at,
                            )
                        }
                    is LlmFieldClass.ClosedList, null -> Unit
                }
            }
        }
    }

    private fun fail(
        message: String,
        at: SourceLocation,
    ) = error(TtrpDiagnosticId.REC_107, message, at)

    private fun error(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
    ) {
        diagnostics += TtrpDiagnostic(id, Severity.ERROR, message, at)
    }
}
