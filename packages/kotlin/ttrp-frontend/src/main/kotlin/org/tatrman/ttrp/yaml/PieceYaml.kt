// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.ActionsBlock
import org.tatrman.ttrp.ast.AsOf
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.ConfigBlock
import org.tatrman.ttrp.ast.ContainerBody
import org.tatrman.ttrp.ast.DecisionDecl
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.PackageDecl
import org.tatrman.ttrp.ast.ParamDecl
import org.tatrman.ttrp.ast.PerColumn
import org.tatrman.ttrp.ast.PortDecl
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.RuleIf
import org.tatrman.ttrp.ast.RuleOutcome
import org.tatrman.ttrp.ast.RuleSetArg
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RuleValue
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.UsesWorld
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.ast.WorkflowStep
import org.tatrman.ttrp.yaml.YamlText.Short

/** The canonical YAML of a piece, written from its tree; [PieceYamlReader] reads it back as the same tree. */
internal object PieceYaml {
    fun write(document: TtrpDocument): String = YamlText.write(file(document))

    private fun file(document: TtrpDocument): Map<String, Any> =
        entries {
            val statements = document.statements
            statements.filterIsInstance<PackageDecl>().forEach { put("package", it.qname.text) }
            statements.filterIsInstance<UsesWorld>().forEach { put("uses world", it.world) }
            val imports = statements.filterIsInstance<ImportDecl>()
            if (imports.isNotEmpty()) put("import", imports.map { it.qname.text + if (it.wildcard) ".*" else "" })
            for (s in statements) {
                when (s) {
                    is PackageDecl, is UsesWorld, is ImportDecl -> Unit
                    is SchemaDecl ->
                        put(
                            "def schema ${s.name}",
                            entries { s.columns.forEach { put(it.name, it.type) } },
                        )
                    is ParamDecl ->
                        put(
                            "param ${s.name}",
                            entries {
                                put("type", s.type)
                                s.default?.let { put("default", PieceText.default(it)) }
                            },
                        )
                    is RulesDecl -> put("rules ${s.name}", rules(s))
                    is RecipeDecl -> put("recipe", recipe(s))
                    is WorkflowDecl -> put("workflow ${s.name}", workflow(s))
                    else -> throw NotPrintable("the file holds more than a workflow, a recipe or a rule set")
                }
            }
        }

    /** A map in the order it is written; a key twice has no spelling in YAML. */
    private class Entries {
        val all = linkedMapOf<String, Any>()

        fun put(
            key: String,
            value: Any,
        ) {
            if (all.put(key, value) != null) throw NotPrintable("`$key` stands twice, which YAML cannot hold")
        }
    }

    private fun entries(fill: Entries.() -> Unit): Map<String, Any> = Entries().apply(fill).all

    // ---- rule set ------------------------------------------------------------------------

    private fun rules(d: RulesDecl) =
        entries {
            if (d.inputs.isNotEmpty()) {
                put(
                    "inputs",
                    entries { d.inputs.forEach { put(it.name, (if (it.isSet) "set of " else "") + it.type) } },
                )
            }
            if (d.bindings.isNotEmpty()) put("values", values(d.bindings))
            for (decision in d.decisions) {
                when (decision) {
                    is RuleTable -> {
                        put("switch", Short(decision.columns.map { Spelling.reference(it) }))
                        decision.mode?.let { put("mode", it) }
                        put(
                            "cases",
                            decision.rows.map { row ->
                                entries {
                                    put("case", Short(row.cells.map { Spelling.cell(it) }))
                                    outcome(row.outcome)
                                }
                            },
                        )
                        decision.otherwise?.let { put("else", entries { outcome(it) }) }
                    }
                    is RuleIf -> {
                        put(
                            "if",
                            decision.branches.map { (condition, outcome) ->
                                entries {
                                    put("if", Spelling.expression(condition))
                                    outcome(outcome)
                                }
                            },
                        )
                        put("else", entries { outcome(decision.otherwise) })
                    }
                }
            }
        }

    private fun values(all: List<RuleValue>) = entries { all.forEach { put(it.name, Spelling.expression(it.value)) } }

    private fun Entries.outcome(o: RuleOutcome) {
        put("then", o.route)
        o.because?.let { put("because", it) }
        if (o.values.isNotEmpty()) put("set", values(o.values))
    }

    // ---- recipe --------------------------------------------------------------------------

    private fun recipe(r: RecipeDecl) =
        entries {
            if (r.key.isNotEmpty()) put("key", Short(r.key.map { it.text }))
            (r.asOf as? AsOf.Instant)?.let { put("as of", it.text) }
            if (r.parameters.isNotEmpty()) put("parameters", names(r.parameters))
            r.document?.let { put("document", it) }
            r.protocol?.let { put("protocol", it.spelling) }
            if (r.writeMayFollowTyping) put("write_may_follow_typing", true)
            r.name?.let { put("recipe", it) }
            for (m in r.members) {
                when (m) {
                    is RoleContainer -> put("${m.role.keyword} ${m.name}", role(m))
                    is DecisionDecl -> put("decision ${m.name}", decision(m))
                    is ActionsBlock -> put("actions", m.wirings.map { Spelling.wiring(it) })
                }
            }
        }

    private fun names(all: List<Name>) = Short(all.map { it.text })

    private fun Entries.ports(all: List<PortDecl>) {
        if (all.isNotEmpty()) put("ports", Short(all.map { Spelling.port(it) }))
    }

