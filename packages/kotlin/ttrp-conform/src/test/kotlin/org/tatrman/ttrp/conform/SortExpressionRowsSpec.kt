// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult

/**
 * A question that sorts by an expression, where a column of its answer has the name of a column of the table. The
 * database itself says which rows are right: it gets the question as it stands, then our text, and then what a query
 * server makes of our text. DuckDB, and PostgreSQL with `TTRP_CONFORM_PG=1`.
 */
class SortExpressionRowsSpec :
    FunSpec({
        val table =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("sales")
                .build()
        val columns =
            listOf(
                ModelColumn("ticket", SurfaceType.INT),
                ModelColumn("store", SurfaceType.INT),
                ModelColumn("quantity", SurfaceType.INT),
                ModelColumn("price", SurfaceType.FLOAT),
            )
        val translator = Translator(InMemoryModelHandle(tables = listOf(ModelTable(table, columns))))
        val sales =
            listOf(
                "CREATE TABLE sales (ticket BIGINT, store BIGINT, quantity BIGINT, price DOUBLE PRECISION)",
                "INSERT INTO sales VALUES (1, 1, 1, 2.5), (2, 1, 4, 15), (3, 2, 4, 3), (4, 2, 5, 120), " +
                    "(5, 2, 7, 2.5), (6, 3, 8, 14.5), (7, 3, 11, 15), (8, 1, 2, 7), (9, 3, 1, 8), (10, 1, 5, 60)",
            )

        fun translated(
            sql: String,
            dialect: SqlDialect,
        ): String {
            val read = translator.parseToRelNode(sql, Language.SQL, sourceSchema = SchemaCode.DB)
            val plan = read.shouldBeInstanceOf<ParseResult.Success>().plan
            val written = translator.unparseFromRelNode(plan, Language.SQL, dialect)
            return written.shouldBeInstanceOf<UnparseResult.Success>().output
        }

        val duck = lazy { DuckDbRecipeEngine(sales) }
        val pg = lazy { RecipePlanted.pgEngine("ttrp_sort_expression", sales) }
        afterSpec { listOf(duck, pg).filter { it.isInitialized() }.forEach { it.value.close() } }
        val engines =
            buildMap {
                put(SqlDialect.DUCKDB, duck)
                if (RecipePlanted.pgEnabled) put(SqlDialect.POSTGRESQL, pg)
            }

        val questions =
            mapOf(
                "a turned value by its expression" to
                    "SELECT ticket, 0 - quantity AS quantity FROM sales ORDER BY 0 - quantity, ticket LIMIT 3",
                "a turned value by its name" to
                    "SELECT ticket, 0 - quantity AS quantity FROM sales ORDER BY quantity, ticket LIMIT 3",
                "a value with a minus, which turned twice would be the column again" to
                    "SELECT -quantity AS quantity, ticket FROM sales ORDER BY -quantity, ticket LIMIT 4",
                "a price of one piece" to
                    "SELECT ticket, price / quantity AS price FROM sales ORDER BY price / quantity DESC, ticket LIMIT 3",
                "a total by its expression" to
                    "SELECT store, sum(quantity) AS quantity FROM sales GROUP BY store " +
                    "ORDER BY sum(quantity) DESC LIMIT 2",
                "a total by its name" to
                    "SELECT store, sum(quantity) AS quantity FROM sales GROUP BY store ORDER BY quantity DESC LIMIT 2",
                "a key of a grouping that is an expression" to
                    "SELECT price / quantity AS price, count(*) AS n FROM sales GROUP BY price / quantity " +
                    "ORDER BY price / quantity DESC LIMIT 3",
                "a grouping with a condition" to
                    "SELECT store, 0 - max(quantity) AS quantity FROM sales GROUP BY store HAVING max(quantity) > 4 " +
                    "ORDER BY max(quantity) LIMIT 2",
                "different rows by what is selected" to
                    "SELECT DISTINCT 0 - store AS store FROM sales ORDER BY 0 - store LIMIT 2",
                "different rows by a choice that is selected" to
                    "SELECT DISTINCT CASE WHEN quantity > 4 THEN quantity ELSE 0 END AS quantity FROM sales " +
                    "ORDER BY CASE WHEN quantity > 4 THEN quantity ELSE 0 END DESC LIMIT 3",
                "a choice" to
                    "SELECT ticket, 0 - quantity AS quantity FROM sales " +
                    "ORDER BY CASE WHEN quantity > 4 THEN 0 ELSE 1 END, ticket LIMIT 4",
                "a name in capitals" to
                    """SELECT ticket, 0 - quantity AS "Quantity" FROM sales ORDER BY abs(quantity - 4), ticket LIMIT 4""",
                "a column of USING" to
                    "SELECT 0 - ticket AS ticket, a.price FROM sales a JOIN sales b USING (ticket) " +
                    "ORDER BY ticket + 1 LIMIT 3",
                "a step before it" to
                    "WITH v AS (SELECT ticket, 0 - quantity AS quantity FROM sales) " +
                    "SELECT ticket, 0 - quantity AS quantity FROM v ORDER BY 0 - quantity, ticket LIMIT 3",
                "an inner query with a sort and a cut" to
                    "SELECT ticket, 0 - quantity AS quantity FROM (SELECT ticket, 2 * quantity AS quantity " +
                    "FROM sales ORDER BY 2 * quantity DESC, ticket LIMIT 5) s ORDER BY abs(quantity), ticket",
            )

        for ((dialect, engine) in engines) {
            for ((form, sql) in questions) {
                test("$dialect, $form: the rows of the question as it stands") {
                    fun rows(text: String) =
                        JdbcStatements.query(engine.value.connection, text, emptyMap()).rows.map { row ->
                            row.map { (it as Number).toDouble() }
                        }
                    val once = translated(sql, dialect)
                    rows(once) shouldBe rows(sql)
                    rows(translated(translated(sql, SqlDialect.POSTGRESQL), dialect)) shouldBe rows(sql)
                }
            }
        }
    })
