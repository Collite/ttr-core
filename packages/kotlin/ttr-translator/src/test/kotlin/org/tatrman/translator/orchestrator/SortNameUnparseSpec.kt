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
 * In `ORDER BY`, PostgreSQL takes a bare name for an output column first. Where another output column has the name of
 * the table's column that the sort means, the key needs its table; where none has it, the text stays as it was.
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

        fun postgres(sql: String): String {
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
                .unparseFromRelNode(read.plan, Language.SQL, SqlDialect.POSTGRESQL, parameters = bound)
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        /** The last sort of the statement, without the place of the empty values and without the cut. */
        fun sort(text: String) =
            text
                .substringAfterLast(" ORDER BY ")
                .substringBefore(" FETCH ")
                .replace(Regex(" NULLS (FIRST|LAST)"), "")

        val choice = "WITH v AS (SELECT ticket, quantity, CASE WHEN quantity > {many} THEN 1 ELSE 0 END AS s FROM sales)"

        // ---- another output column has the name ----

        mapOf(
            "two columns change their names" to
                ("SELECT quantity AS ticket, ticket AS quantity FROM sales ORDER BY ticket DESC LIMIT 2" to
                    """"sales"."quantity" DESC"""),
            "a column takes the name of one that is not selected" to
                ("SELECT store AS ticket FROM sales ORDER BY sales.ticket" to """"sales"."ticket""""),
            "a rounded value keeps its name" to
                ("SELECT round(price) AS price, ticket FROM sales ORDER BY sales.price, ticket" to
                    """"sales"."price", "ticket""""),
            "a text in capitals keeps its name" to
                ("SELECT upper(name) AS name FROM sales ORDER BY sales.name, ticket" to
                    """"sales"."name", "ticket""""),
            "a turned value keeps its name" to
                ("SELECT 0 - quantity AS quantity FROM sales ORDER BY sales.quantity" to """"sales"."quantity""""),
            "a value in place of none keeps its name" to
                ("SELECT coalesce(price, 0) AS price FROM sales ORDER BY sales.price" to """"sales"."price""""),
            "a sum keeps its name, with a cut" to
                ("SELECT quantity + 1 AS quantity, price FROM sales ORDER BY sales.quantity DESC LIMIT 2" to
                    """"sales"."quantity" DESC"""),
            "a converted key of a grouping keeps its name" to
                ("SELECT CAST(price AS INT) AS price, count(*) AS n FROM sales GROUP BY price ORDER BY sales.price" to
                    """"sales"."price""""),
            "one key of a grouping takes the name of the other" to
                ("SELECT s.store AS quantity, sum(s.price) AS x FROM sales s GROUP BY s.store, s.quantity " +
                    "ORDER BY s.quantity, s.store" to """"sales"."quantity", "store""""),
            "a total takes the name of a key" to
                ("SELECT store, sum(price) AS quantity FROM sales GROUP BY store, quantity " +
                    "ORDER BY sales.quantity, store" to """"sales"."quantity", "store""""),
            "different rows" to
                ("SELECT DISTINCT quantity AS store, store AS quantity FROM sales ORDER BY store DESC, quantity" to
                    """"sales"."quantity" DESC, "sales"."store""""),
            "a column has the name of the table" to
                ("SELECT ticket AS sales, quantity AS ticket FROM sales ORDER BY sales.ticket DESC LIMIT 2" to
                    """"sales"."ticket" DESC"""),
            "a list of values, which has a name of its own" to
                ("SELECT z.q AS p, z.p AS q FROM (VALUES (1, 9), (2, 8)) AS z (p, q) ORDER BY z.q LIMIT 1" to
                    """"t"."q""""),
            "a key with a parameter, which comes out of an inner statement" to
                ("$choice SELECT quantity AS s, count(ticket) AS n FROM v GROUP BY v.s, quantity " +
                    "ORDER BY v.s DESC, quantity LIMIT 3" to """"t"."s" DESC, "${'$'}f1""""),
        ).forEach { (form, case) ->
            val (sql, keys) = case
            "$form: the key has its table" { sort(postgres(sql)) shouldBe keys }
            "$form: the text can be read and written again" {
                // A placeholder is a name again when a query server reads the text.
                val once = postgres(sql)
                sort(postgres(once.replace("?", "{many}"))) shouldBe sort(once)
            }
        }

        "a sort in an inner statement" {
            postgres(
                "WITH a AS (SELECT quantity AS ticket, ticket AS quantity FROM sales ORDER BY sales.quantity DESC LIMIT 3) " +
                    "SELECT a.ticket AS x, a.quantity AS ticket FROM a ORDER BY x",
            ) shouldBe
                """SELECT * FROM (SELECT "quantity" AS "x", "ticket" FROM "sales" ORDER BY "sales"."quantity" """ +
                """DESC NULLS LAST FETCH NEXT 3 ROWS ONLY) AS "t1" ORDER BY "x" NULLS FIRST"""
        }

        // ---- no other output column has the name: nothing moves ----

        mapOf(
            "a column as it is" to
                ("SELECT ticket, quantity AS q FROM sales ORDER BY ticket DESC LIMIT 2" to """"ticket" DESC"""),
            "a column under another name" to
                ("SELECT ticket AS t, quantity AS q FROM sales ORDER BY t" to """"ticket""""),
            "a column that is not selected" to ("SELECT ticket FROM sales ORDER BY quantity" to """"quantity""""),
            "a name in capitals, which is another name" to
                ("""SELECT ticket, quantity AS "TICKET2" FROM sales ORDER BY ticket""" to """"ticket""""),
            "a total by its name" to
                ("SELECT store, sum(quantity) AS n FROM sales GROUP BY store ORDER BY n DESC" to
                    """SUM("quantity") DESC"""),
            "an expression, in which PostgreSQL reads the table's column" to
                ("SELECT 0 - quantity AS quantity FROM sales ORDER BY quantity" to """0 - "quantity""""),
            "two tables: each key has its table already" to
                ("SELECT a.store AS ticket, b.ticket AS store FROM sales a JOIN sales b ON a.ticket = b.ticket " +
                    "ORDER BY a.ticket DESC LIMIT 2" to """"sales"."ticket" DESC"""),
        ).forEach { (form, case) ->
            val (sql, keys) = case
            "$form: the sort stays as it was" { sort(postgres(sql)) shouldBe keys }
        }

        "a union has no table to name, and its output names are the ones that count" {
            val text =
                postgres(
                    "SELECT quantity AS ticket, ticket AS quantity FROM sales WHERE store = 1 UNION ALL " +
                        "SELECT quantity, ticket FROM sales WHERE store = 2 ORDER BY ticket, quantity",
                )
            sort(text) shouldBe """"ticket", "quantity""""
            text.substringAfterLast(" ORDER BY ") shouldNotContain "."
        }
    })
