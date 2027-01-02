// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.ParameterBinding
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
import org.tatrman.translator.params.SqlParam
import kotlin.concurrent.thread

/**
 * The look for a number beside a date, where a value of the `CASE` is an inner query or another `CASE`. Calcite keeps
 * no type of a query that it has refused, and goes in circles when it is asked for it again. And a value that is asked
 * twice on each level takes twice the time with each level.
 */
class NumberBesideDateInnerQuerySpec :
    FunSpec({
        val item =
            ModelTable(
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("item")
                    .build(),
                listOf(
                    ModelColumn("id", SurfaceType.INT, nullable = false),
                    ModelColumn("qty", SurfaceType.INT, nullable = true),
                    ModelColumn("name", SurfaceType.TEXT, nullable = true),
                    ModelColumn("sold", SurfaceType.DATETIME, nullable = true),
                ),
                listOf("id"),
                null,
            )
        val translator = Translator(InMemoryModelHandle(listOf(item)))

        fun parse(
            sql: String,
            type: String = "",
        ): ParseResult =
            translator.parseToRelNode(
                sql,
                Language.SQL,
                parameters = if ("{p}" in sql) listOf(SqlParam("p", type, null)) else emptyList(),
            )

        fun isAnswered(
            sql: String,
            type: String = "",
        ) = withClue("$type: $sql") {
            val plan = parse(sql, type).shouldBeInstanceOf<ParseResult.Success>().plan
            val sent = if ("{p}" in sql) listOf(ParameterBinding.newBuilder().setName("p").build()) else emptyList()
            for (dialect in listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB, SqlDialect.MSSQL)) {
                translator
                    .unparseFromRelNode(plan, Language.SQL, dialect, parameters = sent)
                    .shouldBeInstanceOf<UnparseResult.Success>()
            }
        }

        fun refusal(
            sql: String,
            type: String = "",
        ): String = withClue("$type: $sql") { parse(sql, type).shouldBeInstanceOf<ParseResult.Failure>().message }

        val inner =
            listOf(
                "(SELECT {p})",
                "(SELECT {p} FROM item i WHERE i.id = 1)",
                "(SELECT MAX({p}) FROM item i)",
                "(SELECT COALESCE({p}, {p}))",
                "(SELECT (SELECT {p}))",
                "(SELECT (SELECT (SELECT {p})))",
            )

        /** [query] at each place where a value of a `CASE` can stand, beside [column]. */
        fun places(
            column: String,
            query: String,
        ) = listOf(
            "SELECT COALESCE($column, $query) AS r FROM item",
            "SELECT COALESCE($query, $column) AS r FROM item",
            "SELECT COALESCE($column, NULL, $query) AS r FROM item",
            "SELECT COALESCE($column, COALESCE($column, $query)) AS r FROM item",
            "SELECT CASE WHEN id > 1 THEN $column ELSE $query END AS r FROM item",
            "SELECT CASE WHEN id > 1 THEN $query ELSE $column END AS r FROM item",
            "SELECT id FROM item WHERE COALESCE($column, $query) = $column",
            "SELECT id FROM item WHERE $column IN (COALESCE($column, $query), $column)",
            "SELECT qty, MAX($column) AS m FROM item GROUP BY qty HAVING COALESCE(MAX($column), $query) = MAX($column)",
        )

        for ((column, type) in listOf("qty" to "int", "sold" to "datetime", "name" to "text")) {
            test("an inner query of a parameter beside $column is answered, at each place and whatever its depth") {
                for (query in inner) {
                    for (sql in places(column, query)) {
                        isAnswered(sql)
                        isAnswered(sql, type)
                    }
                }
                isAnswered("SELECT id FROM item ORDER BY COALESCE($column, (SELECT {p}))")
            }
        }

        test("an inner query that gives a number is refused beside a date, also where its parameter is declared one") {
            for (query in inner) {
                for (sql in places("sold", query)) {
                    refusal(sql, "int") shouldContain
                        "A whole number stands beside a date"
                }
            }
            for (query in listOf("(SELECT 0)", "(SELECT MAX(qty) FROM item i)", "(SELECT (SELECT 0))")) {
                for (sql in places("sold", query)) refusal(sql) shouldContain "A whole number stands beside a date"
            }
        }

        test("a query with a name, and one that reads itself by its name") {
            isAnswered("WITH a AS (SELECT {p} AS v) SELECT COALESCE(qty, (SELECT v FROM a)) AS r FROM item", "int")
            isAnswered(
                "WITH a AS (SELECT MAX(qty) AS v FROM item WHERE id > {p}) " +
                    "SELECT COALESCE((SELECT v FROM a), (SELECT v + 1 FROM a)) AS r FROM item",
            )
            // Not every database text can be written for it, so it is only read here: it has to come to an end.
            val sql =
                "WITH RECURSIVE t (n) AS (SELECT 1 UNION ALL " +
                    "SELECT COALESCE(n + 1, (SELECT {p})) FROM t WHERE n < 5) SELECT COALESCE(n, (SELECT {p})) AS r FROM t"
            for (type in listOf("", "int")) parse(sql, type)
        }

        test("a second query is not asked for when the first one is refused") {
            for (query in inner) {
                isAnswered("SELECT COALESCE(qty, $query, $query, (SELECT MAX(qty) FROM item), 0) AS r FROM item")
                refusal("SELECT COALESCE(sold, $query, (SELECT 0), 0) AS r FROM item", "int") shouldContain "a date"
            }
        }

        test("forty levels take no longer than a moment") {
            fun nested(
                level: (String) -> String,
                last: String,
            ) = (1..40).fold(last) { text, _ -> level(text) }
            for (type in listOf("", "int")) {
                for (sql in listOf(
                    nested({ "COALESCE(qty, $it)" }, "{p}"),
                    nested({ "COALESCE(qty, $it)" }, "(SELECT {p})"),
                    nested({ "CASE WHEN id > 1 THEN qty ELSE $it END" }, "{p}"),
                    nested({ "COALESCE(qty, NULL, $it)" }, "0"),
                )) {
                    var result: ParseResult? = null
                    val reading = thread(isDaemon = true) { result = parse("SELECT $sql AS r FROM item", type) }
                    reading.join(20_000)
                    withClue("$type: ${sql.take(60)}") {
                        reading.isAlive shouldBe false
                        result.shouldBeInstanceOf<ParseResult.Success>()
                    }
                }
            }
        }
    })
