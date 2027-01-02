// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rel.type.RelDataTypeFactory
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexDynamicParam
import org.apache.calcite.rex.RexLiteral
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.`fun`.SqlInternalOperators
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.apache.calcite.sql2rel.SqlRexContext
import org.apache.calcite.sql2rel.SqlRexConvertlet
import org.apache.calcite.sql2rel.SqlRexConvertletTable
import org.apache.calcite.sql2rel.StandardConvertletTable
import org.tatrman.translator.wire.KeptCast
import org.tatrman.translator.wire.UnwrittenCast

/**
 * Leaves out the casts that Calcite adds where two exact numbers of different types meet.
 *
 * Calcite gives both sides one type of its own choice, and that type can be too small: `CASE WHEN q > 5 THEN q
 * ELSE 4.7 END` went out with `CAST(4.7 AS …)` to a type without decimals, and the database gave 4. Every database
 * finds the common type of two exact numbers itself, and loses nothing. So the statement has the casts that its
 * author wrote, and no others between exact numbers.
 *
 * An author's cast to an exact number is a [KeptCast] from the first reading until the statement is written. So an
 * ordinary one is Calcite's:
 *  - the validator does not add a needless one ([TsqlTypeCoercion.needToCast]), nor does the step from the syntax tree
 *    to the plan (the convertlets here): [isNeedless];
 *  - the one that a `COALESCE` puts around its first values is an [UnwrittenCast] from the start;
 *  - those of the simplifier, which gives a shortened expression the type that it had, are left out as the plan is
 *    written ([written]), and as the statement is: [isImplied].
 */
internal object ImpliedNumericCasts : SqlRexConvertletTable {
    /**
     * Whether an exact number of type [from] can stand where Calcite wants [to]. Not where a decimal would become a
     * whole number, or a whole number a smaller one: that changes the value, so it is never left out.
     */
    fun isNeedless(
        from: RelDataType,
        to: RelDataType,
    ): Boolean =
        SqlTypeUtil.isExactNumeric(from) &&
            SqlTypeUtil.isExactNumeric(to) &&
            (SqlTypeUtil.isDecimal(to) || (!SqlTypeUtil.isDecimal(from) && to.precision >= from.precision))

    /**
     * Whether [rex] is a cast of the simplifier's own that can go: one to the same type, which says only whether the
     * value can be NULL, or one of a decimal to another. It makes the second of `q / 7.0 * 1.0`, and the type of that
     * product keeps too few digits. Not one of a whole number: `q * 1.0 / 7` is a cast too then, and without it the
     * database divides whole numbers.
     *
     * A cast of a parameter says its type, and so does one of a NULL. One to the type of a parameter without a type is
     * always the simplifier's, for no statement can name it.
     */
    fun isImplied(rex: RexNode): Boolean {
        if (rex !is RexCall || rex.kind != SqlKind.CAST) return false
        if (rex.type.sqlTypeName == SqlTypeName.ANY) return true
        if (isCaseWithUntyped(rex.operands[0]) && differOnlyInNull(rex.type, rex.operands[0].type)) return true
        if (!SqlTypeUtil.isExactNumeric(rex.type)) return false
        val value = rex.operands[0]
        if (value is RexLiteral || value is RexDynamicParam) return false
        return SqlTypeUtil.equalSansNullability(value.type, rex.type) ||
            (SqlTypeUtil.isDecimal(value.type) && SqlTypeUtil.isDecimal(rex.type))
    }

    /** An author's cast leaves it open if the value can be NULL, as it was. The simplifier's own says just that. */
    private fun differOnlyInNull(
        one: RelDataType,
        other: RelDataType,
    ) = one.isNullable != other.isNullable && SqlTypeUtil.equalSansNullability(one, other)

    private fun isCaseWithUntyped(value: RexNode): Boolean =
        value is RexCall &&
            value.kind == SqlKind.CASE &&
            value.operands.any { isUntyped(written(it)) }

    private fun isUntyped(value: RexNode) = value is RexDynamicParam && value.type.sqlTypeName == SqlTypeName.ANY

    /** [rex] as a plan has it, without the casts of Calcite's own around it. */
    fun written(rex: RexNode): RexNode {
        var value = rex
        while (value is RexCall && (value.operator is UnwrittenCast || isImplied(value))) value = value.operands[0]
        return value
    }

    override fun get(call: SqlCall): SqlRexConvertlet? {
        if (call.operator === SqlInternalOperators.CAST_NOT_NULL) return NeverNull
        if (call.kind == SqlKind.AVG) return Average
        val standard = StandardConvertletTable.INSTANCE.get(call) ?: return null
        return SqlRexConvertlet { context, converted ->
            val value = standard.convertCall(OwnTypes(context), converted)
            if (call.kind in CASTS) KeptCast.ofStatement(context.rexBuilder, value) else value
        }
    }

    /**
     * The first value of a `COALESCE`, which Calcite casts to say that it is not NULL there. It has the type that
     * Calcite takes the value for, and that can be too small: the sum of a parameter and a whole number, or the average
     * of whole numbers, is a whole number for Calcite and has decimals in the database.
     */
    private val NeverNull =
        SqlRexConvertlet { context, call ->
            val value = context.convertExpression(call.operand(0))
            val neverNull = context.typeFactory.createTypeWithNullability(value.type, false)
            when {
                value.type == neverNull -> value
                SqlTypeUtil.isExactNumeric(value.type) -> UnwrittenCast.of(context.rexBuilder, neverNull, value)
                else -> context.rexBuilder.makeNotNull(value)
            }
        }

    /**
     * An average over a window, as the author wrote it. Calcite divides a sum by a count instead. Between whole numbers
     * that is a whole number in the database, and the sum gets the type of the column, which can be too small for it.
     */
    private val Average =
        SqlRexConvertlet { context, call ->
            context.rexBuilder.makeCall(
                context.validator.getValidatedNodeType(call),
                SqlStdOperatorTable.AVG,
                listOf(context.convertExpression(call.operand(0))),
            )
        }

    private val CASTS = setOf(SqlKind.CAST, SqlKind.SAFE_CAST)

    /** The context of a convertlet with a builder that adds no needless cast. */
    private class OwnTypes(
        context: SqlRexContext,
    ) : SqlRexContext by context {
        private val builder = OwnTypesRexBuilder(context.typeFactory)

        override fun getRexBuilder(): RexBuilder = builder
    }

    /** A cast that the author wrote does not come through `ensureType`, so it stays. */
    private class OwnTypesRexBuilder(
        typeFactory: RelDataTypeFactory,
    ) : RexBuilder(typeFactory) {
        override fun ensureType(
            type: RelDataType,
            node: RexNode,
            matchNullability: Boolean,
        ): RexNode = if (isNeedless(node.type, type)) node else super.ensureType(type, node, matchNullability)

        override fun ensureType(
            pos: SqlParserPos,
            type: RelDataType,
            node: RexNode,
            matchNullability: Boolean,
        ): RexNode = if (isNeedless(node.type, type)) node else super.ensureType(pos, type, node, matchNullability)
    }
}
