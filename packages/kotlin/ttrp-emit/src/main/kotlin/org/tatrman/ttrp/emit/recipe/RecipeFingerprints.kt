// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttrp.bundle.RecipeFingerprints
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.explain.NormalizedGraphJson
import org.tatrman.ttrp.graph.model.Calc
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.graph.recipe.RecipeRuleInput
import org.tatrman.ttrp.graph.recipe.SwitchLowering
import java.security.MessageDigest

/**
 * A recipe's three fingerprints. The byte recipe is a contract (the service compares them to the approved ones):
 *
 * - **text** — `sha256` over, each followed by `\n`: the line `ttrp-recipe-text/6`; the recipe's lowered graph as
 *   [NormalizedGraphJson] writes it (canonical: no node ids, no source locations — whitespace and comments never
 *   reach it); one line per windowed context, sorted, `window=<context>|by=a,b|over=<over>`; one line per piece the
 *   recipe names, sorted ([pieces]); the lines `key=…`, `as_of=…`, `mode=…`, `protocol=…`, and
 *   `write_may_follow_typing` when the text says so; then every SQL artifact (direct output, part, combine) but the
 *   lowered rule set, sorted by path, as `path` + `\n` + its text; then what the statements read of the model ([reads]).
 *   The `verdict_reason` the switch lowering wrote
 *   ([RecipeModel.reasonNodes] — those nodes only, never a column of that name elsewhere) is the placeholder `{}` in the
 *   graph the json and the statements are taken from — a `because:` is explanation, not logic. Parameter values never
 *   reach it (statements bind them), nor does the content of a rule set, a shared context or an LLM call: each is
 *   approved on its own fingerprint, and the manifest's `uses` names it.
 * - **values** — `sha256` over `ttrp-recipe-values/1` + `\n`, then per parameter, sorted by name, `name\ttype\tvalue\n`.
 * - **labels** — `sha256` over `ttrp-recipe-labels/1` + `\n`, then per route, sorted by name, `route\tbecause\n`.
 *
 * Every field is escaped: `\` → `\\`, and tab, newline, `|`, `,`, `=` as `\t`, `\n`, `\|`, `\,`, `\=` — no two
 * different recipes write the same bytes. Each is spelled `sha256:<64 hex>`. A recipe with a foreign island has the text
 * of its evidence instead ([ForeignRecipeCompiler]).
 */
object RecipeFingerprints {
    fun of(
        plan: TtrpPipeline.PlanResult,
        model: RecipeModel,
        protocol: String,
        asOf: String,
    ): RecipeFingerprints {
        val values = StringBuilder("ttrp-recipe-values/1\n")
        model.parameterDecls.sortedBy { it.name }.forEach { p ->
            values.append("${esc(p.name)}\t${esc(p.type ?: "")}\t${esc(p.value ?: "")}\n")
        }
        val labels = StringBuilder("ttrp-recipe-labels/1\n")
        model.routes.sortedBy { it.name }.forEach { r -> labels.append("${esc(r.name)}\t${esc(r.because ?: "")}\n") }
        return RecipeFingerprints(text(plan, model, protocol, asOf), sha256(values), sha256(labels))
    }

    private fun text(
        plan: TtrpPipeline.PlanResult,
        model: RecipeModel,
        protocol: String,
        asOf: String,
    ): String {
        val masked = masked(requireNotNull(plan.graph), model.reasonNodes)
        val text = StringBuilder("ttrp-recipe-text/6\n")
        text.append(NormalizedGraphJson.write(masked)).append('\n')
        // a window scopes a set-level context — logic, though no statement spells it
        model.contexts
            .mapNotNull { c ->
                c.window?.let {
                    "window=${esc(c.name)}|by=${it.by.joinToString(",") { b -> esc(b.text) }}|over=${esc(over(it))}"
                }
            }.sorted()
            .forEach { text.append(it).append('\n') }
        pieces(plan, model).sorted().forEach { text.append(it).append('\n') }
        text.append("key=${model.keyAttributes.joinToString(",") { esc(it) }}\n")
        text.append("as_of=${esc(asOf)}\n")
        text.append("mode=${model.mode.spelling}\n")
        text.append("protocol=${esc(protocol)}\n")
        if (model.writeMayFollowTyping) text.append("write_may_follow_typing\n")
        val sqlFiles = linkedMapOf<String, String>()
        val statements =
            RecipeStatements
                .plan(plan.copy(graph = masked))
                .filterNot { model.rules != null && it.island == model.decision }
        statements.forEach { s ->
            sqlFiles[s.file] = s.sql
            s.parts.forEach { p -> sqlFiles[p.file] = p.sql }
        }
        sqlFiles.toSortedMap().forEach { (file, sql) -> text.append("$file\n$sql\n") }
        text.append(reads(plan, model, statements)).append('\n')
        return sha256(text)
    }

