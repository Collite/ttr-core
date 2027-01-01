// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.SqlNodeList
import org.apache.calcite.sql.SqlOperator
import org.apache.calcite.sql.SqlSelect
import org.apache.calcite.sql.SqlUtil
import org.apache.calcite.sql.SqlWith
import org.apache.calcite.sql.SqlWithItem
import org.apache.calcite.sql.`fun`.SqlCase
import org.apache.calcite.sql.`fun`.SqlInternalOperators
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.apache.calcite.sql.util.SqlShuttle
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.sql.validate.SqlValidatorScope
import org.tatrman.translator.functions.ConditionalOperators
import org.tatrman.translator.functions.TsqlPlusOperator
import org.tatrman.translator.params.UndeclaredParameter
import org.tatrman.translator.params.UndeclaredParameterException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Gives a parameter without a declared type its type at a `+`, from what stands on the other side.
 *
 *     SELECT CAST(quantity + {p} AS FLOAT) FROM sales
 *
 * The typed retry writes `CAST(? AS VARCHAR)` there, and `+` joins as soon as one side is a text, so 1 and 5 gave 15.
 * Beside a number the parameter is a number, beside a date it is a number of days. Beside a text it stays a text. The
 * same holds for a parameter inside a call that hands its value on, such as `COALESCE({p}, 0)`. Where nothing tells
 * the type, or the parameter stands in an inner query, where it cannot be changed any more, the statement is refused.
 *
 * It has to run before the validator looks at the operands, for that writes casts into a `CASE` of two types.
 */
