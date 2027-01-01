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
 * A `?` of the typed retry for which the caller declared no type, or none that [SurfaceTypeMapping] knows.
 *
 * [ParameterBridge] writes `CAST(? AS VARCHAR)` for it, because some type has to stand there. That cast says nothing
 * about the value, and where the parameter's place tells its type, the cast is taken out again.
 */
internal class UndeclaredParameter(
    val name: String,
    index: Int,
    position: SqlParserPos,
) : SqlDynamicParam(index, position) {
    override fun clone(position: SqlParserPos): SqlNode = UndeclaredParameter(name, index, position)

    /** Marks them in the parsed statement of the typed retry, where each `?` stands in the bridge's cast. */
    class Marker(
        private val statement: PreparedSql,
    ) : SqlShuttle() {
        override fun visit(param: SqlDynamicParam): SqlNode {
            val name = statement.parameterOrder.getOrNull(param.index) ?: return param
            val declared = statement.values[name]?.type.orEmpty()
            val isKnown = SurfaceTypeMapping.sqlTypeNameOrNull(declared) != null
            return if (isKnown) param else UndeclaredParameter(name, param.index, param.parserPosition)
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

/** Nothing in the statement tells whether the value of the parameter is a number, a date or a text. */
internal class UndeclaredParameterException(
    name: String,
    operator: String,
) : IllegalArgumentException(
        "Parameter '{$name}' has no type, and its place at '$operator' does not tell if it is a number or a text. " +
            "Declare its type, for example int or text.",
    )
