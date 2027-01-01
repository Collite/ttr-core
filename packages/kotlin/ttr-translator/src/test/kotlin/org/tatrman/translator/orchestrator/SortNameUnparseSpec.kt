// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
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
 * In `ORDER BY`, an engine takes a bare name for an output column first. Where another output column has the name of
 * the table's column that the sort means, the key needs its table; where none has it, the text stays as it was.
 *
 * The number of a column is no way out: a later step that puts the columns in another order keeps the number, and a
 * column that is not selected has a number past the last one.
 */
class SortNameUnparseSpec :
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

        fun written(
            sql: String,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
        ): String {
            val many = SqlParam("many", "float", 4.0)
            val given = if ("{many}" in sql) listOf(many) else emptyList()
            val read =
                translator
                    .parseToRelNode(sql, Language.SQL, sourceSchema = SchemaCode.DB, parameters = given)
                    .shouldBeInstanceOf<ParseResult.Success>()
            val bound =
                given.map {
                    ParameterBinding
                        .newBuilder()
                        .setName(it.name)
                        .setType(it.type)
                        .setValue(Value.newBuilder().setFloatValue(4.0))
                        .build()
                }
            return translator
                .unparseFromRelNode(read.plan, Language.SQL, dialect, parameters = bound)
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
                .replace(Regex("[\\[\\]]"), "\"")
                .trim()
        }

        /** The last sort of the statement, without the place of the empty values and without the cut. */
        fun sort(text: String) =
            text
                .substringAfterLast(" ORDER BY ")
                .substringBefore(" FETCH ")
                .substringBefore(" OFFSET ")
                .replace(Regex(" NULLS (FIRST|LAST)"), "")

        val choice =
            "WITH v AS (SELECT ticket, quantity, CASE WHEN quantity > {many} THEN 1 ELSE 0 END AS s FROM sales)"

        // ---- another output column has the name ----

        // MySQL gets the number, and its inner statement stays apart from the one around it.
        val named = listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB, SqlDialect.MSSQL)

        listOf(
            Triple(
                "two columns change their names",
                "SELECT quantity AS ticket, ticket AS quantity FROM sales ORDER BY ticket DESC LIMIT 2",
                """"sales"."quantity" DESC""",
            ),
            Triple(
                "a column takes the name of one that is not selected",
                "SELECT store AS ticket FROM sales ORDER BY sales.ticket",
                """"sales"."ticket"""",
            ),
            Triple(
                "a rounded value keeps its name",
                "SELECT round(price) AS price, ticket FROM sales ORDER BY sales.price, ticket",
                """"sales"."price", "ticket"""",
            ),
            Triple(
                "a text in capitals keeps its name",
                "SELECT upper(name) AS name FROM sales ORDER BY sales.name, ticket",
                """"sales"."name", "ticket"""",
            ),
            Triple(
                "a turned value keeps its name",
                "SELECT 0 - quantity AS quantity FROM sales ORDER BY sales.quantity",
                """"sales"."quantity"""",
            ),
            Triple(
                "a value in place of none keeps its name",
                "SELECT coalesce(price, 0) AS price FROM sales ORDER BY sales.price",
                """"sales"."price"""",
            ),
            Triple(
                "a sum keeps its name, with a cut",
                "SELECT quantity + 1 AS quantity, price FROM sales ORDER BY sales.quantity DESC LIMIT 2",
                """"sales"."quantity" DESC""",
            ),
            Triple(
                "a converted key of a grouping keeps its name",
                "SELECT CAST(price AS INT) AS price, count(*) AS n FROM sales GROUP BY price ORDER BY sales.price",
                """"sales"."price"""",
            ),
            Triple(
                "one key of a grouping takes the name of the other",
                "SELECT s.store AS quantity, sum(s.price) AS x FROM sales s GROUP BY s.store, s.quantity " +
                    "ORDER BY s.quantity, s.store",
                """"sales"."quantity", "store"""",
            ),
            Triple(
                "a total takes the name of a key",
                "SELECT store, sum(price) AS quantity FROM sales GROUP BY store, quantity ORDER BY sales.quantity, store",
                """"sales"."quantity", "store"""",
            ),
            Triple(
                "different rows",
                "SELECT DISTINCT quantity AS store, store AS quantity FROM sales ORDER BY store DESC, quantity",
                """"sales"."quantity" DESC, "sales"."store"""",
            ),
            Triple(
                "the names differ in capitals alone, which DuckDB and a query server do not tell apart",
                """SELECT quantity AS "Ticket", ticket AS q FROM sales ORDER BY sales.ticket DESC LIMIT 2""",
                """"sales"."ticket" DESC""",
            ),
            Triple(
                "a computed value keeps its name but for a capital",
                """SELECT round(price) AS "Price", ticket FROM sales ORDER BY sales.price, ticket""",
                """"sales"."price", "ticket"""",
            ),
            Triple(
                "a column has the name of the table",
                "SELECT ticket AS sales, quantity AS ticket FROM sales ORDER BY sales.ticket DESC LIMIT 2",
                """"sales"."ticket" DESC""",
            ),
            Triple(
                "a list of values, which has a name of its own",
                "SELECT z.q AS p, z.p AS q FROM (VALUES (1, 9), (2, 8)) AS z (p, q) ORDER BY z.q LIMIT 1",
                """"t"."q"""",
            ),
            Triple(
                "a key with a parameter, which comes out of an inner statement",
                "$choice SELECT quantity AS s, count(ticket) AS n FROM v GROUP BY v.s, quantity " +
                    "ORDER BY v.s DESC, quantity LIMIT 3",
                """"t"."s" DESC, "${'$'}f1"""",
            ),
            Triple(
                "two keys that are not selected, one with a parameter",
                "$choice SELECT quantity AS s, count(ticket) AS n FROM v GROUP BY v.s, quantity, ticket " +
                    "ORDER BY v.s DESC, ticket DESC, quantity LIMIT 3",
                """"t"."s" DESC, "ticket" DESC, "${'$'}f1"""",
            ),
        ).forEach { (form, sql, keys) ->
            named.forEach { dialect ->
                "$form: the key has its table, $dialect" { sort(written(sql, dialect)) shouldBe keys }
            }
            "$form: the text can be read and written again" {
                // A placeholder is a name again when a query server reads the text.
                val once = written(sql)
                sort(written(once.replace("?", "{many}"))) shouldBe sort(once)
            }
        }

        "a sort in an inner statement" {
            written(
                "WITH a AS (SELECT quantity AS ticket, ticket AS quantity FROM sales ORDER BY sales.quantity DESC " +
                    "LIMIT 3) SELECT a.ticket AS x, a.quantity AS ticket FROM a ORDER BY x",
            ) shouldBe
                """SELECT * FROM (SELECT "quantity" AS "x", "ticket" FROM "sales" ORDER BY "sales"."quantity" """ +
                """DESC NULLS LAST FETCH NEXT 3 ROWS ONLY) AS "t1" ORDER BY "x" NULLS FIRST"""
        }

        listOf(
            "puts the columns in another order" to "SELECT a.store, a.quantity, a.ticket FROM a",
            "drops a column" to "SELECT a.ticket, a.quantity FROM a",
            "computes with one" to "SELECT a.quantity + 0 AS k, a.ticket FROM a",
        ).forEach { (next, select) ->
            named.forEach { dialect ->
                "sorted and cut, and then a step that $next, $dialect" {
                    val cut =
                        "WITH a AS (SELECT store, quantity AS ticket, ticket AS quantity FROM sales " +
                            "ORDER BY sales.quantity DESC, sales.ticket LIMIT 3) "
                    sort(written(cut + select, dialect)) shouldBe """"sales"."quantity" DESC, "sales"."ticket""""
                }
            }
        }

        // ---- no other output column has the name: nothing moves ----

        listOf(
            Triple(
                "a column as it is",
                "SELECT ticket, quantity AS q FROM sales ORDER BY ticket DESC LIMIT 2",
                """"ticket" DESC""",
            ),
            Triple(
                "a column under another name",
                "SELECT ticket AS t, quantity AS q FROM sales ORDER BY t",
                """"ticket"""",
            ),
            Triple(
                "a column that is not selected",
                "SELECT ticket FROM sales ORDER BY quantity",
                """"quantity"""",
            ),
            Triple(
                "a name in capitals, which is another name",
                """SELECT ticket, quantity AS "TICKET2" FROM sales ORDER BY ticket""",
                """"ticket"""",
            ),
            Triple(
                "a column under its own name in capitals",
                """SELECT ticket AS "TICKET", quantity FROM sales ORDER BY sales.ticket DESC LIMIT 2""",
                """"ticket" DESC""",
            ),
            Triple(
                "a total by its name",
                "SELECT store, sum(quantity) AS n FROM sales GROUP BY store ORDER BY n DESC",
                """SUM("quantity") DESC""",
            ),
            Triple(
                "an expression, in which PostgreSQL reads the table's column",
                "SELECT 0 - quantity AS quantity FROM sales ORDER BY quantity",
                """0 - "quantity"""",
            ),
            Triple(
                "two tables: each key has its table already",
                "SELECT a.store AS ticket, b.ticket AS store FROM sales a JOIN sales b ON a.ticket = b.ticket " +
                    "ORDER BY a.ticket DESC LIMIT 2",
                """"sales"."ticket" DESC""",
            ),
        ).forEach { (form, sql, keys) ->
            named.forEach { dialect ->
                "$form: the sort stays as it was, $dialect" { sort(written(sql, dialect)) shouldBe keys }
            }
        }

        "a union has no table to name, and its output names are the ones that count" {
            val text =
                written(
                    "SELECT quantity AS ticket, ticket AS quantity FROM sales WHERE store = 1 UNION ALL " +
                        "SELECT quantity, ticket FROM sales WHERE store = 2 ORDER BY ticket, quantity",
                )
            sort(text) shouldBe """"ticket", "quantity""""
            text.substringAfterLast(" ORDER BY ") shouldNotContain "."
        }
    })
