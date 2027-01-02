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
import org.tatrman.translator.framework.PhysicalType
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
 * A group of constants only, `SELECT DISTINCT 1` or what an `EXISTS` becomes, over an inner query that finds nothing.
 *
 * Such a group has no row then. Calcite's decorrelator made one fixed row of it, whatever the inner query found, so the
 * condition was lost without an error. Each form is here over a condition that finds nothing and over one that finds
 * something.
 *
 * The cases stand in `groups/constant-groups.json`. Their texts are compared in every run. On PostgreSQL each text gives
 * the rows of its question sent directly, with the same opt-in as [WindowsAndUnionsSpec] (`TTRP_CONFORM_PG=1` with
 * `TTR_CONN_ERP_PG`).
 */
class ConstantGroupsSpec :
    FunSpec({
        val live = System.getenv("TTRP_CONFORM_PG") == "1"
        val schema = "groups_${UUID.randomUUID().toString().take(8)}"
        val cases =
            requireNotNull(javaClass.getResource("/groups/constant-groups.json")) { "no case file" }
                .let { ObjectMapper().readTree(it)["cases"] }

        fun whole(name: String) = ModelColumn(name, SurfaceType.INT, nullable = true)

        val lines =
            ModelTable(
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("return_request_line")
                    .build(),
                listOf("line_id", "request_number", "item", "quantity").map(::whole) +
                    ModelColumn(
                        "unit_price",
                        SurfaceType.FLOAT,
                        nullable = true,
                        PhysicalType(PhysicalType.Kind.DECIMAL, 12, 2),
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
                                    (r.getObject(column) as Number?)?.let {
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
                                "quantity int, unit_price numeric(12, 2))",
                        )
                        // The prices of 5 and 6 fit into their column, and their sum does not.
                        s.execute(
                            "INSERT INTO $schema.return_request_line VALUES (1, 990, 7, 3, 1.25), " +
                                "(2, 990, 7, NULL, NULL), (3, 990, 8, 4, 2.5), (4, 991, 9, 9, 4.5), " +
                                "(5, 991, 9, 2, 6000000000), (6, 991, 9, 2, 6000000000)",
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
