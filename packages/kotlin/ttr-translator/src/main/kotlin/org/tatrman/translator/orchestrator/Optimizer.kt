// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import org.tatrman.translate.v1.SqlDialect as SqlDialectProto
import org.apache.calcite.plan.hep.HepPlanner
import org.apache.calcite.plan.hep.HepProgramBuilder
import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Filter
import org.apache.calcite.rel.logical.LogicalFilter
import org.apache.calcite.rel.rules.CoreRules
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.type.SqlTypeName
import org.slf4j.LoggerFactory

/**
 * HEP planner pass for v1.
 *
 * Calcite engagement rule #5: the planner is for custom rules and dialect-
 * specific transformations, not for classical optimisation. v1 keeps the rule
 * set small and per-dialect; the bulk of optimisation is delegated to the
 * target engine (MS SQL Server, etc.).
 *
 * A fresh [HepPlanner] is built per call (no cross-call rule-set sharing) —
 * Calcite's planner state is mutated during planning, so reuse is unsafe.
 *
 * v1 rule set for MSSQL: keep small. Start with
 * [CoreRules.FILTER_REDUCE_EXPRESSIONS] which folds tautological/contradictory
 * predicates into simple booleans. Add more rules in v1.5+ as needs surface.
 */
object Optimizer {
    private val log = LoggerFactory.getLogger(Optimizer::class.java)

    fun optimize(
        rel: RelNode,
        dialectCode: SqlDialectProto,
    ): RelNode {
        val reduced = run(rel) { addRulesFor(dialectCode, it) }
        val moved = dialectCode == SqlDialectProto.MSSQL && reduced.booleanValues() > rel.booleanValues()
        val out = if (moved) run(rel) { it.addRuleInstance(REDUCE_FILTERS_WITHOUT_CASE) } else reduced
        if (log.isDebugEnabled) {
            log.debug(
                "Optimizer ran for dialect={} ({} -> {})",
                dialectCode,
                rel.javaClass.simpleName,
                out.javaClass.simpleName,
            )
        }
        return out
    }

    /** What ends with Calcite's own error over two kinds of numbers is asked again with [ExactBounds], and no other. */
    private fun run(
        rel: RelNode,
        rules: (HepProgramBuilder) -> Unit,
    ): RelNode =
        try {
            reduced(rel, rules)
        } catch (e: ClassCastException) {
            log.debug("two numbers of a filter could not be compared, asked again: {}", e.message)
            reduced(ExactBounds.apply(rel), rules)
        }

    private fun reduced(
        rel: RelNode,
        rules: (HepProgramBuilder) -> Unit,
    ): RelNode {
        val planner = HepPlanner(HepProgramBuilder().also(rules).build())
        planner.root = rel
        return planner.findBestExp()
    }

    /**
     * [CoreRules.FILTER_REDUCE_EXPRESSIONS] without the filters that hold a `CASE`. The rule moves a comparison into
     * the `CASE` that it compares with: `x > CASE WHEN c THEN a ELSE b END` becomes
     * `CASE WHEN c THEN x > a ELSE x > b END`, or `x > a OR c IS NOT TRUE` where a branch is known. SQL Server has no
     * boolean value, so both have to be written round about there (`ConditionsAndValues`), and it finds no index for
     * `x` in them, as it does for `x > CASE … END` with parameters. So there such a filter stays as it came.
     */
    private val REDUCE_FILTERS_WITHOUT_CASE =
        CoreRules.FILTER_REDUCE_EXPRESSIONS.config
            .withOperandSupplier { b ->
                b
                    .operand(LogicalFilter::class.java)
                    .predicate { filter -> filter.condition.calls().none { it.kind == SqlKind.CASE } }
                    .anyInputs()
            }.toRule()

    /** How often a filter takes a condition as a value: a `CASE` whose branches are conditions, or `… IS NOT TRUE`. */
    private fun RelNode.booleanValues(): Int {
        val own = if (this is Filter) condition.calls().count { it.isBooleanValue() } else 0
        return own + inputs.sumOf { it.booleanValues() }
    }

    private fun RexCall.isBooleanValue() =
        kind in TRUTH_TESTS || (kind == SqlKind.CASE && type.sqlTypeName == SqlTypeName.BOOLEAN)

    private fun RexNode.calls(): List<RexCall> =
        if (this is RexCall) listOf(this) + operands.flatMap { it.calls() } else emptyList()

    private val TRUTH_TESTS =
        setOf(SqlKind.IS_TRUE, SqlKind.IS_NOT_TRUE, SqlKind.IS_FALSE, SqlKind.IS_NOT_FALSE)

    private fun addRulesFor(
        dialectCode: SqlDialectProto,
        b: HepProgramBuilder,
    ) {
        when (dialectCode) {
            SqlDialectProto.MSSQL -> {
                b.addRuleInstance(CoreRules.FILTER_REDUCE_EXPRESSIONS)
            }
            SqlDialectProto.POSTGRESQL,
            SqlDialectProto.MYSQL_MARIADB,
            SqlDialectProto.DUCKDB,
            -> {
                // Phase 08 A3 — DuckDB extends Postgres, so the same rule set applies.
                b.addRuleInstance(CoreRules.FILTER_REDUCE_EXPRESSIONS)
            }
            SqlDialectProto.SQL_DIALECT_UNSPECIFIED,
            SqlDialectProto.UNRECOGNIZED,
            -> {
                // No rules — caller must specify a dialect to get optimisation.
            }
        }
    }
}
