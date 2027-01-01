// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.translate.v1.SqlDialect
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.Project

/**
 * The numbers that an engine holds as a float though the recipe calls them a decimal, because a decimal parameter went
 * into them. A query server has no decimal among the values it is sent, so it binds such a parameter as a float, and
 * what is computed of a float is one. It goes from step to step, also into a column that another statement has kept
 * ([EmitColumn.isFloat]). A cast gives the number its digits: `cast(:rate as decimal(19, 4))` is exact again.
 *
 * DuckDB is given the parameter itself, so only a kept column can bring a float there. Once a server binds a decimal as
 * one, all of this has to go: it would take digits away that are there.
 */
internal class ParameterFloats(
    engine: SqlDialect,
    params: Map<String, PlanParam>,
) {
    private val names =
        if (engine == SqlDialect.DUCKDB) emptySet() else params.filterValues { it.typeTag == DECIMAL }.keys

    /** Whether [e] is such a number, over the rows of [inputs]. */
    fun holds(
        e: Expression,
        inputs: List<List<EmitColumn>>,
    ): Boolean =
        when (e) {
            is ParamRef -> e.name in names
            is ColumnRef -> rows(e, inputs).any { row -> row.any { it.isFloat && it.name == e.column } }
            is FunctionCall ->
                // The second argument of `nullif` is only compared.
                (if (e.function.name == "nullif") e.args.take(1) else e.args).any { holds(it, inputs) }
            is AggregateCall -> e.function.name != "count" && e.args.any { holds(it, inputs) }
            is CaseWhen -> (e.branches.map { it.second } + listOfNotNull(e.elseExpr)).any { holds(it, inputs) }
            else -> false
        }

    /** The [columns] that [node] gives over the rows of [inputs], with those that are such numbers marked. */
    fun mark(
        node: Node,
        inputs: List<List<EmitColumn>>,
        columns: List<EmitColumn>,
        joinKeep: Set<String>,
    ): List<EmitColumn> {
        val floats = inputs.flatten().filter { it.isFloat }.map { it.name }
        return when (node) {
            is Project -> {
                val written = node.columns.indices.associate { node.aliasOf(it) to holds(node.columns[it], inputs) }
                columns.map { it.copy(isFloat = written[it.name] ?: (node.passthrough && it.name in floats)) }
            }
            is Aggregate -> {
                val written = node.aggregations.associate { it.name to holds(it.value, inputs) }
                columns.map { it.copy(isFloat = written[it.name] ?: (node.source(it.name).column in floats)) }
            }
            is Join -> if (inputs.size == 2) joined(node, inputs, columns, joinKeep) else columns
            else -> columns.map { it.copy(isFloat = it.name in floats) }
        }
    }

    /** A join gives the columns of both rows, some left out and some renamed ([JoinDedup]). */
    private fun joined(
        node: Join,
        inputs: List<List<EmitColumn>>,
        columns: List<EmitColumn>,
        joinKeep: Set<String>,
    ): List<EmitColumn> {
        val (left, right) = inputs
        if (node.type == JoinType.SEMI || node.type == JoinType.ANTI) return named(columns, left.map { it.name to it })
        val keys = node.on?.let { JoinDedup.rightEquiKeys(it) }.orEmpty()
        val both = left + right
        val kept = JoinDedup.survivors(left.map { it.name }, right.map { it.name }, keys, joinKeep)
        return named(columns, kept.map { (at, name) -> name to both[at] })
    }

    private fun named(
        columns: List<EmitColumn>,
        from: List<Pair<String, EmitColumn>>,
    ): List<EmitColumn> {
        val read = from.toMap()
        return columns.map { it.copy(isFloat = read[it.name]?.isFloat == true) }
    }

    /** The rows that [ref] may read: in the condition of a join its own side, where it names one. */
    private fun rows(
        ref: ColumnRef,
        inputs: List<List<EmitColumn>>,
    ): List<List<EmitColumn>> =
        when {
            inputs.size != 2 -> inputs
            ref.port == PortNames.LEFT -> inputs.take(1)
            ref.port == PortNames.RIGHT -> inputs.drop(1)
            else -> inputs
        }

    private companion object {
        /** The tag of a `decimal` parameter ([PlanParam.typeTag]). */
        private const val DECIMAL = "decimal"
    }
}
