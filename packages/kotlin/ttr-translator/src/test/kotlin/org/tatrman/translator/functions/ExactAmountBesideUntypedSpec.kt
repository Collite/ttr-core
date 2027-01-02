// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import com.google.protobuf.Message
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import java.math.BigDecimal
import java.net.URI
import java.sql.DriverManager
import java.sql.Types

/**
 * An amount keeps its digits beside a parameter without a type. A model calls each column with decimals a `float`, also
 * an exact one, so the plan does not know which it has. A cast to that type in a `CASE` makes a float of the whole
 * column: 1.2345678901234567E19 in place of 12345678901234567890.1234. The database knows the type of its column.
 *
 * The texts are compared in every run. The rows need a PostgreSQL, with the opt-in of `RowWriteUnparserSpec`.
 */
class ExactAmountBesideUntypedSpec :
    FunSpec({
        val translator =
            Translator(
                InMemoryModelHandle.fromJson(
                    """
                    {"tables": {"item": {"id": "INT", "qty": "INT", "amount": "FLOAT", "loose": "FLOAT", "price": "FLOAT",
                                         "sold_on": "DATETIME", "name": "TEXT"}}}
                    """.trimIndent(),
                ),
            )

        fun names(sql: String) =
            Regex("""\{(\w+)}""")
                .findAll(sql)
                .map { it.groupValues[1] }
                .distinct()
                .toList()

        fun plan(sql: String): PlanNode =
            withClue(sql) {
                translator
                    .parseToRelNode(sql, Language.SQL, parameters = names(sql).map { SqlParam(it, "", null) })
                    .shouldBeInstanceOf<ParseResult.Success>()
            }.plan

        /** The plan as it is, and read from the plan once more, as a query server does after its rules on rows. */
        fun written(
            sql: String,
            dialect: SqlDialect,
            sameText: Boolean = true,
        ): UnparseResult.Success {
            val bindings = names(sql).map { ParameterBinding.newBuilder().setName(it).build() }

            fun of(plan: PlanNode) =
                translator
                    .unparseFromRelNode(plan, Language.SQL, dialect, parameters = bindings)
                    .shouldBeInstanceOf<UnparseResult.Success>()
            val again = String(plan(sql).toByteArray(), Charsets.ISO_8859_1)
            val twice = translator.parseToRelNode(again, Language.REL_NODE).shouldBeInstanceOf<ParseResult.Success>()
            val readAgain = withClue("read again: $sql") { of(twice.plan) }
            // A bound is written as 1.000E2 first and as 100.0 when the plan was read again.
            return of(plan(sql)).also { if (sameText) readAgain.output shouldBe it.output }
        }

        fun typesOf(message: Message): Set<String> {
            if (message is Expression && message.hasParameter()) return setOf(message.resultType)
            return message.allFields.values
                .flatMap { it as? List<*> ?: listOf(it) }
                .filterIsInstance<Message>()
                .flatMapTo(mutableSetOf(), ::typesOf)
        }

        val exact =
            listOf(
                "COALESCE({p}, %s)",
                "COALESCE(%s, {p})",
                "COALESCE({p}, %s, 0)",
                "COALESCE({p}, %s, 1000000)",
                "COALESCE({p}, %s, qty)",
                "COALESCE(%s, {p}, qty)",
                "COALESCE({p}, {q}, %s)",
                "COALESCE(NULL, {p}, %s)",
                "CASE WHEN {p} IS NOT NULL THEN {p} ELSE %s END",
                "CASE WHEN id < 9 THEN %s ELSE {p} END",
                "COALESCE({p}, %s * 1, 0)",
                "COALESCE(NULLIF({p}, 0), %s)",
                "COALESCE(CASE WHEN id > 9 THEN qty ELSE {p} END, %s)",
                "NULLIF(%s, {p})",
                "NULLIF(COALESCE({p}, %s), 0)",
                "COALESCE({p}, %s) * 1",
                "COALESCE({p}, %s) + 0",
            )
        val columns = listOf("amount", "loose", "price")

        context("no cast to a float, and on PostgreSQL one to a number with every digit") {
            exact.forEach { value ->
                test(value) {
                    val sql = "SELECT id, ${value.format("amount")} AS r FROM item"
                    listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach { dialect ->
                        withClue("$dialect") {
                            val text = written(sql, dialect).output.replace(Regex("\\s+"), " ")
                            text.replace("CAST(CAST(? AS VARCHAR) AS NUMERIC)", "?") shouldNotContain "CAST("
                        }
                    }
                }
            }
        }

        test("the empty value is sent with a type that a number can stand beside") {
            typesOf(plan("SELECT COALESCE({p}, amount) AS r FROM item")) shouldBe setOf("unknown:float")
            typesOf(plan("SELECT COALESCE({p}, amount, qty) AS r FROM item")) shouldBe setOf("unknown:float")
        }

        context("it sorts too") {
            listOf("qty", "amount").forEach { column ->
                val value = "COALESCE({p}, $column)"
                listOf(
                    "SELECT id FROM item ORDER BY $value",
                    "SELECT id, $value AS r FROM item ORDER BY $value",
                    "SELECT id, SUM($value) AS r FROM item GROUP BY id ORDER BY SUM($value)",
                ).forEach { sql ->
                    test(sql) { written(sql, SqlDialect.DUCKDB).output shouldNotContain "CAST(" }
                }
            }
        }

        // Two conditions on one column: `{p}` is the lower bound or the upper one, and 0.1 is the only amount in between.
        val ranges =
            listOf(
                "%s BETWEEN COALESCE({p}, 0) AND 100",
                "%s BETWEEN 0 AND COALESCE({p}, 100)",
                "%s >= COALESCE({p}, 0) AND %s <= 100",
                "%s < 100 AND %s > COALESCE({p}, 0)",
                "%s BETWEEN COALESCE({p}, 0) AND COALESCE({p}, 100)",
                "NOT (%s < COALESCE({p}, 0) OR %s > 100)",
                "%s * 2 BETWEEN COALESCE({p}, 0) AND 100",
                "%s <> COALESCE({p}, 5) AND %s <> 7 AND %s < 100",
                "%s >= CASE WHEN {p} IS NOT NULL THEN {p} ELSE 0 END AND %s <= 100",
            )
        columns.forEach { column ->
            ranges.forEach { range ->
                val condition = range.replace("%s", column)
                test("$condition is written, also where the type is declared") {
                    listOf(
                        "SELECT id FROM item WHERE $condition",
                        "SELECT qty, MAX($column) AS r FROM item GROUP BY qty HAVING ${range.replace(
                            "%s",
                            "MAX($column)",
                        )}",
                    ).forEach { sql ->
                        listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB, SqlDialect.MSSQL).forEach {
                            written(sql, it, sameText = false)
                        }
                        val declared =
                            translator
                                .parseToRelNode(sql, Language.SQL, parameters = listOf(SqlParam("p", "decimal", null)))
                                .shouldBeInstanceOf<ParseResult.Success>()
                        val binding =
                            ParameterBinding
                                .newBuilder()
                                .setName("p")
                                .setType("decimal")
                                .build()
                        translator
                            .unparseFromRelNode(
                                declared.plan,
                                Language.SQL,
                                SqlDialect.POSTGRESQL,
                                parameters = listOf(binding),
                            ).shouldBeInstanceOf<UnparseResult.Success>()
                    }
                }
            }
        }

        test("the value of a sort key is compared as it is sent") {
            listOf("qty", "amount").forEach { column ->
                val sql = "SELECT id FROM item ORDER BY NULLIF({p}, $column)"
                listOf("BIGINT", "DECIMAL").forEach { written(sql, SqlDialect.DUCKDB).output shouldNotContain it }
            }
        }

        test("a range that Calcite can work out keeps its text") {
            mapOf(
                "price BETWEEN 0 AND 100" to "\"price\" >= 0E0 AND \"price\" <= 1.000E2",
                "price BETWEEN 2 AND {p}" to "?",
            ).forEach { (condition, text) ->
                written("SELECT id FROM item WHERE $condition", SqlDialect.POSTGRESQL, sameText = false)
                    .output
                    .replace(Regex("\\s+"), " ") shouldContain text
            }
        }

        test("a whole number beside a parameter of two kinds is compared with its decimals, and divided as before") {
            fun text(sql: String) = written(sql, SqlDialect.POSTGRESQL).output
            val beside = "AND COALESCE({p}, name) <> 'x'"
            listOf("qty = {p}", "(qty, id) <> ({p}, 1)", "qty BETWEEN {p} AND 7", "qty IN ({p}, 9)").forEach {
                text("SELECT id FROM item WHERE $it $beside") shouldNotContain "BIGINT"
            }
            text("SELECT qty / {p} AS r FROM item WHERE COALESCE({p}, name) <> 'x'") shouldContain
                "\"qty\" / CAST(? AS BIGINT)"
        }

        context("the rows on PostgreSQL").config(enabled = System.getenv("TTRP_CONFORM_PG") == "1") {
            val at = requireNotNull(System.getenv("TTR_CONN_ERP_PG")?.let(::URI)) { "TTR_CONN_ERP_PG is missing" }
            val (user, password) = at.userInfo.split(":", limit = 2)
            val connection =
                DriverManager.getConnection("jdbc:postgresql://${at.host}:${at.port}${at.path}", user, password)
            afterSpec { connection.close() }
            connection.createStatement().use { s ->
                s.execute(
                    "CREATE TEMP TABLE item (id int, qty int, amount numeric(24, 4), loose numeric, price float8, " +
                        "sold_on date, name text)",
                )
                s.execute(
                    "INSERT INTO item VALUES " +
                        "(1, 3, 12345678901234567890.1234, 12345678901234567890.123456, 1.5, '2026-09-18', 'a'), " +
                        "(2, 7, 0.1, 0.1, 0.1, '2026-12-01', 'b')",
                )
            }

            /** As the worker of a query server sends them: an empty value with the type that the plan names. */
            fun rows(
                sql: String,
                value: Any?,
            ): List<String?> {
                val question = written(sql, SqlDialect.POSTGRESQL, sameText = false)
                val type =
                    when (typesOf(plan(sql)).singleOrNull { it != "unknown:ANY" }?.removePrefix("unknown:")) {
                        "int" -> Types.BIGINT
                        "float" -> Types.NUMERIC
                        "datetime" -> Types.TIMESTAMP
                        else -> Types.VARCHAR
                    }
                return connection.prepareStatement(question.output).use { s ->
                    question.parameters.forEachIndexed { i, _ ->
                        if (value == null) s.setNull(i + 1, type) else s.setObject(i + 1, value)
                    }
                    withClue("$value: ${question.output}") {
                        s.executeQuery().use { r -> buildList { while (r.next()) add(r.getString("r")) } }
                    }
                }
            }

            val digits =
                mapOf(
                    "amount" to listOf("12345678901234567890.1234", "0.1000"),
                    "loose" to listOf("12345678901234567890.123456", "0.1"),
                    "price" to listOf("1.5", "0.1"),
                )
            exact.forEach { value ->
                columns.forEach { column ->
                    test("${value.format(column)}, empty: every digit of the column") {
                        rows("SELECT ${value.format(column)} AS r FROM item ORDER BY id", null) shouldBe digits[column]
                    }
                }
            }
            columns.forEach { column ->
                test("COALESCE({p}, $column) is the value, with its decimals") {
                    val sql = "SELECT COALESCE({p}, $column) AS r FROM item"
                    rows(sql, 2.5) shouldBe listOf("2.5", "2.5")
                    rows(sql, 7L) shouldBe listOf("7", "7")
                    rows(sql, 1.2345678901234567E19)
                        .map { it?.toBigDecimal() }
                        .forEach { it?.compareTo(BigDecimal("1.2345678901234567E19")) shouldBe 0 }
                    rows(sql, "2.5") shouldBe listOf("2.5", "2.5")
                    rows("SELECT COALESCE({p}, $column, qty) AS r FROM item", 2.5) shouldBe listOf("2.5", "2.5")
                }
            }
            test("a sum and a product keep them too") {
                rows("SELECT SUM(COALESCE({p}, amount)) AS r FROM item", null) shouldBe
                    listOf("12345678901234567890.2234")
                rows("SELECT COALESCE({p}, amount) * 2 AS r FROM item ORDER BY id", null) shouldBe
                    listOf("24691357802469135780.2468", "0.2000")
            }
            test("a filter that is off for an empty value, and a number sent as a text") {
                columns.forEach { column ->
                    val sql = "SELECT id AS r FROM item WHERE $column = COALESCE({p}, $column) ORDER BY id"
                    rows(sql, null) shouldBe listOf("1", "2")
                    rows(sql, 0.1) shouldBe listOf("2")
                    rows(sql, "0.1") shouldBe listOf("2")
                }
            }
            columns.forEach { column ->
                ranges.forEach { range ->
                    test("${range.replace("%s", column)} finds the same with an empty value as its default") {
                        rows("SELECT id AS r FROM item WHERE ${range.replace("%s", column)} ORDER BY id", null) shouldBe
                            if (column == "price") listOf("1", "2") else listOf("2")
                    }
                }
                test("$column BETWEEN COALESCE({p}, 0) AND 100 goes by the value") {
                    val sql = "SELECT id AS r FROM item WHERE $column BETWEEN COALESCE({p}, 0) AND 100 ORDER BY id"
                    rows(sql, 0.1) shouldBe if (column == "price") listOf("1", "2") else listOf("2")
                    rows(sql, 0.2) shouldBe if (column == "price") listOf("1") else emptyList()
                }
            }
            test("a parameter beside a whole number and a text finds no 3 for a 3.5, and loses none") {
                fun ids(condition: String) =
                    rows("SELECT id AS r FROM item WHERE $condition AND COALESCE({p}, name) <> 'x' ORDER BY id", "3.5")
                ids("qty = {p}") shouldBe emptyList()
                ids("(qty, id) = ({p}, 1)") shouldBe emptyList()
                ids("(qty, id) <> ({p}, 1)") shouldBe listOf("1", "2")
                ids("(qty, id) IN (({p}, 1), (9, 9))") shouldBe emptyList()
                ids("(qty, id) NOT IN (({p}, 1), (9, 9))") shouldBe listOf("1", "2")
                ids("qty BETWEEN {p} AND 7") shouldBe listOf("2")
                ids("qty < {p}") shouldBe listOf("1")
            }
            test("a sort key takes an empty value, and compares 3.5 with its decimals") {
                val sql = "SELECT NULLIF({p}, qty) AS r FROM item ORDER BY NULLIF({p}, qty), id"
                rows(sql, null) shouldBe listOf(null, null)
                rows(sql, 3.5) shouldBe listOf("3.5", "3.5")
                rows(sql, 3L) shouldBe listOf(null, "3")
            }
            test("a range of the value itself takes a number that is sent as a text") {
                val sql = "SELECT id AS r FROM item WHERE COALESCE({p}, amount, 0) BETWEEN 0 AND 100 ORDER BY id"
                rows(sql, null) shouldBe listOf("2")
                rows(sql, "2.5") shouldBe listOf("1", "2")
                rows(sql, 200L) shouldBe emptyList()
            }
            // Its tables are not those of the outer query, in the condition that a COALESCE becomes too.
            test("an inner query with such a value is the first value of another") {
                listOf(
                    "SELECT COALESCE(MIN(b.amount), {p}) FROM item b",
                    "SELECT COALESCE(MIN(b.amount), {p}) FROM item b GROUP BY b.id HAVING b.id = 2",
                    "SELECT COALESCE(MIN(b.amount), {p}) FROM item b JOIN item d ON d.id = b.id",
                    "SELECT COALESCE((SELECT COALESCE(MIN(d.amount), {p}) FROM item d), MIN(b.amount)) FROM item b",
                ).forEach { inner ->
                    listOf("COALESCE(($inner), amount)", "COALESCE(($inner), amount, 0)").forEach { value ->
                        listOf(null, 2.5).forEach { sent ->
                            val found = rows("SELECT $value AS r FROM item WHERE id = 1", sent).single()
                            BigDecimal(found).compareTo(BigDecimal("0.1")) shouldBe 0
                        }
                    }
                }
                val noRow = "SELECT COALESCE(MAX(b.qty), {p}) FROM item b WHERE b.id = 9"
                rows("SELECT COALESCE(($noRow), qty) AS r FROM item ORDER BY id", null) shouldBe listOf("3", "7")
                rows("SELECT COALESCE(($noRow), qty) AS r FROM item ORDER BY id", 2.5)
                    .map { BigDecimal(it).compareTo(BigDecimal("2.5")) } shouldBe listOf(0, 0)
            }
            test("an inner query that depends on the outer row is one of the values") {
                listOf("amount" to "0.1", "loose" to "0.1", "price" to "0.1").forEach { (column, expected) ->
                    val inner = "SELECT MAX(COALESCE(b.$column, {p})) FROM item b WHERE b.qty = a.qty"
                    listOf("COALESCE(a.$column, ($inner))", "COALESCE(($inner), a.$column)").forEach { value ->
                        listOf(null, 2.5).forEach { sent ->
                            val found = rows("SELECT $value AS r FROM item a WHERE a.id = 2", sent).single()
                            BigDecimal(found).compareTo(BigDecimal(expected)) shouldBe 0
                        }
                    }
                }
            }
            test("ROUND to a number of places takes the value") {
                rows("SELECT ROUND(NULLIF({p}, qty), 1) AS r FROM item ORDER BY id", 2.25) shouldBe listOf("2.3", "2.3")
                rows("SELECT ROUND(NULLIF({p}, qty), 1) AS r FROM item ORDER BY id", 3L) shouldBe listOf(null, "3.0")
                rows("SELECT ROUND(COALESCE({p}, 0), 1) AS r FROM item ORDER BY id", 2.25) shouldBe listOf("2.3", "2.3")
                rows("SELECT ROUND(COALESCE({p}, amount), 1) AS r FROM item ORDER BY id", null) shouldBe
                    listOf("12345678901234567890.1", "0.1")
            }
            test("a sum beside a COALESCE of texts takes an empty value") {
                listOf("qty", "amount").forEach {
                    rows("SELECT $it + {p} AS r, COALESCE({p}, name) AS s FROM item ORDER BY id", null) shouldBe
                        listOf(null, null)
                }
                rows("SELECT qty + {p} AS r, COALESCE({p}, name) AS s FROM item ORDER BY id", "0.5")
                    .map { it?.toBigDecimal()?.stripTrailingZeros()?.toPlainString() }
                    .shouldBe(listOf("3.5", "7.5"))
            }
            test("NULLIF gives the value, or nothing") {
                columns.forEach { column ->
                    val sql = "SELECT NULLIF({p}, $column) AS r FROM item ORDER BY id"
                    rows(sql, null) shouldBe listOf(null, null)
                    rows(sql, 2.5) shouldBe listOf("2.5", "2.5")
                    rows(sql, 0.1) shouldBe listOf("0.1", null)
                }
            }
            test("a product with an exact factor is exact") {
                // The model has the digits of this one, and then a float beside it would make a float of the product.
                rows("SELECT CAST(amount AS DECIMAL(24, 4)) * COALESCE({p}, 1) AS r FROM item WHERE id = 1", 2.5)
                    .single()
                    ?.toBigDecimal()
                    ?.compareTo(BigDecimal("30864197253086419725.3085")) shouldBe 0
            }
            test("a date is a day, with no time and no other day") {
                listOf(
                    "COALESCE({p}, sold_on)",
                    "CASE WHEN id < 9 THEN sold_on ELSE {p} END",
                    "CASE WHEN {p} IS NOT NULL THEN {p} ELSE sold_on END",
                ).forEach { value ->
                    val sql = "SELECT $value AS r, name || {t} AS t FROM item ORDER BY id"
                    rows(sql, null) shouldBe listOf("2026-09-18", "2026-12-01")
                }
            }
            test("a whole number beside it is one too, and 2.5 stays 2.5") {
                rows("SELECT COALESCE({p}, qty) AS r FROM item ORDER BY id", null) shouldBe listOf("3", "7")
                rows("SELECT COALESCE({p}, qty) AS r FROM item ORDER BY id", 2.5) shouldBe listOf("2.5", "2.5")
            }
            test("an amount with more digits than a cast has room for is divided") {
                rows("SELECT COALESCE({p}, CAST(amount AS DECIMAL(24, 4))) / 2 AS r FROM item WHERE id = 1", null)
                    .single()
                    ?.toBigDecimal()
                    ?.compareTo(BigDecimal("6172839450617283945.0617")) shouldBe 0
            }
            test("an amount keeps its digits beside a CASE of whole numbers") {
                listOf(
                    "amount - COALESCE({p}, 0)",
                    "amount - COALESCE({p}, qty)",
                    "amount - NULLIF({p}, qty)",
                ).forEach {
                    withClue(it) {
                        rows("SELECT $it AS r FROM item WHERE id = 1", 2.5).single()?.toBigDecimal() shouldBe
                            BigDecimal("12345678901234567887.6234")
                    }
                }
            }
            test("whole numbers are divided as whole numbers") {
                rows("SELECT COALESCE({p}, qty) / 2 AS r FROM item ORDER BY id", null) shouldBe listOf("1", "3")
                rows("SELECT qty / NULLIF({p}, 0) AS r FROM item ORDER BY id", 2L) shouldBe listOf("1", "3")
                rows("SELECT CASE WHEN id > 1 THEN {p} ELSE qty END / 2 AS r FROM item ORDER BY id", 5L) shouldBe
                    listOf("1", "2")
                rows("SELECT NULLIF({p}, amount) / 2 AS r FROM item ORDER BY id", 5L) shouldBe listOf("2", "2")
            }
            test("the same parameter beside an amount and beside another kind") {
                listOf("name", "sold_on").forEach { other ->
                    listOf("amount", "qty").forEach { number ->
                        val sql = "SELECT COALESCE({p}, $number) AS r, COALESCE({p}, $other) AS s FROM item ORDER BY id"
                        withClue(sql) { rows(sql, null) shouldBe digits[number].orEmpty().ifEmpty { listOf("3", "7") } }
                    }
                }
                val compared = "SELECT COALESCE({p}, amount) AS r, NULLIF({p}, name) AS s FROM item ORDER BY id"
                rows(compared, null) shouldBe digits.getValue("amount")
                val numbers = "SELECT COALESCE({p}, amount) AS r, COALESCE({p}, qty) AS s FROM item ORDER BY id"
                rows(numbers, null) shouldBe digits.getValue("amount")
            }
            test("it sorts as numbers") {
                rows("SELECT id AS r FROM item ORDER BY COALESCE({p}, amount)", null) shouldBe listOf("2", "1")
                rows("SELECT COALESCE({p}, amount) AS r FROM item ORDER BY COALESCE({p}, amount)", null) shouldBe
                    digits.getValue("amount").reversed()
            }
            context("from an inner query") {
                listOf(
                    "SELECT COALESCE(x.v, amount) AS r FROM item CROSS JOIN (SELECT {p} AS v) x ORDER BY id",
                    "WITH x AS (SELECT {p} AS v) SELECT COALESCE(x.v, amount) AS r FROM item CROSS JOIN x ORDER BY id",
                    "SELECT COALESCE(x.v, x.amount) AS r FROM (SELECT id, amount, {p} AS v FROM item) x ORDER BY id",
                    "SELECT COALESCE((SELECT {p}), amount) AS r FROM item ORDER BY id",
                ).forEach { sql ->
                    test(sql) {
                        rows(sql, null)
                            .map { it?.toBigDecimal()?.stripTrailingZeros()?.toPlainString() }
                            .shouldBe(listOf("12345678901234567890.1234", "0.1"))
                    }
                }
            }
        }
    })
