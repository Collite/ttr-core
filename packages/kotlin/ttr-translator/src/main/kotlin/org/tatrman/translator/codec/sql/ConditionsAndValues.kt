// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.apache.calcite.sql.SqlAggFunction
import org.apache.calcite.sql.SqlAlienSystemTypeNameSpec
import org.apache.calcite.sql.SqlBasicCall
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDataTypeSpec
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlJoin
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlLiteral
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.SqlNodeList
import org.apache.calcite.sql.SqlSelect
import org.apache.calcite.sql.SqlUtil
import org.apache.calcite.sql.`fun`.SqlCase
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.util.SqlShuttle

/**
 * Gives every place of a statement for SQL Server what belongs there. SQL Server has no boolean value: `a = b` is a
 * condition and stands only in `WHERE`, `HAVING`, `ON`, `WHEN` and under `AND`, `OR`, `NOT`, and a `BIT` is a value and
 * stands everywhere else. A plan makes no such difference, so `WHERE COALESCE(a = ?, FALSE)` comes here as
 * `WHERE CASE WHEN ? IS NOT NULL THEN CAST(a = ? AS BIT) ELSE (1 = 0) END`, which SQL Server refuses twice.
 *
 *  - A value where a condition belongs is compared with 1: `ok = 1`, `CASE … END = 1`.
 *  - A condition where a value belongs is asked both ways, so that it stays NULL where it is unknown, also under a
 *    `NOT`: `CASE WHEN a = b THEN 1 WHEN NOT a = b THEN 0 END`.
 *  - `c IS TRUE` and the other three are unknown to SQL Server, and are written as such a `CASE` too.
 *
 * SQL Server refuses a statement with the one in the place of the other, so no statement that it takes is changed here.
 * What is neither known as a condition nor as a value stays as it is.
 */
internal object ConditionsAndValues {
    fun apply(statement: SqlNode): SqlNode = value(statement)

    private fun value(node: SqlNode): SqlNode =
        when {
            node is SqlNodeList -> SqlNodeList(node.map { it?.let(::value) }, node.parserPosition)
            node.isBoolean() -> bit(number(node))
            else -> node.accept(Places) ?: node
        }

    private fun condition(node: SqlNode): SqlNode {
        val it = node.withoutCast()
        return when {
            it is SqlCase || it is SqlIdentifier || it is SqlDynamicParam || it.kind in CASTS -> isOne(number(it))
            it.kind in TRUTH_TESTS || SqlUtil.isNullLiteral(it, false) -> isOne(number(it))
            it.isCondition() -> (it as SqlBasicCall).copy(if (it.kind in CONNECTIVES) ::condition else ::value)
            else -> it.accept(Places) ?: it
        }
    }

    /** 1, 0 or NULL for a boolean [node]; any other one as the value it is. */
    private fun number(node: SqlNode): SqlNode {
        val it = node.withoutCast()
        return when {
            it.isBooleanLiteral() -> if ((it as SqlLiteral).booleanValue()) ONE else ZERO
            it is SqlCase && it.isBoolean() -> it.copy(::number)
            it.kind in TRUTH_TESTS -> {
                val asked = condition((it as SqlCall).operand(0))
                val test = if (it.kind in ASKS_FOR_TRUE) asked else not(asked)
                if (it.kind in NEGATED_TESTS) choose(test, ZERO, ONE) else choose(test, ONE, ZERO)
            }
            it.isCondition() -> {
                val asked = condition(it)
                if (it.isNeverUnknown()) choose(asked, ONE, ZERO) else choose(asked, ONE, not(asked), ZERO)
            }
            else -> value(it)
        }
    }

    /** The places that a statement has beside its expressions: a query's clauses, the condition of a join, a `CASE`. */
    private object Places : SqlShuttle() {
        override fun visit(call: SqlCall): SqlNode? =
            when (call) {
                is SqlSelect ->
                    (call.clone(call.parserPosition) as SqlSelect).also {
                        it.selectList = value(call.selectList) as SqlNodeList
                        it.from = call.from?.let(::value)
                        it.setWhere(call.where?.let(::condition))
                        it.setGroupBy(call.group?.let(::value) as SqlNodeList?)
                        it.setHaving(call.having?.let(::condition))
                        it.setOrderBy(call.orderList?.let(::value) as SqlNodeList?)
                    }
                is SqlJoin ->
                    SqlJoin(
                        call.parserPosition,
                        value(call.left),
                        SqlLiteral.createBoolean(call.isNatural, call.parserPosition),
                        call.joinType.symbol(call.parserPosition),
                        value(call.right),
                        call.conditionType.symbol(call.parserPosition),
                        call.condition?.let(::condition),
                    )
                is SqlCase -> call.copy(::value)
                is SqlBasicCall ->
                    when {
                        call.operator.name == IIF -> iif(call)
                        call.isLeftAlone() -> super.visit(call)
                        else -> call.copy(::value)
                    }
                else -> super.visit(call)
            }

        /** `IIF(a > b, c, d)`: the one function that takes a condition. */
        private fun iif(call: SqlBasicCall): SqlNode =
            (super.visit(call) as SqlCall).also { it.setOperand(0, condition(call.operand(0))) }
    }

