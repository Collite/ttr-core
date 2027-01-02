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
import org.apache.calcite.sql.SqlUtil.deriveAliasFromOrdinal
import org.apache.calcite.sql.SqlUtil.stripAs
import org.apache.calcite.sql.`fun`.SqlCase
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.apache.calcite.sql.util.SqlShuttle
import org.apache.calcite.sql.validate.AggregatingScope
import org.apache.calcite.sql.validate.DelegatingScope
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.sql.validate.SqlValidatorScope
import org.apache.calcite.util.Litmus
import org.tatrman.translator.params.UndeclaredParameter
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
 *
 * It also gives a parameter without a declared type its type at a `+`, see [UndeclaredOperands].
 */
internal class ColumnFirstValidator(
    operators: SqlOperatorTable,
    catalog: CalciteCatalogReader,
    types: JavaTypeFactory,
    config: SqlValidator.Config,
) : CalciteSqlValidator(operators, catalog, types, config) {
    /**
     * The keys of each grouping and what each `SELECT` gives out, one for each output column, as they were written and
     * with their tables. Calcite puts casts into a `CASE`, a list of `IN` and an inner query while it validates them,
     * and then the same expression in `ORDER BY` is no longer equal. A star is `null`.
     */
    private val grouped = IdentityHashMap<SqlSelect, List<SqlNode?>>()
    private val written = IdentityHashMap<SqlSelect, List<SqlNode?>>()

    /** Only for a statement that has a parameter without a declared type. */
    private var undeclared: UndeclaredOperands? = null

    override fun validate(topNode: SqlNode): SqlNode {
        if (UndeclaredParameter.isIn(topNode)) undeclared = UndeclaredOperands(this)
        return super.validate(topNode)
    }

    // Calcite reaches the operands of a `+` by either of the next two, so each gives the types first.

    override fun deriveType(
        scope: SqlValidatorScope,
        expr: SqlNode,
    ): RelDataType {
        undeclared?.giveTypes(scope, expr)
        val type =
            try {
                super.deriveType(scope, expr)
            } catch (ex: RuntimeException) {
                answers[expr] = unknownType
                // With an empty value or a `?` among them, Calcite refuses it itself and does not say what to write.
                if (expr is SqlCase && ex is CalciteContextException) lookAgain(expr, scope)
                throw ex
            }
        answers[expr] = type
        if (expr is SqlCase) NumberBesideDate.refuse(expr, this, scope)
        return type
    }

    /** What [deriveType] has said of each expression the last time: its type, and the unknown type for a refusal. */
    private val answers = IdentityHashMap<SqlNode, RelDataType>()

    /** While the types of a `CASE` are looked at that Calcite has refused. */
    private var isLookingAgain = false

    private fun lookAgain(
        case: SqlCase,
        scope: SqlValidatorScope,
    ) {
        val before = isLookingAgain
        isLookingAgain = true
        try {
            NumberBesideDate.refuse(case, this, scope)
        } catch (_: CalciteContextException) {
            // One of the values is wrong in itself, and Calcite's own message says so.
        } finally {
            isLookingAgain = before
        }
    }

    /**
     * The type of a [value] of a `CASE`, which Calcite has mostly found by then. Nothing is asked twice. Calcite keeps
     * neither a refusal nor a type that is not known, so with each level of a nested `CASE` the time would double. And
     * it goes in circles over an inner query that it has refused. So after a refusal no other query is asked either,
     * for it can read the refused one by its name.
     */
    fun typeOfValue(
        scope: SqlValidatorScope,
        value: SqlNode,
    ): RelDataType = answers[value] ?: if (isLookingAgain && hasQuery(value)) unknownType else deriveType(scope, value)

    private fun hasQuery(node: SqlNode): Boolean {
        var isFound = false
        node.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(call: SqlCall) {
                    if (call.kind.belongsTo(SqlKind.QUERY)) isFound = true
                    if (!isFound) super.visit(call)
                }
            },
        )
        return isFound
    }

    override fun inferUnknownTypes(
        inferredType: RelDataType,
        scope: SqlValidatorScope,
        node: SqlNode,
    ) {
        if (undeclared?.isTyped(node) == true) return
        undeclared?.giveTypes(scope, node)
        super.inferUnknownTypes(inferredType, scope, node)
    }

    override fun validateGroupClause(select: SqlSelect) {
        if (select.orderList != null) grouped[select] = select.group.orEmpty().map { asWritten(it, select) }
        super.validateGroupClause(select)
    }

    override fun validateSelectList(
        selectItems: SqlNodeList,
        select: SqlSelect,
        targetRowType: RelDataType,
    ): RelDataType {
        if (select.orderList == null) return super.validateSelectList(selectItems, select, targetRowType)
        val before = selectItems.takeWhile { !isStar(it) }.map { asWritten(it, select) }
        val after = selectItems.drop(before.size).takeLastWhile { !isStar(it) }.map { asWritten(it, select) }
        val type = super.validateSelectList(selectItems, select, targetRowType)
        written[select] = before + List(type.fieldCount - before.size - after.size) { null } + after
        return type
    }

    private fun isStar(item: SqlNode?) = item is SqlIdentifier && item.isStar

    private fun asWritten(
        item: SqlNode?,
        select: SqlSelect,
    ): SqlNode? = item?.let { inTables(stripAs(it), select) }?.accept(COPY)

    /** `null` where no table has a name in it, or two have it. A column of `USING` is one column. */
    private fun inTables(
        expression: SqlNode,
        select: SqlSelect,
    ): SqlNode? =
        try {
            expandSelectExpr(expression, requireNotNull(getRawSelectScope(select)), select, emptyMap())
        } catch (_: CalciteContextException) {
            null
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
                    if (id.isSimple && id.simple.lowercase() in outputs) inTables(id, select) ?: id else id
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

        /** The output column that is the same expression, by its name, which has to be written and its own. */
        private fun selected(expression: SqlNode): SqlNode? {
            val at = inTables(expression, select) ?: return null
            val same = written.getValue(select).indexOfFirst { at.equalsDeep(it, Litmus.IGNORE) }
            val name = names.getOrNull(same)
            val own = name != deriveAliasFromOrdinal(same) && names.count { it.equals(name, true) } == 1
            return if (name != null && own) SqlIdentifier(name, expression.parserPosition) else null
        }

        private fun isLeft(columns: SqlNode): Boolean =
            try {
                left?.checkAggregateExpr(columns, true)
                true
            } catch (_: CalciteContextException) {
                !select.isDistinct && isKey(columns)
            }

        private fun isKey(columns: SqlNode): Boolean {
            val at = inTables(columns, select) ?: return false
            return grouped[select].orEmpty().any { at.equalsDeep(it, Litmus.IGNORE) }
        }

        private fun goneAfterDistinct(name: SqlIdentifier): CalciteContextException {
            val message =
                "ORDER BY: inside an expression '${name.simple}' is the table's column, and SELECT DISTINCT does not " +
                    "give that out. Select the expression too, and sort by the name that it has there."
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

        /** A copy down to the names, for Calcite writes into calls, lists and the names of tables in their place. */
        val COPY =
            object : SqlShuttle() {
                override fun visit(call: SqlCall): SqlNode? {
                    val copy = CallCopyingArgHandler(call, true)
                    call.operator.acceptCall(this, call, false, copy)
                    return copy.result()
                }

                override fun visit(nodeList: SqlNodeList): SqlNode? =
                    SqlNodeList(nodeList.map { it?.accept(this) }, nodeList.parserPosition)

                override fun visit(id: SqlIdentifier): SqlNode? = id.clone(id.parserPosition)
            }
    }
}
