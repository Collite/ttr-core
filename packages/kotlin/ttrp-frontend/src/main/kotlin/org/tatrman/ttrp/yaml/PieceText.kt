// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.ActionsBlock
import org.tatrman.ttrp.ast.AsOf
import org.tatrman.ttrp.ast.ContainerBody
import org.tatrman.ttrp.ast.DecisionDecl
import org.tatrman.ttrp.ast.ElseRoute
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.PackageDecl
import org.tatrman.ttrp.ast.ParamDecl
import org.tatrman.ttrp.ast.ParamDefault
import org.tatrman.ttrp.ast.PerColumn
import org.tatrman.ttrp.ast.PortDecl
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.RuleIf
import org.tatrman.ttrp.ast.RuleOutcome
import org.tatrman.ttrp.ast.RuleSetArg
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.SwitchStmt
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.UsesWorld
import org.tatrman.ttrp.ast.Window
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.ast.WorkflowStep

/** The canonical TTR text of a piece, written from its tree; comments are not in the tree and do not come back. */
internal object PieceText {
    fun write(document: TtrpDocument): String {
        val out = StringBuilder()
        document.statements.forEachIndexed { i, s ->
            val text = statement(s)
            // The lines of a file's head stand together; a block stands apart.
            if (i > 0 && !(isHead(s) && isHead(document.statements[i - 1]))) out.append('\n')
            out.append(text).append('\n')
        }
        return out.toString()
    }

    private fun isHead(s: Statement) = s is PackageDecl || s is UsesWorld || s is ImportDecl || s is ParamDecl

    private fun statement(s: Statement): String =
        when (s) {
            is PackageDecl -> "package ${s.qname.text}"
            is UsesWorld -> "uses world ${quoted(s.world)}"
            is ImportDecl -> "import ${s.qname.text}${if (s.wildcard) ".*" else ""}"
            is SchemaDecl ->
                if (s.columns.isEmpty()) {
                    "def schema ${s.name} { }"
                } else {
                    "def schema ${s.name} { ${s.columns.joinToString(", ") { Spelling.column(it) }} }"
                }
            is ParamDecl -> "param ${s.name}: ${s.type}${s.default?.let { " = ${default(it)}" }.orEmpty()}"
            is RulesDecl -> Lines().apply { rules(s) }.toString()
            is RecipeDecl -> Lines().apply { recipe(s) }.toString()
            is WorkflowDecl -> Lines().apply { workflow(s) }.toString()
            else -> throw NotPrintable("the file holds more than a workflow, a recipe or a rule set")
        }

    fun default(d: ParamDefault): String =
        when (d) {
            is ParamDefault.Builtin -> "@${d.name}"
            is ParamDefault.Literal -> d.text
        }

    /** A text between double quotes, the only kind the keywords of a piece take. */
    private fun quoted(text: String): String {
        if (text.any { it == '"' || it == '\n' || it == '\r' }) {
            throw NotPrintable("a text with a double quote or a line break has no spelling here")
        }
        return "\"$text\""
    }

    private class Lines {
        private val out = StringBuilder()
        private var depth = 0

        override fun toString(): String = out.toString().trimEnd('\n')

        fun line(text: String) {
            out.append("    ".repeat(depth)).append(text).append('\n')
        }

        fun gap() {
            out.append('\n')
        }

        fun block(
            head: String,
            inner: () -> Unit,
        ) {
            line("$head {")
            depth++
            inner()
            depth--
            line("}")
        }

        // ---- rule set --------------------------------------------------------------------

        fun rules(d: RulesDecl) {
            val inputs = d.inputs.joinToString(", ") { "${it.name}: ${if (it.isSet) "set of " else ""}${it.type}" }
            block("rules ${d.name}($inputs)") {
                d.bindings.forEach { line("${it.name} := ${Spelling.expression(it.value)}") }
                d.decisions.forEachIndexed { i, decision ->
                    if (i > 0 || d.bindings.isNotEmpty()) gap()
                    when (decision) {
                        is RuleTable -> table(decision)
                        is RuleIf -> {
                            decision.branches.forEachIndexed { b, (condition, outcome) ->
                                val word = if (b == 0) "if" else "else if"
                                line("$word ${Spelling.expression(condition)} then ${outcome(outcome)}")
                            }
                            line("else ${outcome(decision.otherwise)}")
                        }
                    }
                }
            }
        }

