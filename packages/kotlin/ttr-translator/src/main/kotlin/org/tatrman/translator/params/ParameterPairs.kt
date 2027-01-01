// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.params

import org.apache.calcite.sql.SqlBinaryOperator
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.SqlNodeList
import org.apache.calcite.sql.SqlOperator
import org.apache.calcite.sql.SqlOrderBy
import org.apache.calcite.sql.SqlSelect
import org.apache.calcite.sql.SqlWith
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.apache.calcite.sql.util.SqlShuttle

/**
 * Writes a comparison of pairs that has a parameter as single comparisons: `(a, b) = ({p}, 5)` as `a = {p} AND b = 5`.
 *
 * Calcite writes the same in the end, but it gives both sides one type of a pair first. One place with two types, as a
 * big whole number beside the 5, is then enough for a cast at every place, and 2.5 beside a whole number was 2.
 * A comparison of pairs without a parameter keeps its text.
 */
internal class ParameterPairs private constructor(
    private val kinds: Set<SqlKind>,
    private val isMeant: (SqlDynamicParam) -> Boolean,
) : SqlShuttle() {
    private var columnCanBeOne: Boolean? = null

    override fun visit(call: SqlCall): SqlNode? {
        // The first call is the whole statement.
        if (columnCanBeOne == null) columnCanBeOne = kinds.size > 1 && hasInnerQueryWithOne(call)
        val visited = super.visit(call)
        return if (visited is SqlCall && visited.kind in kinds) takeApart(visited) else visited
    }

    private fun takeApart(call: SqlCall): SqlNode {
        if (call.operandCount() != 2 || !hasOne(call)) return call
        val (left, right) = call.operandList
        val onePair = SINGLE[call.kind]
        val list = LISTS[call.kind]
        return when {
            onePair != null -> compare(call, left, right, call.operator, onePair) ?: call
            list != null && right is SqlNodeList -> {
                val (single, ofPair, ofList) = list
                join(call, ofList, right.map { compare(call, left, it, single, ofPair) ?: return call })
            }
            else -> call
        }
    }

    /** A column counts where an inner query can select the parameter. */
    private fun hasOne(call: SqlCall): Boolean {
        if (parameterIn(call)) return true
        var column = false
        call.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(id: SqlIdentifier) {
                    column = true
                }
            },
        )
        return column && columnCanBeOne == true
    }

    private fun hasInnerQueryWithOne(statement: SqlCall): Boolean {
        val outer = outerQuery(statement)
        var found = false
        statement.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(call: SqlCall) {
                    val selected = if (call is SqlSelect) call.selectList else call.takeIf { it.kind == SqlKind.VALUES }
                    if (call !== outer && selected != null) found = found || parameterIn(selected)
                    super.visit(call)
                }
            },
        )
        return found
    }

    private fun outerQuery(statement: SqlNode): SqlNode =
        when (statement) {
            is SqlOrderBy -> outerQuery(statement.query)
            is SqlWith -> outerQuery(statement.body)
            else -> statement
        }

    private fun parameterIn(node: SqlNode): Boolean {
        var found = false
        node.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(param: SqlDynamicParam) {
                    found = found || isMeant(param)
                }
            },
        )
        return found
    }

    private fun compare(
        call: SqlCall,
        left: SqlNode?,
        right: SqlNode?,
        single: SqlOperator,
        joinedBy: SqlOperator,
    ): SqlNode? {
        if (left !is SqlCall || right !is SqlCall || left.kind != SqlKind.ROW || right.kind != SqlKind.ROW) return null
        if (left.operandCount() != right.operandCount()) return null
        val places = left.operandList.zip(right.operandList)
        return join(call, joinedBy, places.map { (a, b) -> single.createCall(call.parserPosition, copy(a), copy(b)) })
    }

    /** As a balanced tree: each step down takes stack, and a list can have thousands of pairs. */
    private fun join(
        call: SqlCall,
        by: SqlOperator,
        parts: List<SqlNode>,
    ): SqlNode {
        if (parts.size == 1) return parts.single()
        val half = parts.size / 2
        return by.createCall(call.parserPosition, join(call, by, parts.take(half)), join(call, by, parts.drop(half)))
    }

    /** The left pair stands in the statement once for each value of a list, and the validator writes into the nodes. */
    private fun copy(node: SqlNode): SqlNode =
        requireNotNull(
            node.accept(
                object : SqlShuttle() {
                    override fun visit(call: SqlCall): SqlNode? =
                        CallCopyingArgHandler(call, true).let {
                            call.operator.acceptCall(this, call, false, it)
                            it.result()
                        }
                },
            ),
        )

    companion object {
        /**
         * For the first try, where no parameter has a type yet. Calcite takes an `=` there as soon as it knows one value of
         * the right pair; the other comparisons go on to the second try.
         */
        fun beforeTypes() = ParameterPairs(setOf(SqlKind.EQUALS)) { true }

        /** For the second try: a pair with declared types is right there and keeps its text. */
        fun ofUndeclared() = ParameterPairs(SINGLE.keys + LISTS.keys) { it is UndeclaredParameter }

        private val AND: SqlBinaryOperator = SqlStdOperatorTable.AND
        private val OR: SqlBinaryOperator = SqlStdOperatorTable.OR

        // What joins the single comparisons of one pair.
        private val SINGLE =
            mapOf<SqlKind, SqlOperator>(
                SqlKind.EQUALS to AND,
                SqlKind.NOT_EQUALS to OR,
            )

        // The single comparison, what joins those of one pair, and what joins the pairs of the list.
        private val LISTS =
            mapOf<SqlKind, Triple<SqlOperator, SqlOperator, SqlOperator>>(
                SqlKind.IN to Triple(SqlStdOperatorTable.EQUALS, AND, OR),
                SqlKind.NOT_IN to Triple(SqlStdOperatorTable.NOT_EQUALS, OR, AND),
            )
    }
}
