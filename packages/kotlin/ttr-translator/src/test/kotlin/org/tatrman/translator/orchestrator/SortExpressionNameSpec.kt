// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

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
 * A name in `ORDER BY` that an output column and a column of the table have. Alone it is the output column. Inside an
 * expression it is the table's column, and the output column only where no table has the name. We read it so, and we
 * write it with its table, so that every reader takes it so. The rows are in `SortExpressionRowsSpec` of `ttrp-conform`.
 */
class SortExpressionNameSpec :
    StringSpec({
        val table =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName("sales")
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
                                    ModelColumn("name", SurfaceType.TEXT),
                                ),
                            ),
                        ),
                ),
            )
        val many = SqlParam("many", "float", 4.0)

        fun read(sql: String) =
            translator.parseToRelNode(
                sql,
                Language.SQL,
                sourceSchema = SchemaCode.DB,
                parameters = if ("{many}" in sql) listOf(many) else emptyList(),
            )

        fun written(
            sql: String,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
        ): String {
            val value = Value.newBuilder().setFloatValue(4.0)
            val bound =
                if ("{many}" in sql) {
                    listOf(
                        ParameterBinding
                            .newBuilder()
                            .setName(many.name)
                            .setType(many.type)
                            .setValue(value)
                            .build(),
                    )
                } else {
                    emptyList()
                }
            val plan = read(sql).shouldBeInstanceOf<ParseResult.Success>().plan
            return translator
                .unparseFromRelNode(plan, Language.SQL, dialect, parameters = bound)
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
                .replace(Regex("[\\[\\]`]"), "\"")
                .trim()
        }

        fun sort(text: String) =
            text
                .substringAfterLast(" ORDER BY ")
                .substringBefore(" FETCH ")
                .replace(Regex(" NULLS (FIRST|LAST)"), "")

        val named = listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB, SqlDialect.MSSQL)

        listOf(
            Triple(
                "a turned value, sorted by its expression",
                "SELECT ticket, 0 - quantity AS quantity FROM sales ORDER BY 0 - quantity, ticket LIMIT 3",
                """0 - "sales"."quantity", "ticket"""",
            ),
            Triple(
                "a turned value, sorted by its name",
                "SELECT ticket, 0 - quantity AS quantity FROM sales ORDER BY quantity, ticket LIMIT 3",
                """0 - "sales"."quantity", "ticket"""",
            ),
            Triple(
                "a value with a minus, which turned twice would be the column again",
                "SELECT -quantity AS quantity, ticket FROM sales ORDER BY -quantity, ticket LIMIT 4",
                """- "sales"."quantity", "ticket"""",
            ),
            Triple(
                "a price of one piece",
                "SELECT ticket, price / quantity AS price FROM sales ORDER BY price / quantity DESC LIMIT 3",
                """"sales"."price" / "quantity" DESC""",
            ),
            Triple(
                "a total, sorted by its expression",
                "SELECT store, sum(quantity) AS quantity FROM sales GROUP BY store ORDER BY sum(quantity) DESC LIMIT 2",
                """SUM("sales"."quantity") DESC""",
            ),
            Triple(
                "a total, sorted by its name, as in a ranking",
                """SELECT "sales"."store" AS "store", SUM("sales"."quantity") AS "quantity" FROM "sales" """ +
                    """GROUP BY "sales"."store" ORDER BY "quantity" DESC NULLS LAST LIMIT 2""",
                """SUM("sales"."quantity") DESC""",
            ),
            Triple(
                "a mean beside its total",
                "SELECT store, sum(quantity) AS quantity, count(*) AS n FROM sales GROUP BY store " +
                    "ORDER BY sum(quantity) / count(*) DESC, store",
                """SUM("sales"."quantity") / COUNT(*) DESC, "store"""",
            ),
            Triple(
                "a key of a grouping that is an expression",
                "SELECT price / quantity AS price, count(*) AS n FROM sales GROUP BY price / quantity " +
                    "ORDER BY price / quantity DESC",
                """"sales"."price" / "quantity" DESC""",
            ),
            Triple(
                "a grouping with a condition",
                "SELECT store, 0 - max(quantity) AS quantity FROM sales GROUP BY store HAVING max(quantity) > 4 " +
                    "ORDER BY max(quantity), store",
                """MAX("sales"."quantity"), "store"""",
            ),
            Triple(
                "different rows, sorted by what is selected",
                "SELECT DISTINCT 0 - store AS store FROM sales ORDER BY 0 - store",
                """0 - "sales"."store"""",
            ),
            Triple(
                "different rows, sorted by a choice that is selected",
                "SELECT DISTINCT CASE WHEN quantity > 4 THEN quantity ELSE 0 END AS quantity FROM sales " +
                    "ORDER BY CASE WHEN quantity > 4 THEN quantity ELSE 0 END DESC",
                """CASE WHEN "sales"."quantity" > 4 THEN "sales"."quantity" ELSE 0 END DESC""",
            ),
            Triple(
                "different rows, sorted by a choice from a list of numbers that is selected",
                "SELECT DISTINCT CASE WHEN store IN (1, 2) THEN store ELSE 0 END AS store FROM sales " +
                    "ORDER BY CASE WHEN store IN (1, 2) THEN store ELSE 0 END",
                """CASE WHEN "sales"."store" IN (1, 2) THEN "sales"."store" ELSE 0 END""",
            ),
            Triple(
                "a choice that is a key of the grouping and not selected",
                "SELECT sum(quantity) AS store FROM sales GROUP BY CASE WHEN store > 1 THEN 10 - store ELSE 0 END " +
                    "ORDER BY CASE WHEN store > 1 THEN 10 - store ELSE 0 END",
                """CASE WHEN "sales"."store" > 1 THEN 10 - "sales"."store" ELSE 0 END""",
            ),
            Triple(
                "a choice",
                "SELECT ticket, 0 - quantity AS quantity FROM sales " +
                    "ORDER BY CASE WHEN quantity > 4 THEN 0 ELSE 1 END, ticket",
                """CASE WHEN "sales"."quantity" > 4 THEN 0 ELSE 1 END, "ticket"""",
            ),
            Triple(
                "a choice with a parameter",
                "SELECT ticket, 0 - price AS price FROM sales " +
                    "ORDER BY CASE WHEN price > {many} THEN 0 ELSE 1 END, ticket",
                """CASE WHEN "sales"."price" > ? THEN 0 ELSE 1 END, "ticket"""",
            ),
            Triple(
                "a column with the name in capitals, which is the same name",
                """SELECT ticket, 0 - quantity AS "Quantity" FROM sales ORDER BY abs(quantity - 4), ticket""",
                """ABS("sales"."quantity" - 4), "ticket"""",
            ),
            Triple(
                "two columns change their names",
                "SELECT ticket, quantity AS price, price AS quantity FROM sales ORDER BY price - quantity, ticket",
                """"sales"."price" - "sales"."quantity", "ticket"""",
            ),
            Triple(
                "the name alone and in an expression",
                "SELECT ticket, price AS quantity FROM sales ORDER BY quantity DESC, abs(quantity - 4), ticket",
                """"price" DESC, ABS("sales"."quantity" - 4), "ticket"""",
            ),
            Triple(
                "two tables",
                "SELECT a.ticket, 0 - a.store AS store FROM sales a JOIN (SELECT ticket AS t FROM sales) b " +
                    "ON a.ticket = b.t ORDER BY abs(store), a.ticket",
                """ABS("sales"."store"), "sales"."ticket"""",
            ),
            Triple(
                "a step before it, and both turn the value",
                "WITH v AS (SELECT ticket, 0 - quantity AS quantity FROM sales) " +
                    "SELECT ticket, 0 - quantity AS quantity FROM v ORDER BY 0 - quantity, ticket",
                """0 - (0 - "sales"."quantity"), "ticket"""",
            ),
        ).forEach { (form, sql, keys) ->
            named.forEach { dialect ->
                "$form: the table's column, $dialect" { sort(written(sql, dialect)) shouldBe keys }
            }
            "$form: the text is the same when it is read and written again" {
                val once = written(sql)
                written(once.replace("?", "{many}")) shouldBe once
            }
        }

        "a column of USING is one column of both tables" {
            val sql = "SELECT 0 - ticket AS ticket FROM sales a JOIN sales b USING (ticket) ORDER BY ticket + 1"
            sort(written(sql)) shouldBe """COALESCE("sales"."ticket", "sales0"."ticket") + 1"""
        }

        // ---- MySQL takes the output column inside an expression too ----

        "MySQL: an expression that it does not get as a number has its table" {
            val sql = "SELECT ticket, price AS quantity FROM sales ORDER BY sales.quantity NULLS LAST, ticket"
            written(sql, SqlDialect.MYSQL_MARIADB) shouldContain """ORDER BY "sales"."quantity" IS NULL, 3, "ticket")"""
        }

        // ---- the output column, where no other reading is left ----

        listOf(
            Triple(
                "no table has the name",
                "SELECT ticket, 0 - quantity AS turned FROM sales ORDER BY turned * 2, ticket",
                """(0 - "quantity") * 2, "ticket"""",
            ),
            Triple(
                "the grouping has left nothing but the total",
                "SELECT store, sum(quantity) AS quantity FROM sales GROUP BY store ORDER BY quantity * 2, store",
                """SUM("sales"."quantity") * 2, "store"""",
            ),
            Triple(
                "two tables have the name",
                "SELECT a.ticket, 0 - a.quantity AS quantity FROM sales a JOIN sales b ON a.ticket = b.ticket " +
                    "ORDER BY quantity + 1, a.ticket",
                """0 - "sales"."quantity" + 1, "sales"."ticket"""",
            ),
        ).forEach { (form, sql, keys) ->
            "$form: it stays the output column" { sort(written(sql)) shouldBe keys }
        }

        "after SELECT DISTINCT the table's column is gone, and the message says what to do" {
            val sql = "SELECT DISTINCT 0 - store AS store FROM sales ORDER BY abs(store)"
            val refused = read(sql).shouldBeInstanceOf<ParseResult.Failure>()
            refused.message shouldContain "ORDER BY: inside an expression 'store' is the table's column"
            refused.message shouldContain "Select the expression too, and sort by the name that it has there."
        }

        "after SELECT DISTINCT a selected expression without a name of its own asks for one" {
            // Calcite casts the numbers of the list to the price's type, and then it finds the two no longer equal.
            val choice = "CASE WHEN price IN (3, 15) THEN store ELSE 0 END"
            val sql = "SELECT DISTINCT $choice, 1 AS store FROM sales ORDER BY $choice"
            read(sql).shouldBeInstanceOf<ParseResult.Failure>().message shouldContain "sort by the name that it has"
        }

        "after SELECT DISTINCT a selected choice between whole numbers needs no name" {
            val choice = "CASE WHEN store IN (1, 2) THEN store ELSE 0 END"
            val sql = "SELECT DISTINCT $choice, 1 AS store FROM sales ORDER BY $choice"
            sort(written(sql)) shouldContain """CASE WHEN "sales"."store" IN (1, 2) THEN "sales"."store" ELSE 0 END"""
        }

        "after SELECT DISTINCT a selected choice can be sorted by, whatever its column is called" {
            val choice = "CASE WHEN quantity > 4 THEN price ELSE 1 END"
            sort(written("SELECT DISTINCT $choice AS x, store FROM sales ORDER BY $choice, store")) shouldContain "CASE"
        }

        // ---- nothing moves ----

        listOf(
            Triple(
                "the column as it is",
                "SELECT ticket, quantity FROM sales ORDER BY abs(quantity - 4), ticket",
                """ABS("quantity" - 4), "ticket"""",
            ),
            Triple(
                "a name that no column of the table has",
                "SELECT ticket, price / quantity AS unit_price FROM sales ORDER BY price / quantity DESC",
                """"price" / "quantity" DESC""",
            ),
            Triple(
                "another column has the name",
                "SELECT ticket, 0 - quantity AS quantity FROM sales ORDER BY abs(price), ticket",
                """ABS("price"), "ticket"""",
            ),
        ).forEach { (form, sql, keys) ->
            named.forEach { dialect ->
                "$form: the sort stays as it was, $dialect" { sort(written(sql, dialect)) shouldBe keys }
            }
        }
    })
