// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.workflow

import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttrp.ast.RuleSetArg
import org.tatrman.ttrp.ast.StepSetting
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.ast.WorkflowHeaderKind
import org.tatrman.ttrp.ast.WorkflowStep
import org.tatrman.ttrp.expr.ExprText

/**
 * One canonical text per workflow, for its fingerprint and for a reader: written from the tree, so that spaces,
 * comments and the order of the arguments do not change it, while a name, a value or the order of the steps does.
 */
object WorkflowText {
    /** What `llm:` is when the text does not say it. */
    const val LLM_DEFAULT = "closed_static_list"

    fun render(d: WorkflowDecl): String =
        buildString {
            appendLine("workflow ${d.name} {")
            appendLine("    request: ${d.header(WorkflowHeaderKind.REQUEST)?.text}")
            appendLine("    result: ${d.header(WorkflowHeaderKind.RESULT)?.text}")
            appendLine("    llm: ${d.header(WorkflowHeaderKind.LLM)?.text ?: LLM_DEFAULT}")
            steps(d.steps, 1)
            append("}")
        }

    private fun StringBuilder.steps(
        steps: List<WorkflowStep>,
        depth: Int,
    ) = steps.forEach { step(it, depth) }

    private fun StringBuilder.step(
        s: WorkflowStep,
        depth: Int,
    ) {
        val pad = "    ".repeat(depth)
        val named = s.name?.let { "${it.text} := " } ?: ""

        fun block(
            head: String,
            steps: List<WorkflowStep>,
            at: String = pad,
        ) {
            appendLine("$at$head {")
            steps(steps, at.length / 4 + 1)
            appendLine("$at}")
        }
        when (s) {
            is WorkflowStep.Invoke ->
                appendLine(
                    "$pad$named${s.kind.spelling} ${s.target.text}(${args(s.args)})${settings(s.settings)}",
                )
            is WorkflowStep.Let -> appendLine("${pad}let ${s.name.text} := ${ExprText.render(s.value)}")
            is WorkflowStep.If -> {
                block("${named}if ${ExprText.render(s.condition)}", s.then)
                s.otherwise?.takeIf { it.isNotEmpty() }?.let { block("else", it) }
            }
            is WorkflowStep.Switch -> {
                appendLine("$pad${named}switch ${ExprText.render(s.value)} {")
                s.cases.forEach { block("case ${ExprText.render(it.value)}:", it.steps, "$pad    ") }
                s.otherwise?.takeIf { it.isNotEmpty() }?.let { block("else:", it, "$pad    ") }
                appendLine("$pad}")
            }
            is WorkflowStep.ForEach ->
                block("${named}for each ${s.item.text} in ${s.over.parts.joinToString(".")}", s.steps)
            is WorkflowStep.While -> block("while ${ExprText.render(s.condition)}", s.steps)
            is WorkflowStep.Return -> appendLine("${pad}return { ${args(s.fields)} }")
            is WorkflowStep.Fail -> appendLine("${pad}fail ${JsonPrimitive(s.message)}")
        }
    }

    private fun settings(all: List<StepSetting>) =
        if (all.isEmpty()) "" else all.sortedBy { it.name.text }.joinToString(", ", " { ", " }")

    private fun args(args: List<RuleSetArg>) =
        args.sortedBy { it.name }.joinToString(", ") { "${it.name}: ${ExprText.render(it.value)}" }
}
