// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.NamedExpression
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.ProjectNode
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.HartlandJoinModel
import org.tatrman.translator.joiner.JoinerPlanWalker
import org.tatrman.translator.params.SqlParam

/**
 * A plan that is read back knows that a parameter and a cast can be NULL. Decoded as types that never are, a check on
 * them was folded away by `RelBuilder`'s simplifier: `{p} IS NULL OR x = {p}` became `x = ?`, and
 * `COALESCE(CAST(x AS FLOAT), 0)` the cast alone.
 */
class NullCheckDecodeSpec :
    StringSpec({
        val parity = ReentryParity(HartlandJoinModel.handle())
        val p = listOf(SqlParam("p", "int", 5))

        fun conditions(
            condition: String,
            params: List<SqlParam> = emptyList(),
        ) = parity.sameSql("SELECT sale_month FROM sale WHERE $condition", params)

        fun mssqlCondition(condition: String): String {
            val plan = parity.single("SELECT sale_month FROM sale WHERE $condition", p)
            return parity.unparse(plan, SqlDialect.MSSQL, p).replace(Regex("\\s+"), " ").substringAfter(" WHERE ")
        }

        fun selected(
            expression: String,
            params: List<SqlParam> = emptyList(),
        ) = parity.sameSql("SELECT $expression AS r FROM sale", params)

        fun function(
            operation: String,
            vararg operands: Expression.Builder,
        ): Expression.Builder {
            val call = FunctionCall.newBuilder().setOperation(operation)
            operands.forEach { call.addOperands(it) }
            return Expression.newBuilder().setFunction(call).setResultType("bigint")
        }

        for ((condition, check) in listOf(
            "({p} IS NULL OR store_id = {p})" to "IS NULL",
            "store_id = COALESCE({p}, store_id)" to "IS NOT NULL",
            "store_id > COALESCE({p}, 5)" to "IS NOT NULL",
            "store_id > CASE WHEN {p} IS NULL THEN 5 ELSE 7 END" to "IS NULL",
            "{p} IS NOT NULL" to "IS NOT NULL",
            "({p} + 1 IS NULL OR store_id = 1)" to "IS NULL",
        )) {
            "a parameter keeps its check: $condition" {
                val texts = conditions(condition, p)
                withClue(texts) {
                    texts.getValue(SqlDialect.POSTGRESQL) shouldContain "CAST(? AS BIGINT) $check"
                    texts.getValue(SqlDialect.MSSQL) shouldContain "? $check"
                }
            }
        }

        // PostgreSQL reads a parameter's type from the statement where the client sends none, as JDBC does for a date.

        "PostgreSQL: a date that is only checked is written with its type" {
            val date = listOf(SqlParam("p", "datetime", "2026-03-01T00:00:00"))
            val texts = conditions("({p} IS NULL OR store_id = 1)", date)
            withClue(texts) {
                texts.getValue(SqlDialect.POSTGRESQL) shouldContain
                    Regex("""CAST\(\? AS TIMESTAMP(\(\d\))?\) IS NULL""")
                texts.getValue(SqlDialect.MSSQL) shouldContain "? IS NULL"
            }
            selected("COUNT({p})", date).getValue(SqlDialect.POSTGRESQL) shouldContain "COUNT(CAST(? AS TIMESTAMP"
        }

        "PostgreSQL: the type stands in the check, not in the comparison; COALESCE's value keeps it as before" {
            val date = listOf(SqlParam("p", "datetime", "2026-03-01T10:00:00"))
            val optional = conditions("({p} IS NULL OR CURRENT_DATE = {p})", date).getValue(SqlDialect.POSTGRESQL)
            withClue(optional) { optional shouldContain "CURRENT_DATE = ?" }
            val value = selected("COALESCE({p}, CURRENT_DATE)", date).getValue(SqlDialect.POSTGRESQL)
            withClue(value) { value shouldContain Regex("""THEN CAST\(.*\? AS TIMESTAMP.*ELSE""") }
        }

        for (type in listOf("FLOAT", "DECIMAL(12, 2)", "VARCHAR(10)")) {
            "a cast to $type keeps its check in WHERE" {
                conditions("CAST(store_id AS $type) IS NULL").forEach { (dialect, text) ->
                    withClue(dialect) { text shouldContain " IS NULL" }
                }
                conditions("CAST(store_id AS $type) IS NOT NULL").forEach { (dialect, text) ->
                    withClue(dialect) { text shouldContain " IS NOT NULL" }
                }
            }
        }

        for (expression in listOf(
            "COALESCE(CAST(store_id AS FLOAT), 0.5)",
            "COALESCE(CAST(revenue AS DECIMAL(12, 2)), 0.5)",
            "COALESCE(store_id * 1.0, 0.5)",
            "COALESCE(TRY_CAST(store_id AS FLOAT), 0.5)",
            "COALESCE(SUM(CAST(store_id AS FLOAT)), 0.5)",
        )) {
            "the other value stays: $expression" {
                selected(expression).forEach { (dialect, text) ->
                    withClue(dialect) {
                        text shouldContain "IS NOT NULL"
                        text shouldContain "ELSE 0.5"
                    }
                }
            }
        }

        for (total in listOf("SUM(CAST(store_id AS FLOAT))", "AVG(CAST(store_id AS DECIMAL(19, 4)))")) {
            "a total over a cast keeps its other value in a group: $total" {
                val sql = "SELECT product_id, COALESCE($total, 0.5) AS r FROM sale GROUP BY product_id"
                val texts = parity.sameSql(sql)
                val duckDb = parity.unparse(parity.single(sql), SqlDialect.DUCKDB)
                (texts + (SqlDialect.DUCKDB to duckDb)).forEach { (dialect, text) ->
                    withClue(dialect) { text shouldContain "ELSE 0.5" }
                }
            }
        }

        "COUNT over a cast counts the values, not the rows" {
            selected("COUNT(CAST(store_id AS FLOAT))").forEach { (dialect, text) ->
                withClue(dialect) { text shouldNotContain "COUNT(*)" }
            }
        }

        "GREATEST leaves out an empty value behind a cast that Calcite adds" {
            selected("GREATEST(revenue, store_id)").forEach { (dialect, text) ->
                withClue(dialect) { text shouldContain Regex("""CAST\(\Wstore_id\W AS [A-Z ]+\) IS NULL""") }
            }
        }

        "a cast of the type that the value has keeps its check too" {
            conditions("CAST(revenue AS FLOAT) IS NULL").forEach { (dialect, text) ->
                withClue(dialect) { text shouldContain " IS NULL" }
            }
        }

        "COALESCE of a column reads as before: the cast that Calcite writes behind the check is never NULL" {
            selected("COALESCE(revenue, 0.5)").getValue(SqlDialect.POSTGRESQL).replace(Regex("\\s+"), " ") shouldBe
                "SELECT CASE WHEN \"revenue\" IS NOT NULL THEN CAST(\"revenue\" AS DOUBLE PRECISION) ELSE 0.5 END " +
                "AS \"r\" FROM \"store_sales\""
        }

        "TRY_CAST can be NULL over a value that is not" {
            val plan = "SELECT product_id FROM product WHERE TRY_CAST(product_id AS FLOAT) IS NULL"
            parity.sameSql(plan).forEach { (dialect, text) -> withClue(dialect) { text shouldContain " IS NULL" } }
        }

        // The type is the model's: the database's may be another, and then the cast is what makes a division right.

        "a cast of the type that the value has is written, and so is one around another cast" {
            for (expression in listOf("CAST(revenue AS FLOAT) / 2", "CAST(CAST(store_id AS FLOAT) AS FLOAT)")) {
                selected(expression).forEach { (dialect, text) -> withClue(dialect) { text shouldContain "CAST(" } }
            }
        }

        "a cast over a total stays before a division, in a plan that a program hands over" {
            val total = parity.single("SELECT product_id, SUM(store_id) AS r FROM sale GROUP BY product_id")
            val cast = function("cast", Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName("r")))
            val two = Expression.newBuilder().setLiteral(Literal.newBuilder().setIntValue(2)).setResultType("int")
            val project =
                ProjectNode
                    .newBuilder()
                    .setInput(total)
                    .addExpressions(NamedExpression.newBuilder().setExpression(cast))
                    .addExpressions(
                        NamedExpression.newBuilder().setExpression(function("div", cast, two)).setAlias("h"),
                    )
            val plan = PlanNode.newBuilder().setProject(project).build()
            for (dialect in ReentryParity.DIALECTS) {
                val text = parity.unparse(plan, dialect).replace(Regex("\\s+"), " ")
                withClue(text) {
                    // The column without a name keeps the one of the value in the cast.
                    text shouldContain Regex("""CAST\(SUM\([^()]+\) AS BIGINT\) AS \Wr\W, """)
                    text shouldContain Regex("""CAST\(SUM\([^()]+\) AS BIGINT\) / 2 AS \Wh\W""")
                }
            }
        }

        "casts of one value to two types are two values" {
            conditions("CAST(store_id AS FLOAT) = CAST(store_id AS DECIMAL(12, 2))").forEach { (dialect, text) ->
                withClue(dialect) { text shouldContain Regex("""CAST\(.* = CAST\(""") }
            }
        }

        "a cast of a column that is never NULL stays without a check" {
            val texts = parity.sameSql("SELECT COALESCE(CAST(product_id AS FLOAT), 0.5) AS r FROM product")
            texts.forEach { (dialect, text) -> withClue(dialect) { text shouldNotContain "IS NOT NULL" } }
        }

        // SQL Server has no boolean value: a CASE in a condition has to be compared, never be the condition itself.

        "SQL Server: the comparison stays outside the CASE, PostgreSQL's may move into it" {
            mssqlCondition("store_id > COALESCE({p}, 5)") shouldBe
                "[store_id] > CASE WHEN ? IS NOT NULL THEN CAST(? AS BIGINT) ELSE 5 END"
        }

        "SQL Server: no CASE is a condition by itself" {
            val booleanBranch =
                Regex("""(THEN|ELSE) (\(1 = [01]\)|[^ ]+( AS \w+\))? (=|<>|<|>|<=|>=|IS|IN|BETWEEN) )""")
            listOf(
                "COALESCE(CAST(store_id AS FLOAT), 7) = 7",
                "COALESCE(CAST(store_id AS FLOAT), 7) <> {p}",
                "NOT (COALESCE(CAST(store_id AS FLOAT), 7) > 1)",
                "COALESCE(CAST(store_id AS FLOAT), 7) BETWEEN 1 AND 5",
                "COALESCE(CAST(store_id AS FLOAT), 7) IN (1, 7)",
                "COALESCE(CAST(store_id AS FLOAT), revenue, 7) > 1",
                "ticket_number IN (SELECT ticket_number FROM sale WHERE COALESCE(CAST(store_id AS FLOAT), 7) > 1)",
            ).associateWith(::mssqlCondition)
                .filterValues { booleanBranch.containsMatchIn(it) }
                .toList()
                .shouldBeEmpty()
        }

        "SQL Server: a comparison with a branch that is known is no IS NOT TRUE" {
            mssqlCondition("CASE WHEN store_id > 5 THEN 1 ELSE 0 END = 0") shouldBe
                "CASE WHEN [store_id] > 5 THEN 1 ELSE 0 END = 0"
            mssqlCondition("CASE WHEN store_id > 5 THEN store_id ELSE 4.7 END = 4.7") shouldNotContain "TRUE"
        }

        "SQL Server: a filter without a CASE is reduced as before beside one that has a CASE" {
            val twice = "(SELECT * FROM (SELECT * FROM sale WHERE product_id = 7) AS i WHERE product_id = 7)"
            for (condition in listOf("store_id > COALESCE({p}, 5)", "store_id > 5")) {
                val sql =
                    "SELECT a.sale_month FROM (SELECT * FROM sale WHERE $condition) AS a " +
                        "JOIN $twice AS b ON a.ticket_number = b.ticket_number"
                val plan = parity.single(sql, p)
                val count = { d: SqlDialect ->
                    Regex("""product_id\W* = 7""").findAll(parity.unparse(plan, d, p)).count()
                }
                withClue(condition) { count(SqlDialect.MSSQL) shouldBe count(SqlDialect.POSTGRESQL) }
                withClue(condition) { count(SqlDialect.MSSQL) shouldBe 1 }
            }
        }

        /** [plan] as a server sends it after it added a rule on rows: a filter right above the scan. */
        fun withRowRule(
            plan: PlanNode,
            rule: Expression,
        ): PlanNode =
            if (plan.nodeCase == PlanNode.NodeCase.TABLE_SCAN) {
                PlanNode
                    .newBuilder()
                    .setFilter(FilterNode.newBuilder().setInput(plan).setCondition(rule))
                    .build()
            } else {
                JoinerPlanWalker.rewriteChildren(plan) { withRowRule(it, rule) }
            }

        "a rule on rows stands unchanged beside a condition with a CASE" {
            var rule = Expression.getDefaultInstance()
            JoinerPlanWalker.forEachNode(parity.single("SELECT sale_month FROM sale WHERE product_id = 7")) {
                if (it.nodeCase == PlanNode.NodeCase.FILTER) rule = it.filter.condition
            }
            for (condition in listOf("store_id > COALESCE({p}, 5)", "store_id > 5")) {
                val plan = parity.single("SELECT sale_month FROM sale WHERE $condition", p)
                val text = parity.unparse(withRowRule(plan, rule), SqlDialect.MSSQL, p)
                withClue(text) { text shouldContain "WHERE [product_id] = 7) AS [t]" }
            }
        }
    })