        private fun table(t: RuleTable) =
            block("switch ${t.columns.joinToString("; ") { Spelling.reference(it) }}") {
                t.mode?.let { line("mode: $it") }
                t.rows.forEach { row ->
                    line("case ${row.cells.joinToString("; ") { Spelling.cell(it) }} : ${outcome(row.outcome)}")
                }
                t.otherwise?.let { line("else : ${outcome(it)}") }
            }

        private fun outcome(o: RuleOutcome): String =
            o.route + o.because?.let { " because ${quoted(it)}" }.orEmpty() +
                if (o.values.isEmpty()) {
                    ""
                } else {
                    " set " + o.values.joinToString(", ") { "${it.name} := ${Spelling.expression(it.value)}" }
                }

        // ---- recipe ----------------------------------------------------------------------

        fun recipe(r: RecipeDecl) =
            block("recipe") {
                if (r.key.isNotEmpty()) {
                    val names = r.key.joinToString(", ") { it.text }
                    line("key: ${if (r.key.size == 1) names else "[$names]"}")
                }
                (r.asOf as? AsOf.Instant)?.let { line("as of: ${quoted(it.text)}") }
                if (r.parameters.isNotEmpty()) line("parameters: [${r.parameters.joinToString(", ") { it.text }}]")
                r.document?.let { line("document: ${quoted(it)}") }
                r.protocol?.let { line("protocol: ${it.spelling}") }
                if (r.writeMayFollowTyping) line("write_may_follow_typing: true")
                r.name?.let { line("recipe: $it") }
                r.members.forEach { m ->
                    gap()
                    when (m) {
                        is RoleContainer -> role(m)
                        is DecisionDecl -> decision(m)
                        is ActionsBlock -> block("actions") { m.wirings.forEach { line(Spelling.wiring(it)) } }
                    }
                }
            }

        private fun ports(all: List<PortDecl>) =
            if (all.isEmpty()) "" else "(${all.joinToString(", ") { Spelling.port(it) }})"

        private fun role(c: RoleContainer) {
            val attributes =
                c.onFailureOf?.let { " on failure of $it${if (c.onFailureAbsorbs) " absorbs" else ""}" }.orEmpty() +
                    c.retries?.let { " retries $it" }.orEmpty() + c.window?.let { " ${window(it)}" }.orEmpty()
            val head = "${c.role.keyword} ${c.name}${ports(c.ports)} ${form(c.form)}$attributes"
            body(head, c.body)
        }

        private fun window(w: Window): String {
            val over = w.over ?: throw NotPrintable("a window without what it goes over")
            return "window { by: ${names(w.by)} over: ${Spelling.over(over)} }"
        }

        private fun names(all: List<Name>) = all.joinToString(", ") { it.text }

        private fun form(f: IslandForm): String =
            when (f) {
                is IslandForm.Target -> "target ${f.target.text}"
                is IslandForm.Builtin ->
                    "builtin ${f.capability.text}${f.config?.let { " ${Spelling.config(it)}" }.orEmpty()}"
                is IslandForm.Foreign -> "foreign ${f.language} ${Spelling.grain(f.grain)} schema ${f.schema}"
                is IslandForm.Call -> "call ${f.service.text}${f.grain?.let { " ${Spelling.grain(it)}" }.orEmpty()}"
                is IslandForm.SharedQuery -> "query ${f.query}${per(f.per)}"
                is IslandForm.Given -> "given schema ${f.schema}"
                is IslandForm.Llm -> "llm ${f.call} ${Spelling.grain(f.grain)} (${args(f.args)})"
                is IslandForm.Turn -> "turn ${f.agent.text} ask ${quoted(f.ask)} answer ${f.answerSchema}"
            }

        private fun per(all: List<PerColumn>): String {
            if (all.isEmpty()) return ""
            all.singleOrNull()?.takeIf { it.key == null }?.let { return " per ${it.column}" }
            return " per (${all.joinToString(", ") { "${it.key}: ${it.column}" }})"
        }

