// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.ast

import org.tatrman.ttrp.expr.Expression

/**
 * `rules <name>(<inputs>) { … }` (TTRP 0.8) — a rule set: a function from typed inputs to a route. Named values come
 * first ([bindings]), one decision picks the route ([decisions] keeps every one written, so the checker can say that
 * there is more than one). The nested, shortened and named-cell forms of a table are already flat rows here.
 */
data class RulesDecl(
    val name: String,
    val nameLocation: SourceLocation,
    val inputs: List<RuleInput>,
    val bindings: List<RuleValue>,
    val decisions: List<RuleDecision>,
    override val location: SourceLocation,
    override val leadingTrivia: List<Trivia> = emptyList(),
    override val trailingTrivia: List<Trivia> = emptyList(),
) : Statement

/** `<name>: <type>` (one value) or `<name>: set of <schema>`. [type] is the written spelling, `decimal(12,2)`. */
data class RuleInput(
    val name: String,
    val type: String,
    val isSet: Boolean,
    override val location: SourceLocation,
) : TtrpNode

/** `<name> := <expr>` — a binding of the rule set, or a value a row sets. */
data class RuleValue(
    val name: String,
    val value: Expression,
    override val location: SourceLocation,
) : TtrpNode

sealed interface RuleDecision : TtrpNode

/** `switch <column>; … { mode: … case …  else … }`; every row has one cell per column. */
data class RuleTable(
    val columns: List<DottedRef>,
    /** As written; null = unwritten, which is `exclusive`. */
    val mode: String?,
    val rows: List<RuleRow>,
    val otherwise: RuleOutcome?,
    override val location: SourceLocation,
) : RuleDecision

/** `if <cond> then <outcome> else …` — the one-column decision; an `else` is always written. */
data class RuleIf(
    val branches: List<Pair<Expression, RuleOutcome>>,
    val otherwise: RuleOutcome,
    override val location: SourceLocation,
) : RuleDecision

data class RuleRow(
    val cells: List<RuleCell>,
    val outcome: RuleOutcome,
    override val location: SourceLocation,
) : TtrpNode

/** One test of a row against one column: any of [tests] holds. An empty list is `-`, which always passes. */
data class RuleCell(
    val tests: List<CellTest>,
    override val location: SourceLocation,
) : TtrpNode

sealed interface CellTest : TtrpNode {
    /** `< 3`, `<> "a"`, and a bare value, which is `=`. */
    data class Compare(
        val op: String,
        val value: Expression,
        override val location: SourceLocation,
    ) : CellTest

    /** `[10..15]`; a round bracket leaves the end out. */
    data class Range(
        val from: Expression,
        val fromIncluded: Boolean,
        val to: Expression,
        val toIncluded: Boolean,
        override val location: SourceLocation,
    ) : CellTest

    /** `null` — the value is missing. */
    data class Missing(
        override val location: SourceLocation,
    ) : CellTest

    /** `not(<test>, …)` — none of the tests holds; a missing value does not pass. */
    data class Not(
        val tests: List<CellTest>,
        override val location: SourceLocation,
    ) : CellTest
}

/** `<route> because "…{fill}…" set <name> := <expr>, …`. */
data class RuleOutcome(
    val route: String,
    val because: String?,
    val values: List<RuleValue>,
    override val location: SourceLocation,
) : TtrpNode
