// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rel.type.RelDataTypeFactory
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.SqlTypeUtil
import org.apache.calcite.sql2rel.SqlRexContext
import org.apache.calcite.sql2rel.SqlRexConvertlet
import org.apache.calcite.sql2rel.SqlRexConvertletTable
import org.apache.calcite.sql2rel.StandardConvertletTable
import org.tatrman.translator.wire.KeptCast

/**
 * Leaves out the casts that Calcite adds where two exact numbers of different types meet.
 *
 * Calcite gives both sides one type of its own choice, and that type can be too small: `CASE WHEN q > 5 THEN q
 * ELSE 4.7 END` went out with `CAST(4.7 AS …)` to a type without decimals, and the database gave 4. Every database
 * finds the common type of two exact numbers itself, and loses nothing. So the statement has the casts that its
 * author wrote, and no others between exact numbers.
 *
 * Calcite adds such casts in three places, and each asks [isNeedless]: the validator ([TsqlTypeCoercion.needToCast]),
 * the step from the syntax tree to the plan (the convertlets here), and its rewriting of a `COALESCE`, whose casts are
 * left out as the plan is written ([withoutNeverNull]).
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
     * What [rex] casts, where the cast is the one that Calcite writes around the first values of a `COALESCE`, to
     * say that they are not NULL there. It has the type that Calcite takes the value for, and that can be too small:
     * the sum of a parameter and a whole number, or the average of whole numbers, is a whole number for Calcite and
     * has decimals in the database. A cast that the author wrote can be NULL where its value can, so it is never
     * taken for one of these.
     */
    fun withoutNeverNull(rex: RexNode): RexNode {
        if (rex !is RexCall || rex.kind != SqlKind.CAST || rex.type.isNullable) return rex
        val value = rex.operands[0]
        val neverNullAlone = value.type.isNullable && SqlTypeUtil.equalSansNullability(value.type, rex.type)
        return if (neverNullAlone && SqlTypeUtil.isExactNumeric(value.type)) value else rex
    }

    override fun get(call: SqlCall): SqlRexConvertlet? {
        val standard = StandardConvertletTable.INSTANCE.get(call) ?: return null
        return SqlRexConvertlet { context, converted ->
            val value = standard.convertCall(OwnTypes(context), converted)
            if (castsAComputedNumber(call, value)) KeptCast.ofStatement(context.rexBuilder, value) else value
        }
    }

    /**
     * A cast that the author wrote around a computed number stays, though Calcite takes the number for one of that type
     * already. A column has its type from the model, so a cast to the same says nothing new.
     */
    private fun castsAComputedNumber(
        call: SqlCall,
        value: RexNode,
    ): Boolean =
        call.kind in setOf(SqlKind.CAST, SqlKind.SAFE_CAST) &&
            call.operandList[0] !is SqlIdentifier &&
            SqlTypeUtil.isExactNumeric(value.type)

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
