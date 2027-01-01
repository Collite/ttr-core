// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.params.SqlParam

/**
 * A key of a grouping that has a parameter in it. An engine binds each `?` by itself, so it refuses a statement that
 * has the key's expression in the list and again in `GROUP BY`: the key is computed once, in a statement of its own.
 */
class GroupByParameterUnparseSpec :
    StringSpec({
        val table =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("store_sales")
                .build()
        val translator =
            Translator(
                InMemoryModelHandle(
                    tables =
                        listOf(
                            ModelTable(
                                table,
                                listOf(
                                    ModelColumn("ticket", SurfaceType.INT),
                                    ModelColumn("store", SurfaceType.INT),
                                    ModelColumn("quantity", SurfaceType.INT),
                                    ModelColumn("price", SurfaceType.FLOAT),
                                ),
                            ),
                        ),
                ),
            )
        val values = mapOf("many" to 4.0, "dear" to 15.0, "least" to 1.0)

        fun written(
            sql: String,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
        ): UnparseResult.Success {
            val read =
                translator.parseToRelNode(
                    sql,
                    Language.SQL,
                    sourceSchema = SchemaCode.DB,
                    parameters = values.map { (name, value) -> SqlParam(name, "float", value) },
                )
            val bound =
                values.map { (name, value) ->
                    ParameterBinding
                        .newBuilder()
                        .setName(name)
                        .setType("float")
                        .setValue(Value.newBuilder().setFloatValue(value))
                        .build()
                }
            val plan = read.shouldBeInstanceOf<ParseResult.Success>().plan
            return translator
                .unparseFromRelNode(plan, Language.SQL, dialect, parameters = bound)
                .shouldBeInstanceOf<UnparseResult.Success>()
        }

        val choice = "CASE WHEN quantity > {many} THEN 1 ELSE 0 END"

        fun grouped(
            key: String,
            next: String = "SELECT s, COUNT(ticket) AS n FROM v GROUP BY s",
        ) = "WITH v AS (SELECT ticket, store, quantity, $key AS s FROM store_sales) $next"

        // ---- every form: no `?` after GROUP BY, and none more than the text has ----

        val forms =
            mapOf(
                "a choice" to grouped(choice),
                "a sum" to grouped("quantity + {many}"),
                "the parameter alone" to grouped("{many}"),
                "a cast" to grouped("CAST(quantity * {many} AS INTEGER)"),
                "a value in place of none" to grouped("COALESCE(price, {dear})"),
                "a plain key beside it" to
                    grouped(choice, "SELECT store, s, COUNT(ticket) AS n FROM v GROUP BY store, s"),
                "its column is a key too" to
                    grouped(choice, "SELECT quantity, s, COUNT(ticket) AS n FROM v GROUP BY quantity, s"),
                "a condition on the key" to
                    grouped(choice, "SELECT s, COUNT(ticket) AS n FROM v GROUP BY s HAVING s = 1"),
                "a condition on a total" to
                    grouped(choice, "SELECT s, COUNT(ticket) AS n FROM v GROUP BY s HAVING COUNT(ticket) > 2"),
                "sorted by the key" to
                    grouped(choice, "SELECT s, COUNT(ticket) AS n FROM v GROUP BY s ORDER BY s DESC"),
                "a value computed from the key" to
                    grouped(choice, "SELECT s * 2 AS d, COUNT(ticket) AS n FROM v GROUP BY s"),
                "a key that is not shown" to grouped(choice, "SELECT COUNT(ticket) AS n FROM v GROUP BY s"),
                "computed two steps before" to
                    grouped(
                        choice,
                        ", u AS (SELECT ticket, s + 1 AS t FROM v) SELECT t, COUNT(ticket) AS n FROM u GROUP BY t",
                    ),
                "named again in the step before" to
                    grouped(
                        choice,
                        ", u AS (SELECT s AS t, ticket FROM v) SELECT t, COUNT(ticket) AS n FROM u GROUP BY t",
                    ),
                "different rows" to "SELECT DISTINCT store, quantity + {many} AS s FROM store_sales",
                "different rows of an earlier step" to grouped(choice, "SELECT DISTINCT s FROM v"),
                "an expression in GROUP BY itself" to
                    "SELECT COUNT(ticket) AS n FROM store_sales GROUP BY quantity + {many}",
                "joined and then grouped" to
                    "WITH v AS (SELECT a.ticket, CASE WHEN a.quantity > {many} THEN b.store ELSE 0 END AS s " +
                    "FROM store_sales a JOIN store_sales b ON b.ticket = a.ticket) " +
                    "SELECT s, COUNT(ticket) AS n FROM v GROUP BY s",
                "grouped and then joined" to
                    grouped(
                        choice,
                        ", g AS (SELECT s, COUNT(ticket) AS n FROM v GROUP BY s) " +
                            "SELECT v.ticket, g.n FROM v JOIN g ON g.s = v.s",
                    ),
                "in both parts of a union" to
                    grouped(
                        choice,
                        "SELECT s, COUNT(ticket) AS n FROM v GROUP BY s UNION ALL " +
                            "SELECT s, MAX(ticket) AS n FROM v GROUP BY s",
                    ),
            )
        // A key ends where its clause does: at the next clause, or where the statement around it goes on.
        val key = Regex("GROUP BY (.*?)(?=\\n *(HAVING|ORDER BY|UNION)|\\) AS |\\)\\n|$)", RegexOption.DOT_MATCHES_ALL)

        for (dialect in listOf(
            SqlDialect.POSTGRESQL,
            SqlDialect.DUCKDB,
            SqlDialect.MSSQL,
            SqlDialect.MYSQL_MARIADB,
        )) {
            for ((name, sql) in forms) {
                "$dialect: $name is grouped by its name" {
                    val text = written(sql, dialect).output
                    val keys = key.findAll(text).map { it.groupValues[1] }.toList()
                    withClue(text) {
                        keys.isNotEmpty() shouldBe true
                        keys.filter { "?" in it } shouldBe emptyList()
                    }
                }
            }
        }

        // ---- the text itself ----

        "a choice is computed in a statement of its own" {
            written(grouped(choice)).output shouldBe
                """
                SELECT "s", COUNT("ticket") AS "n"
                FROM (SELECT CASE WHEN "quantity" > ? THEN 1 ELSE 0 END AS "s", "ticket"
                        FROM "store_sales") AS "t"
                GROUP BY "s"
                """.trimIndent()
        }

        "SQL Server gets the same" {
            written(grouped(choice), SqlDialect.MSSQL).output shouldBe
                """
                SELECT [s], COUNT([ticket]) AS [n]
                FROM (SELECT CASE WHEN [quantity] > ? THEN 1 ELSE 0 END AS [s], [ticket]
                        FROM [dbo].[store_sales]) AS [t]
                GROUP BY [s]
                """.trimIndent()
        }

        // DuckDB and SQL Server take "Store" and "store" for one column, and a query server that reads the text does too.
        "two columns whose names differ in capitals alone get two names in the inner statement" {
            val sql =
                grouped(
                    choice,
                    """SELECT ticket AS "Store", s, SUM(store) AS n FROM v GROUP BY s, ticket ORDER BY ticket""",
                )
            written(sql).output shouldBe
                """
                SELECT "Store", "s", SUM("store0") AS "n"
                FROM (SELECT CASE WHEN "quantity" > ? THEN 1 ELSE 0 END AS "s", "ticket" AS "Store", "store" AS "store0"
                        FROM "store_sales") AS "t"
                GROUP BY "s", "Store"
                ORDER BY "Store" NULLS FIRST
                """.trimIndent()
            for (dialect in listOf(SqlDialect.DUCKDB, SqlDialect.MSSQL, SqlDialect.MYSQL_MARIADB)) {
                written(sql, dialect).output.replace(Regex("""[\[\]`]"""), "\"") shouldContain "SUM(\"store0\")"
            }
        }

        "the parameters are bound in the order of the text" {
            val result =
                written(
                    "WITH v AS (SELECT ticket, $choice AS s, CASE WHEN price < {dear} THEN 1 ELSE 0 END AS cheap " +
                        "FROM store_sales WHERE quantity > {least}) " +
                        "SELECT s, SUM(cheap) AS c FROM v GROUP BY s HAVING SUM(cheap) > {least}",
                )
            result.parameters.map { it.name } shouldBe listOf("many", "dear", "least", "least")
            result.output.count { it == '?' } shouldBe 4
        }

        // ---- no parameter in a key: not one letter moves ----

        "a parameter in a condition or a total leaves the statement as it was" {
            val inCondition = "SELECT store, COUNT(ticket) AS n FROM store_sales WHERE quantity > {many} GROUP BY store"
            written(inCondition).output shouldBe
                """
                SELECT "store", COUNT("ticket") AS "n"
                FROM "store_sales"
                WHERE "quantity" > ?
                GROUP BY "store"
                """.trimIndent()
            written("SELECT store, SUM($choice) AS n FROM store_sales GROUP BY store").output shouldBe
                """
                SELECT "store", SUM(CASE WHEN "quantity" > ? THEN 1 ELSE 0 END) AS "n"
                FROM "store_sales"
                GROUP BY "store"
                """.trimIndent()
        }

        "a computed key without a parameter stays in one statement" {
            written(grouped("CASE WHEN quantity > 4 THEN 1 ELSE 0 END")).output shouldBe
                """
                SELECT CASE WHEN "quantity" > 4 THEN 1 ELSE 0 END AS "s", COUNT("ticket") AS "n"
                FROM "store_sales"
                GROUP BY CASE WHEN "quantity" > 4 THEN 1 ELSE 0 END
                """.trimIndent()
        }
    })