internal class UndeclaredOperands(
    private val validator: SqlValidator,
) {
    private val typed = Collections.newSetFromMap(IdentityHashMap<SqlNode, Boolean>())

    /** Its type is settled, and the validator's guess from the first operand must not replace it. */
    fun isTyped(node: SqlNode): Boolean = node in typed

    fun giveTypes(
        scope: SqlValidatorScope,
        node: SqlNode,
    ) {
        if (node !is SqlCall || node.operator !in OPERATORS) return
        val operands = node.operandList
        val undeclared = operands.map { undeclaredIn(it, scope) }
        if (undeclared.all { it == null }) return
        val told = operands.map { typeToldBy(it, scope) }
        if (told.any { it != null && SqlTypeUtil.inCharFamily(it) }) return
        undeclared.forEachIndexed { at, parameter ->
            if (parameter != null) {
                val type =
                    told[at] ?: told[1 - at]?.let(::typeBeside) ?: throw UndeclaredParameterException(parameter.name)
                node.setOperand(at, withType(operands[at], parameter, type, scope))
            }
        }
    }

    /** The undeclared parameter whose value [node] is or can be, or `null`. */
    private fun undeclaredIn(
        node: SqlNode?,
        scope: SqlValidatorScope,
    ): UndeclaredParameter? =
        UndeclaredParameter.inCast(node) ?: when {
            node is SqlIdentifier -> undeclaredInColumn(node, scope)
            node !is SqlCall -> null
            node.kind == SqlKind.SCALAR_QUERY -> undeclaredInOutput(node.operand(0), 0)
            node.kind.belongsTo(SqlKind.QUERY) -> undeclaredInOutput(node, 0)
            else -> handedOn(node).firstNotNullOfOrNull { undeclaredIn(it, scope) }
        }

    private fun undeclaredInColumn(
        column: SqlIdentifier,
        scope: SqlValidatorScope,
    ): UndeclaredParameter? {
        if (column.isStar) return null
        val qualified = scope.fullyQualify(column)
        val query = qualified.namespace?.resolve() ?: return null
        val at = query.rowType.fieldNames.indexOf(qualified.identifier.names.last())
        return query.node?.let { undeclaredInOutput(it, at) }
    }

    private fun undeclaredInOutput(
        query: SqlNode,
        at: Int,
    ): UndeclaredParameter? =
        when {
            query is SqlSelect ->
                query.selectList.getOrNull(at)?.let {
                    undeclaredIn(SqlUtil.stripAs(it), requireNotNull(validator.getSelectScope(query)))
                }
            query is SqlWith -> undeclaredInOutput(query.body, at)
            query is SqlWithItem -> undeclaredInOutput(query.query, at)
            query is SqlCall && query.kind == SqlKind.AS -> undeclaredInOutput(query.operand(0), at)
            query is SqlCall && query.kind in SqlKind.SET_QUERY ->
                query.operandList.firstNotNullOfOrNull { undeclaredInOutput(it, at) }
            else -> null
        }

    /** The type that [node] has whatever the undeclared parameters in it are, or `null` where they decide it. */
    private fun typeToldBy(
        node: SqlNode,
        scope: SqlValidatorScope,
    ): RelDataType? {
        if (undeclaredIn(node, scope) == null) return validator.deriveType(scope, node)
        if (node !is SqlCall || UndeclaredParameter.inCast(node) != null) return null
        val types = handedOn(node).mapNotNull { typeToldBy(it, scope) }
        return types.firstOrNull(SqlTypeUtil::inCharFamily)
            ?: types.takeIf { it.isNotEmpty() }?.let(validator.typeFactory::leastRestrictive)
    }

    private fun typeBeside(other: RelDataType): RelDataType? =
        when {
            SqlTypeUtil.isNumeric(other) -> other
            SqlTypeUtil.isDatetime(other) -> validator.typeFactory.createSqlType(SqlTypeName.BIGINT)
            SqlTypeUtil.isInterval(other) -> validator.typeFactory.createSqlType(SqlTypeName.TIMESTAMP)
            else -> null
        }

    private fun withType(
        node: SqlNode,
        undeclared: UndeclaredParameter,
        type: RelDataType,
        scope: SqlValidatorScope,
    ): SqlNode {
        UndeclaredParameter.inCast(node)?.let { return bare(it, type) }

        fun inner(value: SqlNode) = undeclaredIn(value, scope)?.let { withType(value, it, type, scope) } ?: value
        if (node is SqlCase) {
            node.setOperand(
                THEN,
                SqlNodeList(node.thenOperands.filterNotNull().map(::inner), node.thenOperands.parserPosition),
            )
            node.setOperand(ELSE, node.elseOperand?.let(::inner))
            // `COALESCE` and `NULLIF` have the same `?` in their condition.
            node.setOperand(WHEN, node.whenOperands.accept(bareWhereTyped))
            return node
        }
        val places = (node as? SqlCall)?.let(::placesHandedOn).orEmpty()
        if (places.isEmpty()) throw UndeclaredParameterException(undeclared.name)
        places.forEach { (node as SqlCall).setOperand(it, inner(node.operand(it))) }
        return node
    }

    private fun bare(
        parameter: UndeclaredParameter,
        type: RelDataType,
    ): SqlDynamicParam {
        validator.setValidatedNodeType(parameter, validator.typeFactory.createTypeWithNullability(type, true))
        typed += parameter
        return parameter
    }

    private val bareWhereTyped =
        object : SqlShuttle() {
            override fun visit(call: SqlCall): SqlNode? {
                val parameter = UndeclaredParameter.inCast(call) ?: return super.visit(call)
                val same = typed.firstOrNull { (it as UndeclaredParameter).index == parameter.index } ?: return call
                return bare(parameter, validator.getValidatedNodeType(same))
            }
        }

    /** What the value of [call] can be: the branches of a `CASE`, each value of a `COALESCE`, the operand of a `MAX`. */
    private fun handedOn(call: SqlCall): List<SqlNode> {
        val values =
            if (call is SqlCase) {
                call.thenOperands + call.elseOperand
            } else {
                placesHandedOn(call).map { call.operand<SqlNode>(it) }
            }
        return values.filterNotNull().filterNot { SqlUtil.isNullLiteral(it, false) }
    }

    private fun placesHandedOn(call: SqlCall): List<Int> =
        when {
            call.kind in FIRST || call.operator === SqlInternalOperators.CAST_NOT_NULL -> listOf(0)
            call.operator === ConditionalOperators.ISNULL -> call.operandList.indices.toList()
            call.operator in EACH_BUT_FIRST -> call.operandList.indices.drop(1)
            else -> emptyList()
        }

    private companion object {
        val OPERATORS = setOf(TsqlPlusOperator)

        // Which operands a call hands on, beside `ISNULL`, which hands on both.
        val EACH_BUT_FIRST = setOf<SqlOperator>(ConditionalOperators.IIF, ConditionalOperators.CHOOSE)
        val FIRST =
            setOf(
                SqlKind.MAX,
                SqlKind.MIN,
                SqlKind.OVER,
                SqlKind.LAG,
                SqlKind.LEAD,
                SqlKind.FIRST_VALUE,
                SqlKind.LAST_VALUE,
            )

        // The places in a SqlCase.
        const val WHEN = 1
        const val THEN = 2
        const val ELSE = 3
    }
}
