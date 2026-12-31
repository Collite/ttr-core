// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import org.tatrman.ttrp.ast.RuleIf
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RuleValue
import org.tatrman.ttrp.bundle.RecipeRuleInput
import org.tatrman.ttrp.bundle.RecipeRuleOutcome
import org.tatrman.ttrp.bundle.RecipeRuleRow
import org.tatrman.ttrp.bundle.RecipeRuleTable
import org.tatrman.ttrp.bundle.RecipeRuleValue
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.yaml.PiecePrinter

/**
 * The table of a rule set for its manifest. The rows are those that decide, in their order, so the number of a row is the
 * one that the lowered rule set gives for it.
 */
object RuleSetTable {
    fun of(ruleSet: CheckedRuleSet): RecipeRuleTable {
        val written = requireNotNull(ruleSet.written) { "`${ruleSet.name}` was not checked from a text" }
        val decision = written.decisions.single()
        val rows =
            when (decision) {
                is RuleTable -> decision.rows.map { it.cells.map(PiecePrinter::cell) to it.outcome }
                is RuleIf -> decision.branches.map { (c, outcome) -> listOf(PiecePrinter.expression(c)) to outcome }
            }
        check(rows.size == ruleSet.rows.size) { "`${ruleSet.name}` decides by other rows than are written" }
        val otherwise =
            when (decision) {
                is RuleTable -> decision.otherwise
                is RuleIf -> decision.otherwise
            }
        return RecipeRuleTable(
            inputs = written.inputs.map { RecipeRuleInput(it.name, it.type, it.isSet) },
            bindings = values(written.bindings),
            form = if (decision is RuleIf) "if" else null,
            columns = (decision as? RuleTable)?.columns.orEmpty().map { it.parts.joinToString(".") },
            mode = ruleSet.mode.spelling,
            rows =
                rows.mapIndexed { i, (cells, o) ->
                    RecipeRuleRow(i + 1, cells, o.route, o.because, values(o.values))
                },
            otherwise = otherwise?.let { RecipeRuleOutcome(it.route, it.because, values(it.values)) },
        )
    }

    private fun values(all: List<RuleValue>): List<RecipeRuleValue>? =
        all.map { RecipeRuleValue(it.name, PiecePrinter.expression(it.value)) }.ifEmpty { null }
}
