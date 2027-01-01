// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.adapter.java.JavaTypeFactory
import org.apache.calcite.prepare.CalciteCatalogReader
import org.apache.calcite.prepare.CalciteSqlValidator
import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.runtime.CalciteContextException
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.SqlNodeList
import org.apache.calcite.sql.SqlOperatorTable
import org.apache.calcite.sql.SqlSelect
import org.apache.calcite.sql.SqlUtil.stripAs
import org.apache.calcite.sql.util.SqlShuttle
import org.apache.calcite.sql.validate.AggregatingScope
import org.apache.calcite.sql.validate.DelegatingScope
import org.apache.calcite.sql.validate.SelectScope
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.util.Litmus
import java.util.IdentityHashMap

/**
 * Calcite's validator with the databases' rule for a name in `ORDER BY`.
 *
 *     SELECT price / quantity AS price FROM sales ORDER BY price / quantity
 *
 * A name that stands alone is the output column. Inside an expression it is the table's column, and the output column
 * only where no table has the name. Calcite takes the output column in both places, so the statement above was sorted
 * by `price / quantity / quantity`, without a word. Here each such name gets its table before Calcite looks at it.
 *
 * After a grouping the table's column may be gone: `SUM(quantity) AS quantity … ORDER BY quantity * 2`. The databases
 * refuse that. We always read it as the output column, and no other reading is left, so it stays. After `SELECT
 * DISTINCT` it is refused, for DuckDB runs that one and sorts by the table's column.
 */
internal class ColumnFirstValidator(
    operators: SqlOperatorTable,
    catalog: CalciteCatalogReader,
    types: JavaTypeFactory,
    config: SqlValidator.Config,
) : CalciteSqlValidator(operators, catalog, types, config) {
    /** What each `SELECT` gives out, as it was written: Calcite puts casts into a `CASE` while it validates one. */
    private val written = IdentityHashMap<SqlSelect, List<SqlNode?>>()

    override fun validateSelectList(
        selectItems: SqlNodeList,
        select: SqlSelect,
        targetRowType: RelDataType,
    ): RelDataType {
        written[select] = selectItems.toList()
        return super.validateSelectList(selectItems, select, targetRowType)
    }

    override fun validateOrderList(select: SqlSelect) {
        val keys = select.orderList
        if (keys != null) {
            val reading = Reading(select)
            select.setOrderBy(SqlNodeList(keys.map { reading.key(requireNotNull(it)) }, keys.parserPosition))
        }
        super.validateOrderList(select)
    }

    private inner class Reading(
        private val select: SqlSelect,
    ) {
        private val tables: SelectScope = requireNotNull(getRawSelectScope(select))
        private val names = requireNotNull(getNamespace(select)).rowType.fieldNames
        private val outputs = names.mapTo(HashSet()) { it.lowercase() }

        /** What is left after a grouping or `DISTINCT`; `null` where each column of the tables is. */
        private val left = (getOrderScope(select) as DelegatingScope).parent as? AggregatingScope

        fun key(item: SqlNode): SqlNode =
            when (item.kind) {
                in DIRECTIONS -> {
                    val call = item as SqlCall
                    call.operator.createCall(call.parserPosition, key(call.operand(0)))
                }
                SqlKind.IDENTIFIER -> item
                else -> expression(item)
            }

        private fun expression(item: SqlNode): SqlNode {
            val columns = item.accept(ofTables) ?: item
            return if (isLeft(columns)) columns else item.accept(ofTablesWhereLeft) ?: item
        }

        private val ofTables =
            object : SqlShuttle() {
                // An inner query has names of its own.
                override fun visit(call: SqlCall): SqlNode? =
                    if (call.kind.belongsTo(SqlKind.QUERY)) call else super.visit(call)

                override fun visit(id: SqlIdentifier): SqlNode =
                    if (id.isSimple && id.simple.lowercase() in outputs) ofTable(id) ?: id else id
            }

        /** The whole expression may be a key of the grouping or a selected one, or a part of it, or each name by itself. */
        private val ofTablesWhereLeft =
            object : SqlShuttle() {
                override fun visit(call: SqlCall): SqlNode? {
                    if (call.kind.belongsTo(SqlKind.QUERY)) return call
                    val columns = call.accept(ofTables) ?: call
                    return if (isLeft(columns)) columns else selected(call) ?: super.visit(call)
                }

                override fun visit(id: SqlIdentifier): SqlNode {
                    val column = id.accept(ofTables) ?: id
                    if (column === id || isLeft(column)) return column
                    if (select.isDistinct) throw goneAfterDistinct(id)
                    return id
                }
            }

        /** The output column that is the same expression, by its name, which has to be its own. */
        private fun selected(expression: SqlNode): SqlNode? {
            val columns = written.getValue(select)
            if (columns.size != names.size) return null // There is a star among them.
            val at = inTables(expression) ?: return null
            val same = columns.indexOfFirst { it != null && at.equalsDeep(inTables(stripAs(it)), Litmus.IGNORE) }
            val name = names.getOrNull(same)?.takeIf { n -> names.count { it.equals(n, true) } == 1 } ?: return null
            return SqlIdentifier(name, expression.parserPosition)
        }

        private fun inTables(expression: SqlNode): SqlNode? =
            try {
                expandSelectExpr(expression, tables, select, emptyMap())
            } catch (_: CalciteContextException) {
                null
            }

        /** `null` where no table has the name, or two have it. A column of `USING` is one column. */
        private fun ofTable(name: SqlIdentifier): SqlNode? = inTables(name)

        private fun isLeft(columns: SqlNode): Boolean =
            try {
                left?.checkAggregateExpr(columns, true)
                true
            } catch (_: CalciteContextException) {
                false
            }

        private fun goneAfterDistinct(name: SqlIdentifier): CalciteContextException {
            val message =
                "ORDER BY: inside an expression '${name.simple}' is the table's column, and SELECT DISTINCT does not " +
                    "give that out. Select the expression too, or sort by a selected column alone."
            val at = name.parserPosition
            return CalciteContextException(
                message,
                IllegalArgumentException(message),
                at.lineNum,
                at.columnNum,
                at.endLineNum,
                at.endColumnNum,
            )
        }
    }

    private companion object {
        val DIRECTIONS = setOf(SqlKind.DESCENDING, SqlKind.NULLS_FIRST, SqlKind.NULLS_LAST)
    }
}
