// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttrp.rules.CheckedBinding
import org.tatrman.ttrp.rules.CheckedRuleSet

/** A decision that names a rule set: the rule set, and what each of its inputs is connected to. */
data class RecipeRules(
    val ruleSet: CheckedRuleSet,
    val inputs: Map<String, RecipeRuleInput>,
) {
    /** The rule set and every one it uses, directly or through another: the named one first, the others by name. */
    val all: List<CheckedRuleSet> by lazy {
        val found = sortedMapOf<String, CheckedRuleSet>()

        fun visit(r: CheckedRuleSet) {
            for (use in r.bindings.filterIsInstance<CheckedBinding.Use>()) {
                if (found.put(use.ruleSet.name, use.ruleSet) == null) visit(use.ruleSet)
            }
        }
        visit(ruleSet)
        listOf(ruleSet) + found.values
    }
}

sealed interface RecipeRuleInput {
    /**
     * Rows of the context [context], or of the candidates when it is null. [columns] names the row's column behind each
     * column of the input's schema; for an input declared as one value, behind the input's own name.
     */
    data class Rows(
        val context: String?,
        val columns: Map<String, String>,
    ) : RecipeRuleInput

    data class Parameter(
        val name: String,
    ) : RecipeRuleInput
}
