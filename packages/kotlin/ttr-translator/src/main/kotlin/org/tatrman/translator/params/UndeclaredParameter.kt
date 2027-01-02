// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.params

import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.apache.calcite.sql.util.SqlShuttle

/**
 * A `?` of the typed retry for which the caller declared no type, or one that [SurfaceTypeMapping] does not know.
 *
 * [ParameterBridge] writes `CAST(? AS VARCHAR)` for it, because some type has to stand there. That cast says nothing
 * about the value, and where the parameter's place tells its type, the cast is taken out again.
 */
internal class UndeclaredParameter(
    val name: String,
    /** The unknown type it was sent with, or an empty text. */
    val sentAs: String,
    index: Int,
    position: SqlParserPos,
    /** Of the whole statement. */
    val kinds: KindsInCase,
) : SqlDynamicParam(index, position) {
    override fun clone(position: SqlParserPos): SqlNode = UndeclaredParameter(name, sentAs, index, position, kinds)

    /** Marks them in the parsed statement of the typed retry, where each `?` but a limit's stands in the bridge's cast. */
    class Marker(
        private val statement: PreparedSql,
        private val kinds: KindsInCase,
    ) : SqlShuttle() {
        override fun visit(param: SqlDynamicParam): SqlNode {
            val name = statement.parameterOrder.getOrNull(param.index) ?: return param
            val declared = statement.values[name]?.type.orEmpty()
            val isKnown = SurfaceTypeMapping.sqlTypeNameOrNull(declared) != null || SurfaceTypeMapping.isText(declared)
            return if (isKnown) param else UndeclaredParameter(name, declared, param.index, param.parserPosition, kinds)
        }
    }

    companion object {
        fun isIn(statement: SqlNode): Boolean {
            var found = false
            statement.accept(
                object : SqlBasicVisitor<Unit>() {
                    override fun visit(param: SqlDynamicParam) {
                        found = found || param is UndeclaredParameter
                    }
                },
            )
            return found
        }

        /** The parameter in the bridge's own cast. An author's cast stands around that one. */
        fun inCast(node: SqlNode?): UndeclaredParameter? =
            (node as? SqlCall)?.takeIf { it.operator === SqlStdOperatorTable.CAST }?.operand<SqlNode>(
                0,
            ) as? UndeclaredParameter
    }
}

/** The statement does not tell what the value of the parameter is. Who reads this may not know the statement. */
internal class UndeclaredParameterException private constructor(
    parameter: UndeclaredParameter,
    reason: String,
) : IllegalArgumentException(
        "Parameter '{${parameter.name}}' was sent " +
            parameter.sentAs.ifBlank { null }.let {
                if (it ==
                    null
                ) {
                    "without a type"
                } else {
                    "with the unknown type '$it'"
                }
            } +
            ". $reason Send a type with its value: int, float, text, datetime or bool.",
    ) {
    companion object {
        fun nothingTells(parameter: UndeclaredParameter) =
            UndeclaredParameterException(
                parameter,
                "Nothing beside it in the statement tells if it is a number, a date or a text.",
            )

        fun selectedByInnerQuery(parameter: UndeclaredParameter) =
            UndeclaredParameterException(
                parameter,
                "An inner query selects it and the outer one calculates with it, so its type must be known.",
            )
    }
}
