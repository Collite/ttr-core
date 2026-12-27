// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttrp.rules.RuleExpr
import org.tatrman.ttrp.rules.SummaryKind

/** Which values can be null, by the rules an expression is computed with. A name is one of the expression's inputs. */
internal object WorkflowMissing {
    /** Whether [e] can be null, when only the inputs [missing] can. */
    fun mayBe(
        e: RuleExpr?,
        missing: Set<String>,
    ): Boolean =
        when (e) {
            null -> true
            is RuleExpr.Const -> e.text == null
            is RuleExpr.Input -> e.name in missing
            is RuleExpr.Op -> e.args.any { mayBe(it, missing) }
            is RuleExpr.Call ->
                if (e.function == "coalesce") {
                    e.args.all { mayBe(it, missing) }
                } else {
                    e.args.any { mayBe(it, missing) }
                }
            is RuleExpr.In -> (e.items + e.value).any { mayBe(it, missing) }
            is RuleExpr.IsNull -> false
            is RuleExpr.Summary ->
                when (e.kind) {
                    SummaryKind.COUNT -> false
                    SummaryKind.EXISTS -> e.condition != null
                    else -> true
                }
            is RuleExpr.Case -> {
                var left = missing
                val branches =
                    e.branches.any { (condition, value) ->
                        val here = mayBe(value, left - present(condition, true))
                        left = left - present(condition, false)
                        here
                    }
                branches || mayBe(e.otherwise, left)
            }
            is RuleExpr.Binding, is RuleExpr.Used, is RuleExpr.Member -> true
        }

    /** The inputs that equal a constant when [condition] is true, each with the constant. */
    fun equal(condition: RuleExpr): List<Pair<String, String?>> {
        val op = condition as? RuleExpr.Op ?: return emptyList()
        if (op.op == "and") return op.args.flatMap { equal(it) }
        val input = op.args.filterIsInstance<RuleExpr.Input>().singleOrNull()
        val value = op.args.filterIsInstance<RuleExpr.Const>().singleOrNull()
        return if (op.op == "=" && input != null && value != null) listOf(input.name to value.text) else emptyList()
    }

    /** The inputs that are not null when [condition] is true or, with [holds] false, when it is not true. */
    fun present(
        condition: RuleExpr,
        holds: Boolean,
    ): Set<String> = present(condition, holds, known = holds)

    /** [known]: the condition is `true` or `false`, as [value] says; otherwise it may be null instead. */
    private fun present(
        e: RuleExpr,
        value: Boolean,
        known: Boolean,
    ): Set<String> =
        when (e) {
            is RuleExpr.IsNull -> if (e.negated == value) inputs(e.value) else emptySet()
            is RuleExpr.In -> if (known) inputs(e.value) else emptySet()
            is RuleExpr.Op ->
                when (e.op) {
                    "not" -> present(e.args.single(), !value, known)
                    "and" -> if (value) all(e, true, known) else emptySet()
                    "or" -> if (value) emptySet() else all(e, false, known)
                    in COMPARISONS -> if (known) e.args.flatMap { inputs(it) }.toSet() else emptySet()
                    else -> emptySet()
                }
            else -> emptySet()
        }

    private fun all(
        e: RuleExpr.Op,
        value: Boolean,
        known: Boolean,
    ) = e.args.flatMap { present(it, value, known) }.toSet()

    private fun inputs(e: RuleExpr): Set<String> = if (e is RuleExpr.Input) setOf(e.name) else emptySet()

    private val COMPARISONS = setOf("=", "<>", "<", "<=", ">", ">=")
}
