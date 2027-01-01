// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlOrderBy
import org.apache.calcite.sql.util.SqlBasicVisitor

/**
 * A limit or an offset that is a parameter, where losing it gives wrong rows. A plan has a number for both and no place
 * for a parameter, so `PlanNodeEncoder` leaves a parameter out: an `OFFSET {p}` always gives the first page, and a
 * `LIMIT {p}` in an inner query lets every row of it through. Both are found here, in the text, before it is validated.
 *
 * A `?` that was written as a `?` is lost in the same way, and is refused too.
 *
 * The limit of the whole statement is not refused: without it the answer has more rows, and none of them is wrong.
 */
internal object LimitByName {
    /** The code of the refusal. */
    const val CODE = "limit_by_name"

    /**
     * Why [sql] is refused, or null; [names] are the names that its `?` had, from left to right. A text that cannot be
     * parsed is not refused: whoever validates it says why.
     */
    fun refusal(
        sql: String,
        names: List<String>,
    ): String? {
        if ('?' !in sql) return null
        val statement = (SqlParser.parseQuery(sql) as? ParseResult.Success)?.sqlNode ?: return null
        var parameters = 0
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

                override fun visit(param: SqlDynamicParam) {
                    parameters++
                }
            },
        )

        // Only where every `?` had a name is it known which name belongs to which.
        fun written(parameter: SqlDynamicParam) =
            when {
                names.isEmpty() -> " ?"
                names.size == parameters -> " {${names[parameter.index]}}"
                else -> ""
            }
        offsets.firstOrNull()?.let {
            return "OFFSET${written(it)}: an OFFSET cannot be a parameter; write a number"
        }
        innerLimits.firstOrNull()?.let {
            return "LIMIT${written(it)}: the LIMIT of an inner query cannot be a parameter; write a number"
        }
        return null
    }
}
