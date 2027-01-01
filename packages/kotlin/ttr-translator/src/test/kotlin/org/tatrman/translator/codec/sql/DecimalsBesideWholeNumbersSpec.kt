// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import java.math.BigDecimal
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * A whole number beside a number with decimals. The measure is the database: a question gives exactly the rows that
 * the same question gives when it is sent directly, digit for digit and never rounded for the comparison.
 *
 * The cases stand in `numbers/decimals-beside-whole-numbers.json`. Their texts are compared in every run. Their rows
 * need a PostgreSQL, with the same opt-in as [RowWriteUnparserSpec] (`TTRP_CONFORM_PG=1` with `TTR_CONN_ERP_PG`).
 * A case that is `known` gives other rows than the direct question, for the reason it names. When one of them gives
 * the same rows, its test fails: take the mark away then.
 */
class DecimalsBesideWholeNumbersSpec :
    FunSpec({
        val live = System.getenv("TTRP_CONFORM_PG") == "1"
        val schema = "decimals_${UUID.randomUUID().toString().take(8)}"
        val file =
            requireNotNull(javaClass.getResource("/numbers/decimals-beside-whole-numbers.json")) { "no case file" }
                .let { ObjectMapper().readTree(it) }
        val translator = Translator(InMemoryModelHandle.fromJson("""{"tables": ${file["table"]}}"""))

        fun plan(
            question: String,
            share: Double?,
        ): PlanNode =
            translator
                .parseToRelNode(
                    question,
                    Language.SQL,
                    targetSchema = SchemaCode.DB,
                    sourceSchema = SchemaCode.DB,
                    parameters = listOfNotNull(share?.let { SqlParam("share", "float", it) }),
                ).shouldBeInstanceOf<ParseResult.Success>()
                .plan
                // As a service reads it: from its bytes.
                .let { PlanNode.parseFrom(it.toByteArray()) }

        fun text(
            plan: PlanNode,
            dialect: SqlDialect,
            share: Double? = null,
        ): String =
            translator
                .unparseFromRelNode(
                    plan,
                    Language.SQL,
                    dialect,
                    parameters =
                        listOfNotNull(
                            share?.let {
                                ParameterBinding
                                    .newBuilder()
                                    .setName("share")
                                    .setType("float")
                                    .setValue(Value.newBuilder().setFloatValue(it))
                                    .build()
                            },
                        ),
                ).shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")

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

        /** The rows in an order of their own. A number is its value: 4.70 is 4.7, and 4.70000001 is not. */
        fun Connection.rows(
            sql: String,
            share: Double? = null,
        ): List<String> =
            prepareStatement(sql).use { statement ->
                if (share != null) repeat(sql.count { it == '?' }) { statement.setDouble(it + 1, share) }
                statement.executeQuery().use { r ->
                    buildList {
                        while (r.next()) {
                            val row =
                                (1..r.metaData.columnCount).map { column ->
                                    when (val value = r.getObject(column)) {
                                        null -> "empty"
                                        is Number -> BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
                                        else -> value.toString()
                                    }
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
                            "CREATE TABLE $schema.return_line " +
                                "(line_id bigint, item bigint, quantity bigint, unit_price double precision)",
                        )
                        s.execute(
                            "INSERT INTO $schema.return_line VALUES (9901, 1, 2001, 1.5), (9902, 1, 3, 2.5), " +
                                "(9903, 1, 1, 3.5), (9904, 2, 7, 4.5), (9905, 2, 25001, 5.5), (9906, 2, 4, 6.5), " +
                                "(9907, 3, 5, 7.5), (9908, 3, 8, NULL), (9909, 3, 9, 9.5), (9910, 4, NULL, 10.5)",
                        )
                    }
                }
            }
        }
        afterSpec {
            if (live) connection().use { c -> c.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") } }
        }

        for (case in file["cases"]) {
            val id = case["id"].asText()
            val question = case["question"].asText()
            val shares: List<Double?> = case["share"]?.map(JsonNode::asDouble) ?: listOf(null)

            for ((key, dialect) in listOf("postgresql" to SqlDialect.POSTGRESQL, "mssql" to SqlDialect.MSSQL)) {
                val expected = case[key]?.asText() ?: continue
                test("$id: the text for $key") {
                    withClue(question) { text(plan(question, shares[0]), dialect, shares[0]) shouldBe expected }
                }
            }

            test("$id: the rows of the direct question").config(enabled = live) {
                connection().use { c ->
                    var found = 0
                    for (share in shares) {
                        val sql = text(plan(question, share), SqlDialect.POSTGRESQL, share)
                        val direct = c.rows(question.replace("{share}", "?"), share)
                        found += direct.size
                        withClue("$question\n$sql\nshare = $share\n${case["known"]?.asText().orEmpty()}") {
                            if (case.has("known")) {
                                c.rows(sql, share) shouldNotBe direct
                            } else {
                                c.rows(sql, share) shouldBe direct
                            }
                        }
                    }
                    withClue("$question\nA question without any row compares nothing.") { found shouldBeGreaterThan 0 }
                }
            }
        }

        // A rule on rows is not read from a text: it is put into the plan, above the scan, with a column of no type.
        for ((condition, rule) in listOf(
            "quantity = 4.7" to call("eq", quantity, number(4.7)),
            "quantity = 4.0" to call("eq", quantity, number(4.0)),
            "quantity IN (4.0, 4.7, 9.0)" to call("in", quantity, number(4.0), number(4.7), number(9.0)),
            "quantity <> 4.5" to call("not", call("eq", quantity, number(4.5))),
        )) {
            test("a rule on rows, $condition").config(enabled = live) {
                val sql = text(aboveTheScan(plan("SELECT line_id FROM return_line", null), rule), SqlDialect.POSTGRESQL)
                connection().use { c ->
                    withClue(sql) {
                        c.rows(sql) shouldBe c.rows("SELECT line_id FROM return_line WHERE $condition")
                    }
                }
            }
        }
    })

private val quantity: Expression =
    Expression
        .newBuilder()
        .setColumnRef(ColumnRef.newBuilder().setName("quantity").setType("unknown"))
        .setResultType("unknown")
        .build()

private fun number(value: Double): Expression =
    Expression
        .newBuilder()
        .setLiteral(Literal.newBuilder().setType("decimal").setFloatValue(value))
        .setResultType("decimal")
        .build()

private fun call(
    operation: String,
    vararg operands: Expression,
): Expression =
    Expression
        .newBuilder()
        .setFunction(FunctionCall.newBuilder().setOperation(operation).addAllOperands(operands.toList()))
        .setResultType("bool")
        .build()

private fun aboveTheScan(
    plan: PlanNode,
    rule: Expression,
): PlanNode =
    when (plan.nodeCase) {
        PlanNode.NodeCase.PROJECT ->
            plan
                .toBuilder()
                .apply { projectBuilder.input = aboveTheScan(plan.project.input, rule) }
                .build()
        else ->
            PlanNode
                .newBuilder()
                .setFilter(FilterNode.newBuilder().setInput(plan).setCondition(rule))
                .build()
    }
