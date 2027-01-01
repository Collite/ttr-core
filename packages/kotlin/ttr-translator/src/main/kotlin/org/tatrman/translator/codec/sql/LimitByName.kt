// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlOrderBy
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.tatrman.translator.params.PreparedSql

/**
 * A limit or an offset that is a parameter, where losing it gives wrong rows. A plan has a number for both and no place
 * for a parameter, so `PlanNodeEncoder` leaves a parameter out: an `OFFSET {p}` always gives the first page, and a
 * `LIMIT {p}` in an inner query lets every row of it through. Both are found here, in the text, before it is validated.
 *
 * The limit of the whole statement is not refused: without it the answer has more rows, and none of them is wrong.
 */
internal object LimitByName {
    /** The code of the refusal. */
    const val CODE = "limit_by_name"

    /** Why [prepared] is refused, or null. A text that cannot be parsed is not: whoever validates it says why. */
    fun refusal(prepared: PreparedSql): String? {
        if (prepared.parameterOrder.isEmpty()) return null
        val statement = (SqlParser.parseQuery(prepared.sql) as? ParseResult.Success)?.sqlNode ?: return null
        val offsets = mutableListOf<SqlDynamicParam>()
        val innerLimits = mutableListOf<SqlDynamicParam>()
        statement.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(call: SqlCall) {
                    if (call is SqlOrderBy) {
                        (call.offset as? SqlDynamicParam)?.let(offsets::add)
                        if (call !== statement) (call.fetch as? SqlDynamicParam)?.let(innerLimits::add)
                    }
                    super.visit(call)
                }
            },
        )

        fun name(parameter: SqlDynamicParam) = prepared.parameterOrder.getOrNull(parameter.index) ?: "?"
        offsets.firstOrNull()?.let {
            return "OFFSET {${name(it)}}: an OFFSET cannot be a parameter; write a number"
        }
        innerLimits.firstOrNull()?.let {
            return "LIMIT {${name(it)}}: the LIMIT of an inner query cannot be a parameter; write a number"
        }
        return null
    }
}
