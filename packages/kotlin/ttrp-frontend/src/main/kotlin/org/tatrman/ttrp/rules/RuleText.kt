// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import org.tatrman.ttrp.ast.CellTest
import org.tatrman.ttrp.ast.RuleCell
import org.tatrman.ttrp.ast.RuleIf
import org.tatrman.ttrp.ast.RuleOutcome
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RuleValue
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.expr.ExprText
import java.security.MessageDigest

/**
 * One canonical text per rule set, for its fingerprint: written from the tree, so that spaces, comments and the short
 * forms of a table do not change it, while a name, a value, a reason or the order of the rows does.
 */
internal object RuleText {
    fun fingerprint(
        decl: RulesDecl,
        schemas: Map<String, Map<String, RuleType>>,
        uses: Map<String, String>,
    ): String {
        val text =
            buildString {
                appendLine(render(decl))
                schemas.toSortedMap().forEach { (name, columns) ->
                    appendLine("schema $name { ${columns.entries.joinToString(", ") { "${it.key}: ${it.value}" }} }")
                }
                uses.toSortedMap().forEach { (name, fingerprint) -> appendLine("uses $name $fingerprint") }
            }
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }
    }

    fun render(d: RulesDecl): String =
        buildString {
            val inputs = d.inputs.joinToString(", ") { "${it.name}: ${if (it.isSet) "set of " else ""}${it.type}" }
            appendLine("rules ${d.name}($inputs) {")
            d.bindings.forEach { appendLine(value(it)) }
            for (decision in d.decisions) {
                when (decision) {
                    is RuleTable -> table(decision)
                    is RuleIf -> {
                        decision.branches.forEach { (c, o) ->
                            appendLine("if ${ExprText.render(c)} then ${outcome(o)}")
                        }
                        appendLine("else ${outcome(decision.otherwise)}")
                    }
                }
            }
            append("}")
        }

    private fun StringBuilder.table(t: RuleTable) {
        appendLine("switch ${t.columns.joinToString("; ") { it.parts.joinToString(".") }}")
        appendLine("mode: ${t.mode ?: RuleMode.EXCLUSIVE.spelling}")
        t.rows.forEach { row ->
            appendLine("case ${row.cells.joinToString("; ") { cell(it) }}: ${outcome(row.outcome)}")
        }
        t.otherwise?.let { appendLine("else: ${outcome(it)}") }
    }

    private fun value(v: RuleValue): String = "${v.name} := ${ExprText.render(v.value)}"

    private fun outcome(o: RuleOutcome): String =
        o.route + (o.because?.let { " because \"$it\"" } ?: "") +
            (if (o.values.isEmpty()) "" else " set " + o.values.joinToString(", ") { value(it) })

    private fun cell(c: RuleCell): String = if (c.tests.isEmpty()) "-" else c.tests.joinToString(", ") { test(it) }

    fun test(t: CellTest): String =
        when (t) {
            is CellTest.Compare -> (if (t.op == "=") "" else t.op + " ") + ExprText.render(t.value)
            is CellTest.Missing -> "null"
            is CellTest.Not -> "not(${t.tests.joinToString(", ") { test(it) }})"
            is CellTest.Range ->
                (if (t.fromIncluded) "[" else "(") + ExprText.render(t.from) + ".." + ExprText.render(t.to) +
                    (if (t.toIncluded) "]" else ")")
        }
}
