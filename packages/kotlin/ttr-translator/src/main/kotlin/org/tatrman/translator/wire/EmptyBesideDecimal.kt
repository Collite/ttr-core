// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import com.google.common.collect.ImmutableList
import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Project
import org.apache.calcite.rel.core.Union
import org.apache.calcite.rel.core.Values
import org.apache.calcite.rel.logical.LogicalProject
import org.apache.calcite.rel.logical.LogicalValues
import org.apache.calcite.rel.metadata.RelMdUtil
import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rex.RexInputRef
import org.apache.calcite.rex.RexLiteral
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil

/**
 * An empty column in one half of a `UNION`, beside an amount in another.
 *
 * A plan calls a decimal `float`, so `SELECT NULL AS r … UNION ALL SELECT amount …` was written with
 * `CAST(NULL AS DOUBLE PRECISION)`. The database then makes the whole column a float, and 0.1 + 0.2 in it is
 * 0.30000000000000004. The empty column gets a decimal here, where the halves meet and their types are known. The plan
 * does not change.
 *
 * That type is `DECIMAL(1, 0)`. SQL Server and DuckDB take the common type of the halves, and the smallest decimal leaves
 * the amount all its digits. A half without rows gets it too, for the digits of the model may be fewer than those of the
 * column.
 *
 * Only an amount that is a decimal in the model counts as a neighbour. Beside a number that is written in the question
 * the text stays as it was.
 */
internal object EmptyBesideDecimal {
    /** [halves] with their empty columns typed, or the same list when there is nothing to do. */
    fun typed(halves: List<RelNode>): List<RelNode> {
        var typed = halves
        val width = halves.first().rowType.fieldCount
        for (column in 0 until width) {
            val (empty, filled) = typed.flatMap(::leaves).partition { isEmpty(it, column) }
            if (empty.isEmpty() || filled.none { isDecimalOfTheModel(it, column) }) continue
            if (filled.all { SqlTypeUtil.isExactNumeric(typeOf(it, column)) }) {
                typed = typed.map { asDecimal(it, column) }
            }
        }
        return typed
    }

    /** SQL nests three halves as a union of two and the third; they meet in one column all the same. */
    private fun leaves(rel: RelNode): List<RelNode> = if (rel is Union) rel.inputs.flatMap(::leaves) else listOf(rel)

    private fun typeOf(
        rel: RelNode,
        column: Int,
    ): RelDataType = rel.rowType.fieldList[column].type

    private fun isEmpty(
        rel: RelNode,
        column: Int,
    ): Boolean =
        SqlTypeUtil.isNumeric(typeOf(rel, column)) &&
            when {
                rel is Project && RexLiteral.isNullLiteral(rel.projects[column]) -> true
                rel is Values && rel.tuples.all { it[column].isNull } -> true
                else -> RelMdUtil.isRelDefinitelyEmpty(rel.cluster.metadataQuery, rel)
            }

    private fun isDecimalOfTheModel(
        rel: RelNode,
        column: Int,
    ): Boolean =
        typeOf(rel, column).sqlTypeName == SqlTypeName.DECIMAL &&
            rel.cluster.metadataQuery.getColumnOrigins(rel, column).orEmpty().any {
                it.originTable.rowType.fieldList[it.originColumnOrdinal]
                    .type.sqlTypeName == SqlTypeName.DECIMAL
            }

    private fun asDecimal(
        rel: RelNode,
        column: Int,
    ): RelNode {
        if (rel is Union) return rel.copy(rel.traitSet, rel.inputs.map { asDecimal(it, column) }, rel.all)
        if (!isEmpty(rel, column)) return rel
        val factory = rel.cluster.typeFactory
        val decimal = factory.createTypeWithNullability(factory.createSqlType(SqlTypeName.DECIMAL, 1, 0), true)
        val empty = rel.cluster.rexBuilder.makeNullLiteral(decimal)
        val rowType =
            factory
                .builder()
                .apply {
                    rel.rowType.fieldList.forEachIndexed { i, field ->
                        add(field.name, if (i == column) decimal else field.type)
                    }
                }.build()
        return when (rel) {
            is Project ->
                LogicalProject.create(
                    rel.input,
                    rel.hints,
                    rel.projects.mapIndexed { i, value -> if (i == column) empty else value },
                    rowType,
                    rel.variablesSet,
                )
            is Values ->
                LogicalValues.create(
                    rel.cluster,
                    rowType,
                    ImmutableList.copyOf(
                        rel.tuples.map { row ->
                            ImmutableList.copyOf(row.mapIndexed { i, value -> if (i == column) empty else value })
                        },
                    ),
                )
            else ->
                LogicalProject.create(
                    rel,
                    emptyList(),
                    List(rel.rowType.fieldCount) { if (it == column) empty else RexInputRef.of(it, rel.rowType) },
                    rowType,
                    emptySet(),
                )
        }
    }
}
