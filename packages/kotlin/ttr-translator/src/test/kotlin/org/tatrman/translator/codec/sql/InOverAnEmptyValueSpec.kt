// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.PlanNode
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
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * `x IN (SELECT …)` over a list that holds a NULL, asked for TRUE or FALSE. Where `x` is not found it is neither, and the
 * text has to say so: `NOT IN` in its place gives no row at all.
 *
 * The cases stand in `membership/in-over-an-empty-value.json`. Their texts are compared in every run. On PostgreSQL each
 * text gives the rows of its question sent directly, with the same opt-in as [ConstantGroupsSpec] (`TTRP_CONFORM_PG=1`
 * with `TTR_CONN_ERP_PG`).
 */
class InOverAnEmptyValueSpec :
    FunSpec({
        val live = System.getenv("TTRP_CONFORM_PG") == "1"
        val schema = "membership_${UUID.randomUUID().toString().take(8)}"
        val cases =
            requireNotNull(javaClass.getResource("/membership/in-over-an-empty-value.json")) { "no case file" }
                .let { ObjectMapper().readTree(it)["cases"] }

        fun whole(
            name: String,
            nullable: Boolean = true,
        ) = ModelColumn(name, SurfaceType.INT, nullable)

        val lines =
            ModelTable(
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("return_request_line")
                    .build(),
                listOf(
                    whole("line_id", nullable = false),
                    whole("request_number"),
                    whole("item"),
                    whole("quantity"),
                ),
                primaryKey = listOf("line_id"),
            )
        val translator = Translator(InMemoryModelHandle(listOf(lines)))

        fun parsed(question: String) =
            translator.parseToRelNode(
                question,
                Language.SQL,
                targetSchema = SchemaCode.DB,
                sourceSchema = SchemaCode.DB,
            )

        fun text(
            question: String,
            dialect: SqlDialect,
        ): String {
            val plan = parsed(question).shouldBeInstanceOf<ParseResult.Success>().plan
            // As a service reads it: from its bytes.
            return translator
                .unparseFromRelNode(PlanNode.parseFrom(plan.toByteArray()), Language.SQL, dialect)
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
        }

        fun connection(): Connection {
            val endpoint =
                requireNotNull(System.getenv("TTR_CONN_ERP_PG")?.let(::URI)) {
                    "TTRP_CONFORM_PG=1 requires TTR_CONN_ERP_PG"
                }
            val auth = endpoint.userInfo.split(":", limit = 2)
            val port = if (endpoint.port > 0) endpoint.port else 5432
            return DriverManager
                .getConnection("jdbc:postgresql://${endpoint.host}:$port${endpoint.path}", auth[0], auth[1])
                .also { it.createStatement().use { s -> s.execute("SET search_path TO $schema") } }
        }

        /** The rows in an order of their own, a number with at most nine digits after the point. */
        fun Connection.rows(sql: String): List<String> =
            createStatement().use { statement ->
                statement.executeQuery(sql).use { r ->
                    buildList {
                        while (r.next()) {
                            val row =
                                (1..r.metaData.columnCount).map { column ->
                                    r.getObject(column)?.let {
                                        if (it is Boolean) return@let it.toString()
                                        BigDecimal(it.toString())
                                            .setScale(9, RoundingMode.HALF_UP)
                                            .stripTrailingZeros()
                                            .toPlainString()
                                    } ?: "empty"
                                }
                            add(row.joinToString(" | "))
                        }
                    }.sorted()
                }
            }

        beforeSpec {
            if (live) {
                connection().use { c ->
                    c.createStatement().use { s ->
                        s.execute("CREATE SCHEMA $schema")
                        s.execute(
                            "CREATE TABLE $schema.return_request_line (line_id int, request_number int, item int, " +
                                "quantity int)",
                        )
                        s.execute(
                            "INSERT INTO $schema.return_request_line VALUES (1, 990, 7, 3), (2, 990, 7, NULL), " +
                                "(3, 990, 8, 4), (4, 991, 9, 9), (5, 991, 9, 2), (6, 991, 9, 2)",
                        )
                    }
                }
            }
        }
        afterSpec {
            if (live) connection().use { c -> c.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") } }
        }

        for (case in cases) {
            val id = case["id"].asText()
            val question = case["question"].asText()
            for ((key, dialect) in listOf("postgresql" to SqlDialect.POSTGRESQL, "mssql" to SqlDialect.MSSQL)) {
                val expected = case[key]?.asText() ?: continue
                test("$id: the text for $key") {
                    withClue(question) { text(question, dialect) shouldBe expected }
                }
            }
            test("$id: the rows of the direct question").config(enabled = live) {
                val sql = text(question, SqlDialect.POSTGRESQL)
                connection().use { c ->
                    val direct = c.rows(question)
                    withClue("$question\n$sql") { c.rows(sql) shouldBe direct }
                    withClue("$question\nThe condition does not find what the case says.") {
                        direct.size shouldBe case["rows"].asInt()
                    }
                }
            }
        }
    })
