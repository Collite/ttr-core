// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import org.apache.calcite.plan.Strong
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
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes
import org.apache.calcite.sql.type.SqlTypeCoercionRule
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.tatrman.translator.framework.ImpliedNumericCasts
import org.tatrman.translator.framework.RelTreeRexShuttle
import java.util.function.Supplier

/**
 * A `CAST` (or, [safe], a `TRY_CAST`) of a plan whose value can be NULL or is an exact number, under an operator of its
 * own from the decode until the plan is written again. So is one that makes an exact number in a statement that is read
 * ([ofStatement]).
 *
 * Calcite's simplifier drops a nullable cast to the type that its operand has already. That type is the model's and
 * Calcite's own, and the database may have another: PostgreSQL's `SUM` of a BIGINT and its `AVG` are NUMERIC, so
 * `CAST(SUM(x) AS BIGINT) / 2` without the cast is another division. A cast that says it is never NULL stays, but then
 * the simplifier drops the checks for NULL around it. It knows nothing of this operator and leaves both.
 *
 * Between exact numbers the operator also tells the author's cast from one that Calcite adds: see
 * [org.tatrman.translator.framework.ImpliedNumericCasts].
 */
internal class KeptCast private constructor(
    val safe: Boolean,
    target: RelDataType,
    private val emptyOfEmpty: Boolean = false,
) : SqlFunction(
        // The name holds the type: two casts of one value are equal only with the same type.
        "${if (safe) "TRY_CAST" else "CAST"} AS ${target.fullTypeString}",
        SqlKind.OTHER_FUNCTION,
        ReturnTypes.explicit(target),
        null,
        OperandTypes.ANY,
        SqlFunctionCategory.USER_DEFINED_FUNCTION,
    ) {
    override fun getStrongPolicyInference(): Supplier<Strong.Policy>? =
        if (emptyOfEmpty) Supplier { Strong.Policy.ANY } else null

    companion object {
        /** [cast] under this operator; as it is where the simplifier keeps it (a parameter's) or folds it rightly. */
        fun of(
            rexBuilder: RexBuilder,
            cast: RexNode,
        ): RexNode {
            if (cast !is RexCall || cast.kind !in CASTS) return cast
            val operand = cast.operands[0]
            if (operand is RexLiteral || operand is RexDynamicParam) return cast
            return if (cast.type.isNullable || SqlTypeUtil.isExactNumeric(cast.type)) kept(rexBuilder, cast) else cast
        }

        /**
         * [cast], which the author of a statement wrote, under this operator where it makes an exact number. The type
         * of its value is Calcite's, and the database can have another for it: an average of whole numbers has
         * decimals. So no such cast is needless. One of a text stays apart too: the simplifier makes one cast of
         * `CAST(CAST(x AS VARCHAR) AS DECIMAL(5, 1))`, and that would be between exact numbers.
         */
        fun ofStatement(
            rexBuilder: RexBuilder,
            cast: RexNode,
        ): RexNode = if (SqlTypeUtil.isExactNumeric(cast.type)) of(rexBuilder, cast) else cast

        private fun isBetweenExactNumbers(cast: RexCall): Boolean =
            SqlTypeUtil.isExactNumeric(cast.type) && SqlTypeUtil.isExactNumeric(cast.operands[0].type)

        private fun kept(
            rexBuilder: RexBuilder,
            cast: RexCall,
        ): RexNode = rexBuilder.makeCall(cast.type, KeptCast(cast.kind == SqlKind.SAFE_CAST, cast.type), cast.operands)

        /**
         * What [step] makes of [rel], with the casts as operators of which Calcite knows that they are NULL exactly
         * where their value is. It knows that of an ordinary cast, and the step that makes a join of a correlated
         * sub-query asks for it: without it a cast around a total is joined with `IS NOT DISTINCT FROM`.
         *
         * For such a step alone. At other times the simplifier would make a check of `x` out of the one of
         * `CAST(x AS …)`, and PostgreSQL finds no type for a parameter that is checked by itself.
         */
        fun asEmptyAsTheirValue(
            rel: RelNode,
            step: (RelNode) -> RelNode,
        ): RelNode = marked(step(marked(rel, emptyOfEmpty = true)), emptyOfEmpty = false)

        private fun marked(
            rel: RelNode,
            emptyOfEmpty: Boolean,
        ): RelNode =
            object : RelTreeRexShuttle() {
                override fun visitCall(call: RexCall): RexNode {
                    val visited = super.visitCall(call)
                    val cast = (visited as? RexCall)?.operator as? KeptCast ?: return visited
                    if (cast.safe || cast.emptyOfEmpty == emptyOfEmpty) return visited
                    val operator = KeptCast(cast.safe, visited.type, emptyOfEmpty)
                    return rel.cluster.rexBuilder.makeCall(visited.type, operator, visited.operands)
                }
            }.rewrite(rel)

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

        /** [rel] with the author's casts as ordinary ones, as it is written, and without those of Calcite's own. */
        fun restore(rel: RelNode): RelNode {
            val rexBuilder = rel.cluster.rexBuilder
            return object : RelTreeRexShuttle() {
                override fun visitCall(call: RexCall): RexNode {
                    val visited = super.visitCall(call)
                    if (visited !is RexCall) return visited
                    if (ImpliedNumericCasts.isImplied(visited)) {
                        return UnwrittenCast.of(rexBuilder, visited.type, visited.operands[0])
                    }
                    val cast = visited.operator as? KeptCast ?: return visited
                    val operand = visited.operands[0].let { if (cast.safe) it else withoutLossless(it, visited.type) }
                    return rexBuilder.makeAbstractCast(SqlParserPos.ZERO, visited.type, operand, cast.safe)
                }
            }.rewrite(rel)
        }

        /**
         * What a cast to [target] casts: `x` for a [operand] `CAST(x AS …)` that loses nothing of `x`. It is the
         * simplifier's own rule for two casts, one in the other, so that their text is the one it always wrote. Between
         * exact numbers the type of `x` can be another in the database, and then the inner cast decides the value: a
         * `float` of 2.5 is 3 as a DECIMAL(19, 0) and 2 as a BIGINT. So there it goes only for an `x` that is rounded
         * to a whole number already, in a cast to another whole number.
         */
        private fun withoutLossless(
            operand: RexNode,
            target: RelDataType,
        ): RexNode {
            if (!RexUtil.isLosslessCast(operand)) return operand
            val value = (operand as RexCall).operands[0]
            if (isBetweenExactNumbers(operand) && !(isRoundedToWhole(value) && isWhole(target))) return operand
            val cutsOrPads = operand.type.sqlTypeName == SqlTypeName.CHAR && target.sqlTypeName != SqlTypeName.CHAR
            val castable = SqlTypeCoercionRule.instance().canApplyFrom(value.type.sqlTypeName, target.sqlTypeName)
            return if (castable && !cutsOrPads) value else operand
        }

        private fun isWhole(type: RelDataType): Boolean = SqlTypeUtil.isExactNumeric(type) && type.scale == 0

        /** Whether [value] is a `ROUND(x)` or a `ROUND(x, 0)`. */
        private fun isRoundedToWhole(value: RexNode): Boolean =
            value is RexCall &&
                value.operator == SqlStdOperatorTable.ROUND &&
                value.operands.drop(1).all { it is RexLiteral && RexLiteral.intValue(it) == 0 }

        private val CASTS = setOf(SqlKind.CAST, SqlKind.SAFE_CAST)
    }
}
