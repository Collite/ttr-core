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
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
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
 * Gives a parameter without a declared type its type, from what stands on the other side of an operator.
 *
 *     SELECT CAST(quantity + {p} AS FLOAT) FROM sales WHERE quantity < {q}
 *
 * The typed retry writes `CAST(? AS VARCHAR)` for both. A `+` joins as soon as one side is a text, so 1 and 5 gave 15.
 * At the other operators Calcite casts that text to the type of the other side, so 2.5 beside a whole number was 2.
 * Here the cast goes out again, and the value is taken as it is sent.
 *
 * Beside a number the parameter is a number. At a `+` it is a number of days beside a date, and it stays a text beside
 * a text. Any other operator beside a date or a text keeps the retry's cast. The same holds for a parameter inside a
 * call that hands its value on, such as `COALESCE({p}, 0)`. A `+` where nothing tells the type is refused.
 *
 * A parameter that an inner query selects is a text there, and cannot be changed any more. In a comparison it gets a
 * cast that keeps its decimals, and so it does in a product or a quotient with a float or a decimal. Beside a whole
 * number the value that is sent decides if the product is a whole one, so that is refused, and so is a `+`.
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
        when {
            node is SqlCase -> uniteValues(scope, node)
            node !is SqlCall -> return
            node.operator === TsqlPlusOperator || node.kind in BESIDE_A_NUMBER ->
                comparedWithEachOther(node).forEach { giveTypes(scope, node, it) }
        }
    }

    private fun giveTypes(
        scope: SqlValidatorScope,
        node: SqlCall,
        places: List<Place>,
    ) {
        val isPlus = node.operator === TsqlPlusOperator
        val undeclared = places.map { it.undeclared(scope) }
        if (undeclared.all { it == null }) return
        val told = places.map { it.typeTold(scope) }
        val known = told.filterNotNull()
        if (isPlus && known.any(SqlTypeUtil::inCharFamily)) return
        if (!isPlus && (known.isEmpty() || !known.all(SqlTypeUtil::isNumeric))) return
        val beside = known.takeIf { it.isNotEmpty() }?.let(validator.typeFactory::leastRestrictive)?.let(::typeBeside)
        val fromInnerQuery = if (isPlus) null else typeThatKeepsDecimals(node, known)
        undeclared.forEachIndexed { at, parameter ->
            if (parameter == null) return@forEachIndexed
            val put = places[at].put
            if (put == null) {
                // `price IN (SELECT {p})` has no place for a cast. Calcite's own is right but beside whole numbers.
                val isWhole = known.all(SqlTypeUtil::isIntType)
                if (isWhole) throw UndeclaredParameterException.selectedByInnerQuery(parameter)
                return@forEachIndexed
            }
            // Between numbers it is the type of both sides, or Calcite casts the smaller one.
            val type =
                (if (isPlus) told[at] else null) ?: beside ?: throw UndeclaredParameterException.nothingTells(parameter)
            put(withType(places[at].node, parameter, type, fromInnerQuery, scope))
        }
    }

    /** The values of a `CASE`, and so of a `COALESCE`, have one type. Without this the numbers would become texts. */
    private fun uniteValues(
        scope: SqlValidatorScope,
        case: SqlCase,
    ) {
        val parameter = undeclaredIn(case, scope) ?: return
        val type = typeToldBy(case, scope) ?: return
        if (SqlTypeUtil.inCharFamily(type)) return
        val fromInnerQuery = if (SqlTypeUtil.isNumeric(type)) typeThatKeepsDecimals(case, listOf(type)) else type
        withType(case, parameter, type, fromInnerQuery, scope)
    }

    /** An operand, or one column of a query that is an operand. A query has no [put]. */
    private inner class Place(
        val node: SqlNode,
        val column: Int = 0,
        val put: ((SqlNode) -> Unit)?,
    ) {
        fun undeclared(scope: SqlValidatorScope) =
            if (put == null) undeclaredInOutput(node, column) else undeclaredIn(node, scope)

        fun typeTold(scope: SqlValidatorScope): RelDataType? =
            when {
                put != null -> typeToldBy(node, scope)
                undeclared(scope) != null -> null
                else -> validator.deriveType(scope, node).let { if (it.isStruct) it.fieldList[column].type else it }
            }
    }

    /**
     * What stands against what: the operands, and for an `IN` the left one and each value of its list. In
     * `(a, b) IN (SELECT c, d …)` it is `a` and `c`, and `b` and `d`. [ParameterPairs] has taken the other pairs apart.
     */
    private fun comparedWithEachOther(call: SqlCall): List<List<Place>> {
        val row = call.operand<SqlNode>(0) as? SqlCall
        if (row?.kind == SqlKind.ROW && call.operandCount() == 2) {
            val query = call.operand<SqlNode>(1)
            return if (query.kind.belongsTo(SqlKind.QUERY)) {
                row.operandList.mapIndexed { at, side ->
                    listOf(placeOf(side) { row.setOperand(at, it) }, Place(query, at, put = null))
                }
            } else {
                emptyList()
            }
        }
        return listOf(
            call.operandList.flatMapIndexed { at, side ->
                if (side is SqlNodeList) {
                    side.filterNotNull().mapIndexed { i, value -> placeOf(value) { side[i] = it } }
                } else {
                    listOf(placeOf(side) { call.setOperand(at, it) })
                }
            },
        )
    }

    private fun placeOf(
        node: SqlNode,
        put: (SqlNode) -> Unit,
    ) = Place(node, put = put.takeUnless { node.kind.belongsTo(SqlKind.QUERY) })

    /** What a parameter of an inner query is cast to, or `null` where no cast is right for 2 and for 2.5. */
    private fun typeThatKeepsDecimals(
        call: SqlCall,
        beside: List<RelDataType>,
    ): RelDataType? =
        when {
            beside.any(SqlTypeUtil::isApproximateNumeric) -> validator.typeFactory.createSqlType(SqlTypeName.DOUBLE)
            call.kind in ARITHMETIC && beside.all(SqlTypeUtil::isIntType) -> null
            else -> validator.typeFactory.createSqlType(SqlTypeName.DECIMAL, WIDE_PRECISION, WIDE_SCALE)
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
            query is SqlCall && query.kind == SqlKind.VALUES ->
                query.operandList.firstNotNullOfOrNull { row ->
                    UndeclaredParameter.inCast((row as? SqlCall)?.operandList?.getOrNull(at))
                }
            else -> null
        }

    /** The type that [node] has whatever the undeclared parameters in it are, or `null` where they decide it. */
    private fun typeToldBy(
        node: SqlNode,
        scope: SqlValidatorScope,
    ): RelDataType? {
        if (undeclaredIn(node, scope) == null) {
            val type = validator.deriveType(scope, node)
            // An inner query has a row, and its one column is what is compared.
            return if (type.isStruct) type.fieldList.singleOrNull()?.type else type
        }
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
        fromInnerQuery: RelDataType?,
        scope: SqlValidatorScope,
    ): SqlNode {
        UndeclaredParameter.inCast(node)?.let { return bare(it, type) }

        fun inner(value: SqlNode) =
            undeclaredIn(value, scope)?.let { withType(value, it, type, fromInnerQuery, scope) } ?: value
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
        if (places.isEmpty()) return castOf(node, undeclared, fromInnerQuery)
        places.forEach { (node as SqlCall).setOperand(it, inner(node.operand(it))) }
        return node
    }

    private fun castOf(
        selected: SqlNode,
        undeclared: UndeclaredParameter,
        type: RelDataType?,
    ): SqlNode {
        if (type == null) throw UndeclaredParameterException.selectedByInnerQuery(undeclared)
        val position = selected.parserPosition
        val target = SqlTypeUtil.convertTypeToSpec(type)
        return SqlStdOperatorTable.CAST.createCall(position, selected, target)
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
        val ARITHMETIC = setOf(SqlKind.TIMES, SqlKind.DIVIDE)

        // What Calcite casts a text to beside a decimal: 19 places before the point and 19 behind it.
        const val WIDE_PRECISION = 38
        const val WIDE_SCALE = 19

        val BESIDE_A_NUMBER =
            SqlKind.COMPARISON + SqlKind.TIMES + SqlKind.DIVIDE + SqlKind.BETWEEN + SqlKind.IN + SqlKind.NOT_IN +
                SqlKind.IS_DISTINCT_FROM + SqlKind.IS_NOT_DISTINCT_FROM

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