    private fun SqlBasicCall.copy(operand: (SqlNode) -> SqlNode): SqlNode =
        operator.createCall(functionQuantifier, parserPosition, operandList.map { it?.let(operand) })

    private fun SqlCase.copy(branch: (SqlNode) -> SqlNode): SqlNode =
        SqlCase(
            parserPosition,
            valueOperand?.let(::value),
            SqlNodeList(whenOperands.map { if (valueOperand == null) condition(it) else value(it) }, parserPosition),
            SqlNodeList(thenOperands.map { branch(it) }, parserPosition),
            elseOperand?.let(branch),
        )

    /** `CAST(a = b AS BIT)` is `a = b`: the cast says only that the plan took the condition for a value. */
    private fun SqlNode.withoutCast(): SqlNode =
        if (isCastToBit() &&
            (this as SqlCall).operand<SqlNode>(0).isBoolean()
        ) {
            operand<SqlNode>(0).withoutCast()
        } else {
            this
        }

    private fun SqlNode.isCastToBit() = kind in CASTS && (this as SqlCall).targetType() == BIT.typeName.simple

    private fun SqlCall.targetType(): String? = (operand<SqlNode>(1) as? SqlDataTypeSpec)?.typeName?.simple

    /**
     * What a function takes is not known here, so its operands stay, but for an aggregate's. Nor is a condition made a
     * text: it is `true` elsewhere, and a `BIT` is `1`, so such a statement stays refused.
     */
    private fun SqlCall.isLeftAlone() =
        when {
            kind in CASTS -> targetType().orEmpty().contains("CHAR")
            operator is SqlFunction -> operator !is SqlAggFunction
            else -> operator === SqlStdOperatorTable.CONCAT
        }

    /** Whether [this] is a condition, or a value made of conditions, which both have to be written anew as a value. */
    private fun SqlNode.isBoolean(): Boolean =
        isCondition() ||
            isBooleanLiteral() ||
            (this is SqlCase && (thenOperands + elseOperand).any { it != null && it.isBoolean() }) ||
            (isCastToBit() && (this as SqlCall).operand<SqlNode>(0).isBoolean())

    private fun SqlNode.isCondition() =
        this is SqlBasicCall &&
            (kind in CONDITIONS || kind in CONNECTIVES || kind in TRUTH_TESTS || operator.name == SqlKind.BETWEEN.name)

    private fun SqlNode.isBooleanLiteral() = this is SqlLiteral && typeName == SqlTypeName.BOOLEAN && value != null

    private fun SqlNode.isNeverUnknown(): Boolean =
        kind in NEVER_UNKNOWN || (kind in CONNECTIVES && (this as SqlCall).operandList.all { it.isNeverUnknown() })

    private fun isOne(number: SqlNode) = SqlStdOperatorTable.EQUALS.createCall(POS, number, ONE)

    private fun not(condition: SqlNode): SqlNode =
        if (condition.kind ==
            SqlKind.NOT
        ) {
            (condition as SqlCall).operand(0)
        } else {
            SqlStdOperatorTable.NOT.createCall(POS, condition)
        }

    private fun choose(
        condition: SqlNode,
        then: SqlNode,
        otherwise: SqlNode,
    ) = SqlCase(POS, null, SqlNodeList.of(condition), SqlNodeList.of(then), otherwise)

    private fun choose(
        first: SqlNode,
        then: SqlNode,
        second: SqlNode,
        thenSecond: SqlNode,
    ) = SqlCase(POS, null, SqlNodeList.of(first, second), SqlNodeList.of(then, thenSecond), SqlLiteral.createNull(POS))

    private fun bit(number: SqlNode) = SqlStdOperatorTable.CAST.createCall(POS, number, BIT)

    private val POS = SqlParserPos.ZERO
    private val ONE = SqlLiteral.createExactNumeric("1", POS)
    private val ZERO = SqlLiteral.createExactNumeric("0", POS)
    private val BIT = SqlDataTypeSpec(SqlAlienSystemTypeNameSpec("BIT", SqlTypeName.BOOLEAN, POS), POS)
    private const val IIF = "IIF"
    private val CASTS = setOf(SqlKind.CAST, SqlKind.SAFE_CAST)
    private val CONNECTIVES = setOf(SqlKind.AND, SqlKind.OR, SqlKind.NOT)
    private val ASKS_FOR_TRUE = setOf(SqlKind.IS_TRUE, SqlKind.IS_NOT_TRUE)
    private val NEGATED_TESTS = setOf(SqlKind.IS_NOT_TRUE, SqlKind.IS_NOT_FALSE)
    private val TRUTH_TESTS = ASKS_FOR_TRUE + setOf(SqlKind.IS_FALSE, SqlKind.IS_NOT_FALSE)
    private val NEVER_UNKNOWN = TRUTH_TESTS + setOf(SqlKind.IS_NULL, SqlKind.IS_NOT_NULL, SqlKind.EXISTS)
    private val CONDITIONS =
        SqlKind.COMPARISON +
            setOf(SqlKind.IS_NULL, SqlKind.IS_NOT_NULL, SqlKind.EXISTS, SqlKind.LIKE)
}