    private fun role(c: RoleContainer) =
        entries {
            ports(c.ports)
            form(c.form)
            c.onFailureOf?.let { put("on failure of", it) }
            if (c.onFailureAbsorbs) put("absorbs", true)
            c.retries?.let { put("retries", it) }
            c.window?.let { w ->
                val over = w.over ?: throw NotPrintable("a window without what it goes over")
                put(
                    "window",
                    entries {
                        put("by", names(w.by))
                        put("over", Spelling.over(over))
                    },
                )
            }
            c.body?.let { body(it) }
        }

    private fun Entries.form(f: IslandForm) {
        when (f) {
            is IslandForm.Target -> put("target", f.target.text)
            is IslandForm.Builtin -> {
                put("builtin", f.capability.text)
                f.config?.let { put("config", config(it)) }
            }
            is IslandForm.Foreign -> {
                put("foreign", f.language)
                put("grain", Spelling.grain(f.grain))
                put("schema", f.schema)
            }
            is IslandForm.Call -> {
                put("call", f.service.text)
                f.grain?.let { put("grain", Spelling.grain(it)) }
            }
            is IslandForm.SharedQuery -> {
                put("query", f.query)
                if (f.per.isNotEmpty()) put("per", per(f.per))
            }
            is IslandForm.Given -> put("given schema", f.schema)
            is IslandForm.Llm -> {
                put("llm ${f.call}", args(f.args))
                put("grain", Spelling.grain(f.grain))
            }
            is IslandForm.Turn -> {
                put("turn", f.agent.text)
                put("ask", f.ask)
                put("answer", f.answerSchema)
            }
        }
    }

    private fun per(all: List<PerColumn>): Any =
        all.singleOrNull()?.takeIf { it.key == null }?.column
            ?: entries { all.forEach { put(it.key ?: throw NotPrintable("a column bound to nothing"), it.column) } }

    private fun config(c: ConfigBlock) =
        entries {
            c.entries.forEach { e ->
                when (e) {
                    is GroupByEntry -> put("group by", Short(e.keys))
                    is AssignEntry -> put(e.name, Spelling.expression(e.value))
                }
            }
        }

    private fun Entries.body(b: ContainerBody) {
        when (b) {
            is FlowBody -> put("statements", b.statements.map { Spelling.statement(it) })
            is FragmentBody -> tagged(b)
        }
    }

    private fun Entries.tagged(b: FragmentBody) {
        val from = b.sourceFile
        when {
            from != null -> put("from", from)
            b.tag in TAGS -> put(b.tag, b.sourceText)
            else -> throw NotPrintable("a text tagged `${b.tag}` has no key in YAML")
        }
    }

    private fun decision(d: DecisionDecl) =
        entries {
            ports(d.ports)
            val written = d.sourceFragment
            val rules = d.rules
            when {
                written != null -> tagged(written)
                rules != null -> put("rules ${rules.name}", args(rules.args))
                else -> {
                    if (d.statements.isNotEmpty()) put("statements", d.statements.map { Spelling.statement(it) })
                    d.switch?.let { s ->
                        put("switch", Spelling.reference(s.input))
                        s.mode?.let { put("mode", it.spelling) }
                        put(
                            "routes",
                            s.routes.map { r ->
                                entries {
                                    put("route", r.name)
                                    put("when", Spelling.expression(r.condition))
                                    attributes(r.because, r.detail)
                                }
                            },
                        )
                        s.elseRoute?.let { e ->
                            put(
                                "else",
                                entries {
                                    put("route", PieceText.elseName(e))
                                    attributes(e.because, e.detail)
                                },
                            )
                        }
                    }
                }
            }
        }

    private fun Entries.attributes(
        because: String?,
        detail: List<Name>,
    ) {
        because?.let { put("because", it) }
        if (detail.isNotEmpty()) put("detail", names(detail))
    }

    // ---- workflow ------------------------------------------------------------------------

    private fun args(all: List<RuleSetArg>) = entries { all.forEach { put(it.name, Spelling.expression(it.value)) } }

    private fun workflow(d: WorkflowDecl) =
        entries {
            d.headers.forEach { put(it.kind.spelling, it.value.text) }
            put("steps", steps(d.steps))
        }

    private fun steps(all: List<WorkflowStep>): List<Any> = all.map { step(it) }

    private fun step(s: WorkflowStep) =
        entries {
            if (s !is WorkflowStep.Let) s.name?.let { put("name", it.text) }
            when (s) {
                is WorkflowStep.Invoke -> {
                    put("${s.kind.spelling} ${s.target.text}", args(s.args))
                    if (s.settings.isNotEmpty()) {
                        val settings = entries { s.settings.forEach { put(it.name.text, it.value()) } }
                        put("settings", settings)
                    }
                }
                is WorkflowStep.Let -> put("let ${s.name.text}", Spelling.expression(s.value))
                is WorkflowStep.If -> {
                    put("if", Spelling.expression(s.condition))
                    put("steps", steps(s.then))
                    s.otherwise?.let { put("else", steps(it)) }
                }
                is WorkflowStep.Switch -> {
                    put("switch", Spelling.expression(s.value))
                    put(
                        "cases",
                        s.cases.map { c ->
                            entries {
                                put("case", Spelling.expression(c.value))
                                put("steps", steps(c.steps))
                            }
                        },
                    )
                    s.otherwise?.let { put("else", steps(it)) }
                }
                is WorkflowStep.ForEach -> {
                    put("for each", s.item.text)
                    put("in", Spelling.reference(s.over))
                    put("steps", steps(s.steps))
                }
                is WorkflowStep.While -> {
                    put("while", Spelling.expression(s.condition))
                    put("steps", steps(s.steps))
                }
                is WorkflowStep.Return -> put("return", args(s.fields))
                is WorkflowStep.Fail -> put("fail", s.message)
            }
        }

    private fun org.tatrman.ttrp.ast.StepSetting.value(): String = listOfNotNull(amount, word).joinToString(" ")
}
