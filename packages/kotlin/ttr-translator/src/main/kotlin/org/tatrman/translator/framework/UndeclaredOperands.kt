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
import org.apache.calcite.sql.`fun`.SqlInternalOperators.CAST_NOT_NULL
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.apache.calcite.sql.util.SqlShuttle
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.sql.validate.SqlValidatorScope
import org.tatrman.translator.functions.ConditionalOperators
import org.tatrman.translator.functions.TsqlPlusOperator
import org.tatrman.translator.params.KindsInCase
import org.tatrman.translator.params.UndeclaredParameter
import org.tatrman.translator.params.UndeclaredParameterException
import org.tatrman.translator.wire.UnwrittenCast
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
    /** The settled types. Calcite's own note of one is lost when it reads the cast around the same `?` once more. */
    private val typed = IdentityHashMap<SqlNode, RelDataType>()

    /** Its type is settled, and the validator's guess from the first operand must not replace it. */
    fun isTyped(node: SqlNode): Boolean = node in typed.keys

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
        val isBesideNumbers = known.isNotEmpty() && known.all(SqlTypeUtil::isNumeric)
        if (!isPlus || isBesideNumbers) {
            undeclared.forEachIndexed { at, parameter ->
                known.forEach {
                    parameter?.kinds?.add(
                        parameter.name,
                        kindOf(it),
                        isInCase = places[at].node is SqlCase,
                    )
                }
            }
        }
        if (!isPlus && !isBesideNumbers) return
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
            if (isBesideNumbers && parameter.kinds.isLeft(parameter.name)) {
                // Calcite would cast it to the type of the whole number, and 2.5 would be 2.
                val losesDecimals = node.kind !in ARITHMETIC && known.all(SqlTypeUtil::isIntType)
                if (isPlus || losesDecimals) put(castOf(places[at].node, parameter, wideDecimal()))
                return@forEachIndexed
            }
            // Between numbers it is the type of both sides, or Calcite casts the smaller one.
            val type =
                (if (isPlus) told[at] else null) ?: beside ?: throw UndeclaredParameterException.nothingTells(parameter)
            val value = withType(places[at].node, parameter, type, fromInnerQuery, scope)
            // A product of an exact amount and a float is a float, so there the value is an exact number too. Not with an
            // amount among its own values: that one may have more digits before the point than the cast has room for.
            val hasAmount = told[at]?.let(SqlTypeUtil::isDecimal) == true
            val isExact = node.kind in ARITHMETIC && SqlTypeUtil.isDecimal(type) && !hasAmount
            put(if (isExact) castOf(value, parameter, wideDecimal()) else value)
        }
    }

    /** The values of a `CASE`, and so of a `COALESCE`, have one type. Without this the numbers would become texts. */
    private fun uniteValues(
        scope: SqlValidatorScope,
        case: SqlCase,
    ) {
        val parameter = undeclaredIn(case, scope) ?: return
        // The parameter can stay a text below, and Calcite makes texts of a date and a number beside it then. With a text
        // among them that is what the author means.
        val types = handedOn(case).mapNotNull { typeToldBy(it, scope) }
        if (types.none(SqlTypeUtil::inCharFamily)) NumberBesideDate.refuse(case, types)
        if (parameter.kinds.isLeft(parameter.name)) return
        val type = typeToldBy(case, scope) ?: typeInCondition(case, parameter, scope) ?: return
        parameter.kinds.add(parameter.name, kindOf(type), isInCase = true)
        // A date keeps the retry's text: an empty value would need a cast, and one to TIMESTAMP gives a date a time.
        if (!SqlTypeUtil.isNumeric(type) && !SqlTypeUtil.isBoolean(type)) return
        val fromInnerQuery = if (SqlTypeUtil.isNumeric(type)) wideDecimal() else type
        withType(case, parameter, type, fromInnerQuery, scope)
    }

    private fun kindOf(type: RelDataType): KindsInCase.Kind =
        when {
            SqlTypeUtil.isNumeric(type) -> KindsInCase.Kind.NUMBER
            SqlTypeUtil.isBoolean(type) -> KindsInCase.Kind.BOOL
            else -> KindsInCase.Kind.TEXT
        }

    /** `NULLIF({p}, price)` is a `CASE` whose one value is the parameter, and what it is compared with tells its type. */
    private fun typeInCondition(
        case: SqlCase,
        parameter: UndeclaredParameter,
        scope: SqlValidatorScope,
    ): RelDataType? {
        case.whenOperands.filterNotNull().forEach { giveTypes(scope, it) }
        var found: RelDataType? = null
        case.whenOperands.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(param: SqlDynamicParam) {
                    if (param.index == parameter.index) typed[param]?.let { found = it }
                }
            },
        )
        return found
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
            else -> wideDecimal()
        }

    private fun wideDecimal() = validator.typeFactory.createSqlType(SqlTypeName.DECIMAL, WIDE_PRECISION, WIDE_SCALE)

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
            node.setOperand(WHEN, node.whenOperands.accept(WhereTyped(scope, ::inner)))
            if (SqlTypeUtil.isApproximateNumeric(type)) leaveTypesToTheDatabase(node, type, scope)
            return node
        }
        val places = (node as? SqlCall)?.let(::placesHandedOn).orEmpty()
        if (places.isEmpty()) return castOf(node, undeclared, fromInnerQuery)
        // A `COALESCE` has one such node at two places, of which the other still has to get its type.
        if (isChecked(node)) return CAST_NOT_NULL.createCall(node.parserPosition, inner(valueOf(node)))
        places.forEach { (node as SqlCall).setOperand(it, inner(node.operand(it))) }
        return node
    }

    /**
     * No value of [case] is cast to [type], which is a float for the plan alone: the model calls an exact column so too,
     * and the cast would take its digits. A database finds the common type of its own columns. Calcite casts the whole
     * numbers among the values, and each one that a `COALESCE` has checked, so both are numbers in that type already.
     */
    private fun leaveTypesToTheDatabase(
        case: SqlCase,
        type: RelDataType,
        scope: SqlValidatorScope,
    ) {
        fun number(value: SqlNode): SqlNode {
            if (SqlUtil.isNullLiteral(value, false)) return value
            val isChecked = isChecked(value)
            val own = if (isChecked) valueOf(value) else value
            val found = validator.deriveType(scope, own)
            if (!SqlTypeUtil.isNumeric(found) || (!isChecked && SqlTypeUtil.isApproximateNumeric(found))) return value
            val canBeNull = found.isNullable && !isChecked
            return UnwrittenCast.of(validator.typeFactory.createTypeWithNullability(type, canBeNull), own)
        }
        val values = case.thenOperands
        case.setOperand(THEN, SqlNodeList(values.filterNotNull().map(::number), values.parserPosition))
        case.setOperand(ELSE, case.elseOperand?.let(::number))
    }

    /** A value that a `COALESCE` has checked for an empty one. */
    private fun isChecked(value: SqlNode) = value is SqlCall && value.operator === CAST_NOT_NULL

    private fun valueOf(checked: SqlNode): SqlNode = (checked as SqlCall).operand(0)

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
        val canBeNull = validator.typeFactory.createTypeWithNullability(type, true)
        validator.setValidatedNodeType(parameter, canBeNull)
        typed[parameter] = canBeNull
        return parameter
    }

    /** Gives a parameter whose type is settled the same type in a condition, and [inValues] gives it in a `CASE` there. */
    private inner class WhereTyped(
        private val scope: SqlValidatorScope,
        private val inValues: (SqlNode) -> SqlNode,
    ) : SqlShuttle() {
        override fun visit(call: SqlCall): SqlNode? {
            // An inner query has tables that [scope] does not know, and gives its own values their types.
            if (call.kind.belongsTo(SqlKind.QUERY)) return call
            val parameter = UndeclaredParameter.inCast(call)
            if (parameter == null) {
                val isSettled = call is SqlCase && typedLike(undeclaredIn(call, scope)) != null
                return if (isSettled) inValues(call) else super.visit(call)
            }
            return typedLike(parameter)?.let { bare(parameter, it) } ?: call
        }

        private fun typedLike(parameter: UndeclaredParameter?): RelDataType? =
            parameter?.let {
                typed.entries
                    .firstOrNull { (node, _) ->
                        (node as UndeclaredParameter).index == it.index
                    }?.value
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
            call.kind in FIRST || call.operator === CAST_NOT_NULL -> listOf(0)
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
