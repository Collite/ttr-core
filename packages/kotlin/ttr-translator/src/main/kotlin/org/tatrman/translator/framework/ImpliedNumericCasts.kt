// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rel.type.RelDataTypeFactory
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.SqlTypeUtil
import org.apache.calcite.sql2rel.SqlRexContext
import org.apache.calcite.sql2rel.SqlRexConvertlet
import org.apache.calcite.sql2rel.SqlRexConvertletTable
import org.apache.calcite.sql2rel.StandardConvertletTable

/**
 * Leaves out the casts that Calcite adds where two exact numbers of different types meet.
 *
 * Calcite gives both sides one type of its own choice, and that type can be too small: `CASE WHEN q > 5 THEN q
 * ELSE 4.7 END` went out with `CAST(4.7 AS …)` to a type without decimals, and the database gave 4. Every database
 * finds the common type of two exact numbers itself, and loses nothing. So the statement has the casts that its
 * author wrote, and no others between exact numbers.
 *
 * Calcite adds such casts in two places, and each asks [isNeedless]: the validator ([TsqlTypeCoercion.needToCast])
 * and the step from the syntax tree to the plan (the convertlets here).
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

    override fun get(call: SqlCall): SqlRexConvertlet? {
        val standard = StandardConvertletTable.INSTANCE.get(call) ?: return null
        return SqlRexConvertlet { context, converted -> standard.convertCall(OwnTypes(context), converted) }
    }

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
