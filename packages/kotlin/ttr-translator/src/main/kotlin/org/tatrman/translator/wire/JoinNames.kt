// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Aggregate
import org.apache.calcite.rel.core.Filter
import org.apache.calcite.rel.core.Join
import org.apache.calcite.rel.core.Sort
import org.tatrman.plan.v1.ColumnRef

/**
 * The names of the columns above a join. The second `id` of a join is `id0` in the plan, as in the join's row. The
 * decoder looks for a name among those that the tables have first, because most plans are written with them: by the
 * joiner, by a DSL, for a path of a cube. So where a table or an inner query has an `id0` of its own, it would find that
 * one. The encoder marks such a reference as the join's name ([MARK]), and no other one.
 *
 * The mark stands in `source_alias`. In the condition of a join that field says which input is meant, and there the mark
 * stands in `alias`. A reader that does not know it takes the column by its name.
 */
internal object JoinNames {
    const val MARK = "\$J"

    /** A reference to the column [index] of [input], with the mark where its name alone would find another one. */
    fun reference(
        input: RelNode,
        index: Int,
    ): ColumnRef.Builder {
        val field = input.rowType.fieldList[index]
        val builder = ColumnRef.newBuilder().setName(field.name).setType(Expressions.surfaceTypeOf(field.type))
        return if (isMisread(input, index)) builder.setSourceAlias(MARK) else builder
    }

    /** The places of the columns of [input] whose names alone would find another one. */
    fun misread(input: RelNode): Set<Int> {
        val own = input.rowType.fieldNames
        val first = tablesNames(input).withIndex().reversed().associate { (i, name) -> name to i }
        return own.indices.filterTo(mutableSetOf()) { i -> first[own[i]].let { it != null && it != i } }
    }

    fun isMarked(reference: ColumnRef): Boolean = reference.sourceAlias == MARK || reference.alias == MARK

    private fun isMisread(
        input: RelNode,
        index: Int,
    ): Boolean = index in misread(input)

    /** The names that `RelBuilder` keeps for the columns of [rel]: each with the name that its input has for it. */
    private fun tablesNames(rel: RelNode): List<String> =
        when (rel) {
            is Join ->
                if (rel.joinType.projectsRight()) {
                    tablesNames(
                        rel.left,
                    ) + tablesNames(rel.right)
                } else {
                    tablesNames(rel.left)
                }
            is Filter, is Sort -> tablesNames(rel.getInput(0))
            is Aggregate -> {
                val names = tablesNames(rel.input)
                rel.groupSet.map { names[it] } + rel.rowType.fieldNames.drop(rel.groupSet.cardinality())
            }
            else -> rel.rowType.fieldNames
        }
}
