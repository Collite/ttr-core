// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import com.google.protobuf.Message
import org.apache.calcite.sql.SqlCall
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlOrderBy
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.tatrman.plan.v1.LimitOffsetNode

/**
 * A limit or an offset that is a parameter. The plan carries it by its name, and whoever has the value puts the number
 * in. Without it the plan has too many rows or the wrong ones, so what cannot carry it refuses it with [CODE]:
 *  - a `?` without a name has nothing to be carried by;
 *  - Calcite does not take one in a condition or as a value, `IN (SELECT … LIMIT {n})`;
 *  - SQL has no name for it, so none is written from a plan that still has one.
 */
internal object LimitByName {
    /** The code of the refusal. */
    const val CODE = "limit_by_name"

    private class Clause(
        val word: String,
        val parameter: SqlDynamicParam,
    )

    /** The limits and offsets in a text that are parameters. */
    class InText private constructor(
        private val clauses: List<Clause>,
        /** The names of its `?` from left to right; where not every `?` had one, it is not known which had. */
        private val names: List<String>,
        private val allHaveNames: Boolean,
    ) {
        /** Which of the `?` they are, counted from 0. */
        val places: Set<Int> = clauses.mapTo(mutableSetOf()) { it.parameter.index }

        /** Why the text is refused before it is validated, or null. */
        fun withoutName(): String? =
            clauses.firstOrNull().takeIf { !allHaveNames }?.let {
                if (names.isEmpty()) {
                    "${it.word} ?: a parameter without a name cannot stand here; give it a name or write a number"
                } else {
                    "${it.word}: a parameter can stand here only if every parameter of the statement has a name; " +
                        "give each one a name or write a number"
                }
            }

        /** Why it is refused if [error], the validator's, is about one of them, or null. */
        fun notTaken(error: String): String? =
            clauses
                .firstOrNull { at ->
                    val position = at.parameter.parserPosition
                    "line ${position.lineNum}, column ${position.columnNum}:" in error
                }?.let {
                    "${it.word} {${names[it.parameter.index]}}: in a condition or a value it cannot be a " +
                        "parameter; write a number"
                }

        companion object {
            private val NONE = InText(emptyList(), emptyList(), allHaveNames = true)

            /** [names]: those that the bridge replaced. A text that cannot be parsed has none: the validator says why. */
            fun of(
                sql: String,
                names: List<String>,
            ): InText {
                if ('?' !in sql) return NONE
                val statement = (SqlParser.parseQuery(sql) as? ParseResult.Success)?.sqlNode ?: return NONE
                var parameters = 0
                val clauses = mutableListOf<Clause>()
                statement.accept(
                    object : SqlBasicVisitor<Unit>() {
                        override fun visit(call: SqlCall) {
                            if (call is SqlOrderBy) {
                                (call.offset as? SqlDynamicParam)?.let { clauses += Clause("OFFSET", it) }
                                (call.fetch as? SqlDynamicParam)?.let { clauses += Clause("LIMIT", it) }
                            }
                            super.visit(call)
                        }

                        override fun visit(param: SqlDynamicParam) {
                            parameters++
                        }
                    },
                )
                return InText(clauses, names, allHaveNames = names.size == parameters)
            }
        }
    }

    /** Why no text is written from [plan], or null. */
    fun inPlan(plan: Message): String? =
        nodes(plan)
            .firstNotNullOfOrNull { node ->
                when {
                    node.hasOffsetParameter() -> "OFFSET {${node.offsetParameter.name}}"
                    node.hasLimitParameter() -> "LIMIT {${node.limitParameter.name}}"
                    else -> null
                }
            }?.let { "$it: the plan has no number for it yet; its value has to be put into the plan first" }

    /** Why [plan] is not read, or null: a number and a parameter for the same clause say two things. */
    fun twice(plan: Message): String? =
        nodes(plan)
            .firstNotNullOfOrNull { node ->
                when {
                    node.hasOffset() && node.hasOffsetParameter() ->
                        "OFFSET ${node.offset} and OFFSET {${node.offsetParameter.name}}"
                    node.hasLimit() && node.hasLimitParameter() ->
                        "LIMIT ${node.limit} and LIMIT {${node.limitParameter.name}}"
                    else -> null
                }
            }?.let { "$it: the plan has a number and a parameter for the same clause" }

    private fun nodes(message: Message): Sequence<LimitOffsetNode> =
        sequence {
            if (message is LimitOffsetNode) yield(message)
            for (value in message.allFields.values) {
                when (value) {
                    is Message -> yieldAll(nodes(value))
                    is List<*> -> for (one in value) if (one is Message) yieldAll(nodes(one))
                }
            }
        }
}