        private fun body(
            head: String,
            b: ContainerBody?,
        ) = when (b) {
            null -> line(head)
            is FlowBody -> block(head) { b.statements.forEach { line(Spelling.statement(it)) } }
            is FragmentBody -> {
                val from = b.sourceFile
                if (from != null) line("$head from ${quoted(from)}") else tagged(head, b)
            }
        }

        /** The interior goes back byte for byte; its last line decides where the closing quotes stand. */
        private fun tagged(
            head: String,
            b: FragmentBody,
        ) {
            if (QUOTES in b.sourceText || b.sourceText.endsWith('"')) {
                throw NotPrintable("a tagged text with three double quotes in it has no spelling in TTR")
            }
            line("$head $QUOTES${b.tag}")
            out.append(b.sourceText).append(QUOTES).append('\n')
        }

        private fun decision(d: DecisionDecl) {
            val head = "decision ${d.name}${ports(d.ports)}"
            val written = d.sourceFragment
            val rules = d.rules
            when {
                written != null -> tagged(head, written)
                rules != null -> block(head) { line("rules ${rules.name}(${args(rules.args)})") }
                else ->
                    block(head) {
                        d.statements.forEach { line(Spelling.statement(it)) }
                        d.switch?.let { switch(it) }
                    }
            }
        }

        private fun switch(s: SwitchStmt) =
            block("${Spelling.reference(s.input)} -> switch") {
                s.mode?.let { line("mode: ${it.spelling}") }
                s.routes.forEach { r ->
                    line("${r.name}: ${Spelling.expression(r.condition)}${attributes(r.because, r.detail)}")
                }
                s.elseRoute?.let { line("else: ${elseName(it)}${attributes(it.because, it.detail)}") }
            }

        private fun attributes(
            because: String?,
            detail: List<Name>,
        ): String =
            because?.let { " because: ${quoted(it)}" }.orEmpty() +
                if (detail.isEmpty()) "" else " detail: ${names(detail)}"

        // ---- workflow --------------------------------------------------------------------

        private fun args(all: List<RuleSetArg>) =
            all.joinToString(", ") { "${it.name}: ${Spelling.expression(it.value)}" }

        fun workflow(d: WorkflowDecl) =
            block("workflow ${d.name}") {
                d.headers.forEach { line("${it.kind.spelling}: ${it.value.text}") }
                if (d.headers.isNotEmpty() && d.steps.isNotEmpty()) gap()
                d.steps.forEach { step(it) }
            }

        private fun steps(
            head: String,
            all: List<WorkflowStep>,
        ) = block(head) { all.forEach { step(it) } }

        private fun step(s: WorkflowStep) {
            val named = s.name?.let { "${it.text} := " }.orEmpty()
            when (s) {
                is WorkflowStep.Invoke -> {
                    val settings = if (s.settings.isEmpty()) "" else s.settings.joinToString(", ", " { ", " }")
                    line("$named${s.kind.spelling} ${s.target.text}(${args(s.args)})$settings")
                }
                is WorkflowStep.Let -> line("let ${s.name.text} := ${Spelling.expression(s.value)}")
                is WorkflowStep.If -> {
                    steps("${named}if ${Spelling.expression(s.condition)}", s.then)
                    s.otherwise?.let { steps("else", it) }
                }
                is WorkflowStep.Switch ->
                    block("${named}switch ${Spelling.expression(s.value)}") {
                        s.cases.forEach { steps("case ${Spelling.expression(it.value)}:", it.steps) }
                        s.otherwise?.let { steps("else:", it) }
                    }
                is WorkflowStep.ForEach ->
                    steps("${named}for each ${s.item.text} in ${Spelling.reference(s.over)}", s.steps)
                is WorkflowStep.While -> steps("while ${Spelling.expression(s.condition)}", s.steps)
                is WorkflowStep.Return -> line(if (s.fields.isEmpty()) "return { }" else "return { ${args(s.fields)} }")
                is WorkflowStep.Fail -> line("fail ${quoted(s.message)}")
            }
        }
    }

    fun elseName(e: ElseRoute): String = e.name ?: "none"

    private const val QUOTES = "\"\"\""
}
