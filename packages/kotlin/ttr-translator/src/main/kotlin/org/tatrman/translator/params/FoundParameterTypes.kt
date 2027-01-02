// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.params

import com.google.protobuf.Message
import org.apache.calcite.rel.RelNode
import org.apache.calcite.rel.core.Sort
import org.apache.calcite.rex.RexCall
import org.apache.calcite.rex.RexDynamicParam
import org.apache.calcite.rex.RexNode
import org.apache.calcite.sql.SqlKind
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.translator.framework.RelTreeRexShuttle
import org.tatrman.translator.wire.Expressions

/**
 * The types that the validator found for the parameters, each from what stands beside it: `int` in `quantity = {p}`.
 * Where the caller declares no type, or one that is not in [SurfaceTypeMapping], the plan says `unknown:int` instead of
 * `unknown:ANY`, so that an empty value, which has no kind of its own, can be bound with the type of its column.
 *
 * It stays an unknown type: it is written into the plan and never into the tree. There the simplifier would drop casts
 * by it, and a text would be compared without regard to case ([CaseFoldingParams]), so an answer could change.
 *
 * A check (`{p} IS NULL`) and a cast have nothing beside them, and what the validator gives there is a guess. A
 * parameter with two types, at two places, has none, but an `int` and a `float` are an `int`: an empty one fits beside
 * both, and an empty number with decimals would make a whole number beside it one too. A limit and an offset are no place: a whole number there says
 * nothing of the column that the same parameter stands beside.
 */
internal class FoundParameterTypes private constructor(
    private val byIndex: Map<Int, String>,
) {
    fun writeInto(plan: PlanNode): PlanNode = if (byIndex.isEmpty()) plan else written(plan) as PlanNode

    private fun written(message: Message): Message {
        if (message is Expression && message.hasParameter()) {
            val found = byIndex[message.parameter.positionalIndex]?.takeIf { message.resultType == NOT_FOUND }
            return found?.let { message.toBuilder().setResultType(UNKNOWN + it).build() } ?: message
        }
        val builder = message.toBuilder()
        message.allFields.forEach { (field, value) ->
            when (value) {
                is Message -> builder.setField(field, written(value))
                is List<*> -> builder.setField(field, value.map { if (it is Message) written(it) else it })
            }
        }
        return builder.build()
    }

    companion object {
        private const val UNKNOWN = "unknown:"
        private const val NOT_FOUND = "unknown:ANY"
        private const val WHOLE = "int"
        private val ALONE = setOf(SqlKind.IS_NULL, SqlKind.IS_NOT_NULL, SqlKind.CAST, SqlKind.SAFE_CAST)

        /** From the validated tree, before [ParameterTyper] puts the declared types in. */
        fun of(
            rel: RelNode,
            parameterOrder: List<String>,
        ): FoundParameterTypes {
            val places = mutableListOf<Pair<Int, String>>()
            object : RelTreeRexShuttle() {
                // Its keys are columns, so a parameter in it is the limit or the offset.
                override fun visitOwn(rel: RelNode): RelNode = if (rel is Sort) rel else super.visitOwn(rel)

                override fun visitCall(call: RexCall): RexNode =
                    if (call.kind in ALONE && call.operands[0] is RexDynamicParam) call else super.visitCall(call)

                override fun visitDynamicParam(dynamicParam: RexDynamicParam): RexNode {
                    val type = Expressions.surfaceTypeOf(dynamicParam.type)
                    if (!type.startsWith(UNKNOWN)) places += dynamicParam.index to type
                    return dynamicParam
                }
            }.rewrite(rel)
            val found =
                places
                    .groupBy { (index, _) -> parameterOrder.getOrNull(index) }
                    .filterKeys { it != null }
                    .values
                    .flatMap { at ->
                        typeOfAll(at.map { it.second }.toSet())
                            ?.let { type ->
                                at.map { it.first to type }
                            }.orEmpty()
                    }
            return FoundParameterTypes(found.toMap())
        }

        private fun typeOfAll(types: Set<String>): String? =
            types.singleOrNull() ?: WHOLE.takeIf { types == setOf(WHOLE, "float") }

        /** From a plan that comes back, which has them already. */
        fun of(plan: PlanNode): FoundParameterTypes {
            val found = mutableMapOf<Int, String>()

            fun visit(message: Message) {
                if (message is Expression && message.hasParameter()) {
                    val type = message.resultType.removePrefix(UNKNOWN)
                    if (type != message.resultType && message.resultType != NOT_FOUND) {
                        found[message.parameter.positionalIndex] = type
                    }
                }
                message.allFields.values.forEach { value ->
                    (value as? List<*> ?: listOf(value)).filterIsInstance<Message>().forEach(::visit)
                }
            }
            visit(plan)
            return FoundParameterTypes(found)
        }
    }
}
