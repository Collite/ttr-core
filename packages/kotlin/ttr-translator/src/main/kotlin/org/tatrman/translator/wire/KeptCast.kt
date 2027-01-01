// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexDynamicParam
import org.apache.calcite.rex.RexInputRef
import org.apache.calcite.rex.RexLiteral
import org.apache.calcite.rex.RexNode
import org.apache.calcite.rex.RexUtil
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.SqlFunctionCategory
import org.apache.calcite.sql.SqlKind
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes
import org.apache.calcite.sql.type.SqlTypeCoercionRule
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.tatrman.translator.framework.RelTreeRexShuttle

/**
 * A `CAST` (or, [safe], a `TRY_CAST`) of a plan whose value can be NULL, under an operator of its own from the decode
 * until the plan is written again. So is one of a statement that is read, where the simplifier would drop it
 * ([ofStatement]).
 *
 * Calcite's simplifier drops a nullable cast to the type that its operand has already. That type is the model's and
 * Calcite's own, and the database may have another: PostgreSQL's `SUM` of a BIGINT and its `AVG` are NUMERIC, so
 * `CAST(SUM(x) AS BIGINT) / 2` without the cast is another division. A cast that says it is never NULL stays, but then
 * the simplifier drops the checks for NULL around it. It knows nothing of this operator and leaves both.
 */
internal class KeptCast private constructor(
    val safe: Boolean,
    target: RelDataType,
) : SqlFunction(
        // The name holds the type: two casts of one value are equal only with the same type.
        "${if (safe) "TRY_CAST" else "CAST"} AS ${target.fullTypeString}",
        SqlKind.OTHER_FUNCTION,
        ReturnTypes.explicit(target),
        null,
        OperandTypes.ANY,
        SqlFunctionCategory.USER_DEFINED_FUNCTION,
    ) {
    companion object {
        /** [cast] under this operator; as it is where the simplifier keeps it (a parameter's) or folds it rightly. */
        fun of(
            rexBuilder: RexBuilder,
            cast: RexNode,
        ): RexNode {
            if (cast !is RexCall || cast.kind !in CASTS || !cast.type.isNullable) return cast
            val operand = cast.operands[0]
            if (operand is RexLiteral || operand is RexDynamicParam) return cast
            return kept(rexBuilder, cast)
        }

        /**
         * [cast], which the author of a statement wrote around a computed value, under this operator where the value
         * has the cast's type for Calcite already. The database can have another for it: an average of whole numbers
         * has decimals.
         */
        fun ofStatement(
            rexBuilder: RexBuilder,
            cast: RexNode,
        ): RexNode {
            if (cast !is RexCall || cast.kind !in CASTS) return cast
            val operand = cast.operands[0]
            if (operand is RexLiteral || operand is RexDynamicParam) return cast
            return if (SqlTypeUtil.equalSansNullability(operand.type, cast.type)) kept(rexBuilder, cast) else cast
        }

        private fun kept(
            rexBuilder: RexBuilder,
            cast: RexCall,
        ): RexNode = rexBuilder.makeCall(cast.type, KeptCast(cast.kind == SqlKind.SAFE_CAST, cast.type), cast.operands)

        /** The name that Calcite infers for a column: a cast column keeps its name. */
        fun inferredName(
            node: RexNode,
            input: RelNode,
        ): String? {
            if ((node as? RexCall)?.operator !is KeptCast) return null
            var value: RexNode = node
            while (value is RexCall && (value.kind == SqlKind.CAST || (value.operator as? KeptCast)?.safe == false)) {
                value = value.operands[0]
            }
            return (value as? RexInputRef)?.let { input.rowType.fieldNames[it.index] }
        }

        /** [rel] with ordinary casts, as it is written. */
        fun restore(rel: RelNode): RelNode {
            val rexBuilder = rel.cluster.rexBuilder
            return object : RelTreeRexShuttle() {
                override fun visitCall(call: RexCall): RexNode {
                    val visited = super.visitCall(call)
                    val cast = (visited as? RexCall)?.operator as? KeptCast ?: return visited
                    val operand = visited.operands[0].let { if (cast.safe) it else withoutLossless(it, visited.type) }
                    return rexBuilder.makeAbstractCast(SqlParserPos.ZERO, visited.type, operand, cast.safe)
                }
            }.rewrite(rel)
        }

        /**
         * What a cast to [target] casts: `x` for a [operand] `CAST(x AS …)` that loses nothing of `x`. It is the
         * simplifier's own rule for two casts, one in the other, so that their text is the one it always wrote.
         */
        private fun withoutLossless(
            operand: RexNode,
            target: RelDataType,
        ): RexNode {
            if (!RexUtil.isLosslessCast(operand)) return operand
            val value = (operand as RexCall).operands[0]
            val cutsOrPads = operand.type.sqlTypeName == SqlTypeName.CHAR && target.sqlTypeName != SqlTypeName.CHAR
            val castable = SqlTypeCoercionRule.instance().canApplyFrom(value.type.sqlTypeName, target.sqlTypeName)
            return if (castable && !cutsOrPads) value else operand
        }

        private val CASTS = setOf(SqlKind.CAST, SqlKind.SAFE_CAST)
    }
}
