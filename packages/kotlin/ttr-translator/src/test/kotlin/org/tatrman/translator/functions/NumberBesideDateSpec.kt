// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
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
import org.tatrman.translator.params.SqlParam

/**
 * A number beside a date in `COALESCE` or `CASE` is refused when the statement is read. Calcite takes it for days since
 * 1970, so `COALESCE(sold, 0)` gave 1970-01-01 for an empty date, and nobody said so.
 */
class NumberBesideDateSpec :
    FunSpec({
        fun column(
            name: String,
            type: SurfaceType,
            kind: PhysicalType.Kind? = null,
        ) = ModelColumn(name, type, nullable = true, physicalType = kind?.let { PhysicalType(it) })

        val item =
            ModelTable(
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName("item")
                    .build(),
                listOf(
                    column("id", SurfaceType.INT),
                    column("qty", SurfaceType.INT),
                    column("price", SurfaceType.FLOAT),
                    column("name", SurfaceType.TEXT),
                    column("sold", SurfaceType.DATETIME, PhysicalType.Kind.DATE),
                    column("stamp", SurfaceType.DATETIME),
                    column("opens", SurfaceType.DATETIME, PhysicalType.Kind.TIME),
                ),
                listOf("id"),
                null,
            )
        val translator = Translator(InMemoryModelHandle(listOf(item)))
        val placeholder = Regex("""\{(\w+)}""")

        fun parse(
            sql: String,
            type: String = "",
        ): ParseResult {
            val names = placeholder.findAll(sql).map { it.groupValues[1] }.distinct()
            return translator.parseToRelNode(
                sql,
                Language.SQL,
                parameters = names.map { SqlParam(it, type, null) }.toList(),
            )
        }

        fun refusal(
            sql: String,
            type: String = "",
        ): String =
            withClue("$type: $sql") {
                val failure = parse(sql, type).shouldBeInstanceOf<ParseResult.Failure>()
                failure.code shouldBe "validation_failed"
                failure.message
            }

        fun texts(
            sql: String,
            type: String = "",
        ): List<String> {
            val plan = withClue("$type: $sql") { parse(sql, type).shouldBeInstanceOf<ParseResult.Success>() }.plan
            return listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB, SqlDialect.MSSQL).map {
                translator
                    .unparseFromRelNode(plan, Language.SQL, it)
                    .shouldBeInstanceOf<UnparseResult.Success>()
                    .output
            }
        }

        test("the message shows the piece of the statement and says what to write") {
            refusal("SELECT id,\n  COALESCE(sold, 0) AS r FROM item") shouldBe
                "A whole number stands beside a date in COALESCE: `COALESCE(sold, 0)`. A number is not a date. " +
                "Write a date there, as in `DATE '2026-01-01'`, or leave it out, and an empty date stays empty."
            refusal("SELECT CASE WHEN id > 1 THEN sold ELSE 0 END AS r FROM item") shouldBe
                "A whole number stands beside a date in CASE: `CASE WHEN id > 1 THEN sold ELSE 0 END`. " +
                "A number is not a date. Write a date there, as in `DATE '2026-01-01'`, or leave it out, and an empty date stays empty."
        }

        for (date in listOf("sold", "stamp", "CAST(name AS DATE)", "MAX(sold)")) {
            test("a whole number beside $date is refused") {
                for (sql in listOf(
                    "COALESCE($date, 0)",
                    "COALESCE($date, 5)",
                    "COALESCE(0, $date)",
                    "COALESCE($date, NULL, 0)",
                    "COALESCE(COALESCE($date, NULL), 0)",
                    "CASE WHEN MAX(id) > 1 THEN $date ELSE 0 END",
                    "CASE WHEN MAX(id) > 1 THEN 0 ELSE $date END",
                    "CASE WHEN MAX(id) > 1 THEN $date WHEN MAX(id) > 0 THEN 0 END",
                    "CASE MAX(id) WHEN 1 THEN $date ELSE 0 END",
                )) {
                    refusal("SELECT $sql AS r FROM item GROUP BY sold, stamp, name") shouldContain
                        "A whole number stands beside a date in ${sql.take(4).replace("COAL", "COALESCE")}: `$sql`."
                }
            }
        }

        test("a column, a count, a sum and an inner query are numbers too") {
            for (number in listOf("qty", "qty + 1", "(SELECT MAX(qty) FROM item)", "CASE WHEN id > 1 THEN 0 END")) {
                refusal("SELECT COALESCE(sold, $number) AS r FROM item") shouldContain "`COALESCE(sold, $number)`"
            }
            refusal("SELECT COALESCE(MAX(sold), COUNT(*)) AS r FROM item") shouldContain
                "`COALESCE(MAX(sold), COUNT(*))`"
        }

        test("it is found at every place of a statement") {
            for (sql in listOf(
                "SELECT MIN(COALESCE(sold, 0)) AS r FROM item",
                "SELECT COUNT(DISTINCT COALESCE(sold, 0)) AS r FROM item",
                "SELECT id FROM item WHERE COALESCE(sold, 0) > DATE '2026-01-01'",
                "SELECT id FROM item ORDER BY COALESCE(sold, 0)",
                "SELECT COUNT(*) AS n FROM item GROUP BY COALESCE(sold, 0)",
                "SELECT a.id FROM item a JOIN item b ON COALESCE(a.sold, 0) = b.sold",
                "SELECT id FROM (SELECT id, COALESCE(sold, 0) AS s FROM item) x",
                "SELECT id, ROW_NUMBER() OVER (ORDER BY COALESCE(sold, 0)) AS n FROM item",
            )) {
                refusal(sql) shouldContain "A whole number stands beside a date in COALESCE: `COALESCE("
            }
        }

        test("a parameter stands in the message by its name") {
            val case = "CASE WHEN {p} IS NULL THEN 0 ELSE sold END"
            for (type in listOf("", "int", "datetime", "text")) {
                refusal("SELECT $case AS r FROM item", type) shouldContain "`$case`"
            }
            for (type in listOf("", "int", "datetime")) {
                refusal("SELECT COALESCE({p}, sold, 0) AS r FROM item", type) shouldContain "`COALESCE({p}, sold, 0)`"
            }
            // The first try ends at another parameter, whose type nothing tells.
            refusal("SELECT '{a}' || {b} AS t, COALESCE(sold, {p}, 0) AS r FROM item", "int") shouldContain
                "`COALESCE(sold, {p}, 0)`"
        }

        test("a parameter that is declared a number is one") {
            for (sql in listOf(
                "COALESCE(sold, {p})",
                "COALESCE({p}, sold)",
                "CASE WHEN id > 1 THEN sold ELSE {p} END",
            )) {
                refusal("SELECT $sql AS r FROM item", "int") shouldContain "A whole number stands beside a date in "
                refusal("SELECT $sql AS r FROM item", "float") shouldContain "A number stands beside a date in "
                for (type in listOf(
                    "",
                    "datetime",
                    "date",
                )) {
                    parse("SELECT $sql AS r FROM item", type).shouldBeInstanceOf<ParseResult.Success>()
                }
            }
        }

        test("beside a text, a column or a parameter that is declared one, each value is a text") {
            parse("SELECT COALESCE(sold, name, 0) AS r FROM item").shouldBeInstanceOf<ParseResult.Success>()
            for (sql in listOf("COALESCE({p}, sold, 0)", "COALESCE(sold, {p}, 0)")) {
                parse("SELECT $sql AS r FROM item", "text").shouldBeInstanceOf<ParseResult.Success>()
            }
        }

        test("the piece is found in a text with tabs, Windows line ends and letters of two units") {
            refusal(
                "SELECT\tid,\r\n\t'Kč š😀' AS u,\r\n\tCOALESCE({p},\r\n\t\tsold, 0, {q}) AS r\r\nFROM item",
                "int",
            ) shouldContain
                "in COALESCE: `COALESCE({p}, sold, 0, {q})`."
        }

        test("the place in the list does not matter, nor does a COALESCE in another") {
            for (type in listOf("", "int", "float", "datetime", "date")) {
                for (sql in listOf(
                    "COALESCE(sold, 0, {p})",
                    "COALESCE(0, sold, {p})",
                    "COALESCE({p}, 0, sold)",
                    "COALESCE(COALESCE(sold, {p}), 0)",
                    "COALESCE(sold, COALESCE({p}, 0))",
                    "COALESCE({p}, COALESCE(sold, 0))",
                    "CASE WHEN id > 1 THEN COALESCE(sold, {p}) ELSE 0 END",
                )) {
                    refusal("SELECT $sql AS r FROM item", type) shouldContain " stands beside a date in "
                }
            }
        }

        test("nor does it matter that a parameter without a type stands beside a text, too") {
            refusal("SELECT COALESCE({p}, sold, 0) AS r, COALESCE({p}, name) AS s FROM item") shouldContain
                "`COALESCE({p}, sold, 0)`"
            for (sql in listOf("COALESCE({p}, sold)", "COALESCE({p}, 0)", "COALESCE({p}, sold, name, 0)")) {
                parse("SELECT $sql AS r, COALESCE({p}, name) AS s FROM item").shouldBeInstanceOf<ParseResult.Success>()
            }
        }

        test("the date itself can be the parameter") {
            for (type in listOf("datetime", "date", "timestamp")) {
                for (sql in listOf(
                    "COALESCE({p}, 0)",
                    "COALESCE(qty, {p})",
                    "COALESCE({p}, {p}, 0)",
                    "CASE WHEN id = 1 THEN 0 ELSE {p} END",
                    "CASE WHEN id = 1 THEN {p} ELSE qty END",
                    "CASE WHEN {p} IS NULL THEN 0 ELSE {p} END",
                    "CASE id WHEN 1 THEN {p} WHEN 2 THEN 0 END",
                )) {
                    refusal("SELECT $sql AS r FROM item", type) shouldContain
                        "A whole number stands beside a date in ${sql.takeWhile { it.isLetter() }}: `$sql`."
                }
                refusal("SELECT id FROM item WHERE sold = COALESCE({p}, 0)", type) shouldContain "`COALESCE({p}, 0)`"
            }
        }

        test("a time beside a whole number is refused too") {
            refusal("SELECT COALESCE(opens, 0) AS r FROM item") shouldBe
                "A whole number stands beside a time in COALESCE: `COALESCE(opens, 0)`. A number is not a time. " +
                "Write a time there, as in `TIME '08:00:00'`, or leave it out, and an empty time stays empty."
        }

        test("what was right stays as it is") {
            for (sql in listOf(
                "COALESCE(sold, DATE '2026-01-01')",
                "COALESCE(stamp, DATE '2026-01-01')",
                "COALESCE(sold, stamp)",
                "COALESCE(sold, '2026-01-01')",
                "COALESCE(sold, '0')",
                "COALESCE(sold, NULL)",
                "COALESCE(CAST(sold AS VARCHAR), '0')",
                "COALESCE(qty, 0)",
                "COALESCE(price, 0)",
                "COALESCE(YEAR(sold), 0)",
                "COALESCE(DATEDIFF(day, sold, stamp), 0)",
                "CASE WHEN sold IS NULL THEN 0 ELSE 1 END",
                "CASE WHEN sold > DATE '2026-01-01' THEN qty ELSE 0 END",
                "CASE sold WHEN DATE '2026-01-01' THEN 1 ELSE 0 END",
                "CASE WHEN id > 1 THEN sold END",
                "DATEADD(day, 5, sold)",
                "sold + 1",
            )) {
                for (text in texts("SELECT $sql AS r FROM item")) text shouldNotContain "1970"
            }
        }
    })