    /**
     * What the entities that the recipe loads are bound to, for its statements name entities and their attributes only, and
     * the columns of a table that it loads itself.
     * The entity of a shared context is not among them: it is approved with the context.
     */
    fun reads(
        plan: TtrpPipeline.PlanResult,
        model: RecipeModel,
        statements: List<RecipeStatement>,
    ): String {
        val index = plan.frontendReport?.modelIndex ?: return ""
        val texts = statements.flatMap { s -> listOf(s.sql) + s.parts.map { it.sql } }
        val (entities, tables) =
            ForeignRecipeCompiler.directReads(requireNotNull(plan.graph)).partition { it.startsWith("er.") }
        val loaded = entities.map { it.substringAfterLast('.') }.toSet()
        val shared = model.contexts.mapNotNull { it.shared?.entity }.toSet()
        return ModelReads(index.snapshot.model).of(texts, loaded, apart = shared, tables = tables.toSet())
    }

    /**
     * What the recipe says of the pieces it names, one line each and never their content:
     * `rules=<rule set>|<input>=<context or empty>,<column of the input>,<column read>,…` with `<input>=:<parameter>` for
     * a parameter; `shared=<context>|<query>|<key>=<column>,…`; `given=<context>|<column>=<type>,…`;
     * `llm=<context>|<llm_call>|<rows>|<parameter>=<column>,…`.
     */
    private fun pieces(
        plan: TtrpPipeline.PlanResult,
        model: RecipeModel,
    ): List<String> {
        val given = RecipePieces.of(plan, model).given
        val pairs = { m: Iterable<Pair<String, String>> -> m.joinToString(",") { (a, b) -> "${esc(a)}=${esc(b)}" } }
        return listOfNotNull(
            model.rules?.let { r ->
                "rules=${esc(r.ruleSet.name)}" +
                    r.inputs.toSortedMap().entries.joinToString("") { (name, input) ->
                        when (input) {
                            is RecipeRuleInput.Parameter -> "|${esc(name)}=:${esc(input.name)}"
                            is RecipeRuleInput.Rows ->
                                "|${esc(name)}=${esc(input.context ?: "")}" +
                                    input.columns.toSortedMap().entries.joinToString(
                                        "",
                                    ) { ",${esc(it.key)},${esc(it.value)}" }
                        }
                    }
            },
        ) +
            model.contexts.mapNotNull { c ->
                c.shared?.let { "shared=${esc(c.name)}|${esc(it.query)}|${pairs(it.per)}" }
            } +
            given.map { g -> "given=${esc(g.name)}|${pairs(g.columns.map { it.name to it.type })}" } +
            model.llmCalls.map { c ->
                "llm=${esc(
                    c.island,
                )}|${esc(c.call.qname.name)}|${esc(c.source ?: "")}|${pairs(c.params.toSortedMap().toList())}"
            }
    }

    /** A byte-recipe field: `\\`, tab, newline and the separators `|`, `,`, `=` escaped. */
    private fun esc(s: String): String =
        buildString {
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '\t' -> append("\\t")
                    '\n' -> append("\\n")
                    '|', ',', '=' -> append('\\').append(ch)
                    else -> append(ch)
                }
            }
        }

    /** A window's `over:` as written: `day`, `rows: 5`, `gap: 30 minutes`. */
    private fun over(w: org.tatrman.ttrp.ast.Window): String =
        when (val o = w.over) {
            null -> ""
            is org.tatrman.ttrp.ast.WindowOver.Calendar -> o.unit
            is org.tatrman.ttrp.ast.WindowOver.Rows -> "rows: ${o.count}"
            is org.tatrman.ttrp.ast.WindowOver.Gap -> "gap: ${o.duration.amount} ${o.duration.unit.spelling}"
        }

    /**
     * [graph] with the `verdict_reason` of the switch lowering's route nodes ([reasonNodes]) the placeholder `{}` —
     * the calc's assignment, or the projection's column once normalize made it one (same node id). A `verdict_reason`
     * any other node computes is logic and stays.
     */
    fun masked(
        graph: TtrpGraph,
        reasonNodes: Set<String>,
    ): TtrpGraph {
        val placeholder = { n: org.tatrman.ttrp.ast.SourceLocation -> Literal(LiteralValue.Str("{}"), n) }
        val nodes =
            graph.nodes.mapValues { (id, n) ->
                if (id !in reasonNodes) return@mapValues n
                when (n) {
                    is Calc ->
                        n.copy(
                            assignments =
                                n.assignments.map {
                                    if (it.name ==
                                        SwitchLowering.VERDICT_REASON
                                    ) {
                                        it.copy(value = placeholder(n.location))
                                    } else {
                                        it
                                    }
                                },
                        )
                    is Project ->
                        n.copy(
                            columns =
                                n.columns.mapIndexed { i, c ->
                                    if (n.aliases.getOrNull(i) ==
                                        SwitchLowering.VERDICT_REASON
                                    ) {
                                        placeholder(n.location)
                                    } else {
                                        c
                                    }
                                },
                        )
                    else -> n
                }
            }
        return graph.copy(nodes = nodes)
    }

    private fun sha256(s: CharSequence): String =
        "sha256:" +
            MessageDigest
                .getInstance("SHA-256")
                .digest(s.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
}
