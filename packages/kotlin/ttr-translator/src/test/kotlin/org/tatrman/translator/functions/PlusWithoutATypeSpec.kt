// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.PhysicalType
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import java.math.BigDecimal
import java.net.URI
import java.sql.DriverManager
import java.sql.SQLException

/**
 * A `+` with a parameter that is sent without a type. Beside a number it adds, beside a date it adds days, beside a
 * text it joins. So the measure is the same statement with the type declared: both give one text. Where nothing tells
 * what is meant, the statement is refused.
 *
 * The texts are compared in every run. The rows need a PostgreSQL, with the opt-in of `RowWriteUnparserSpec`.
 */
class PlusWithoutATypeSpec :
    FunSpec({
        val translator =
            InMemoryModelHandle
                .fromJson(
                    """
                    {"tables": {"item": {"id": "INT", "grp": "INT", "qty": "INT", "price": "FLOAT", "name": "TEXT",
                                         "ts": "DATETIME"}}}
                    """.trimIndent(),
                ).let { model ->
                    val decimal = PhysicalType(PhysicalType.Kind.DECIMAL, precision = 12, scale = 2)
                    val amt = ModelColumn("amt", SurfaceType.FLOAT, physicalType = decimal)
                    val tables = model.tables(SchemaCode.DB, "dbo").values
                    Translator(InMemoryModelHandle(tables.map { it.copy(columns = it.columns + amt) }))
                }
        val placeholder = Regex("""\{(\w+)}""")

        fun names(sql: String): List<String> =
            placeholder
                .findAll(sql)
                .map { it.groupValues[1] }
                .distinct()
                .toList()

        /** `{t}` is the text beside the plus that is asked about. */
        fun typeOf(
            name: String,
            type: String,
        ) = if (name == "t" && type != "") "text" else type

        fun parse(
            sql: String,
            type: String,
        ): ParseResult =
            translator.parseToRelNode(
                sql,
                Language.SQL,
                parameters = names(sql).map { SqlParam(it, typeOf(it, type), null) },
            )

        fun unparse(
            sql: String,
            type: String,
            dialect: SqlDialect,
        ): UnparseResult.Success {
            val plan = withClue("$type: $sql") { parse(sql, type).shouldBeInstanceOf<ParseResult.Success>() }.plan
            val bindings =
                names(sql).map {
                    ParameterBinding
                        .newBuilder()
                        .setName(it)
                        .setType(typeOf(it, type))
                        .build()
                }
            return translator
                .unparseFromRelNode(plan, Language.SQL, dialect, parameters = bindings)
                .shouldBeInstanceOf<UnparseResult.Success>()
        }

        fun text(
            sql: String,
            type: String,
            dialect: SqlDialect,
        ): String =
            unparse(sql, type, dialect)
                .output
                .replace(Regex("\\s+"), " ")
                // PostgreSQL gets the type at a check for an empty value, where one is declared.
                .replace(Regex("""CAST\(\? AS \w+\) IS NOT NULL"""), "? IS NOT NULL")
                // And it takes a number of any kind in a `CASE`, see ExactAmountBesideUntypedSpec.
                .replace("CAST(CAST(? AS VARCHAR) AS NUMERIC)", "?")

        fun sameAs(
            declared: String,
            sql: String,
            sentAs: String = "",
        ) = listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach { dialect ->
            withClue("$dialect: $sql") { text(sql, sentAs, dialect) shouldBe text(sql, declared, dialect) }
        }

        test("the three statements, word for word") {
            fun pg(sql: String) = text(sql, "", SqlDialect.POSTGRESQL)
            pg("SELECT id, qty + {p} AS r FROM item") shouldBe """SELECT "id", "qty" + ? AS "r" FROM "item""""
            pg("SELECT id, CAST((qty + {p}) AS FLOAT) AS r FROM item") shouldBe
                """SELECT "id", CAST("qty" + ? AS DOUBLE PRECISION) AS "r" FROM "item""""
            pg("SELECT id FROM item WHERE qty + {p} > 8") shouldBe
                """SELECT "id" FROM "item" WHERE "qty" + ? > 8"""
        }

        context("beside a number it adds") {
            listOf(
                "SELECT id, qty + {p} AS r FROM item",
                "SELECT id, CAST((qty + {p}) AS FLOAT) AS r FROM item",
                "SELECT id FROM item WHERE qty + {p} > 8",
                "SELECT id, CAST({p} + qty AS FLOAT) AS r FROM item",
                "SELECT id, CAST(qty + {p} + grp AS FLOAT) AS r FROM item",
                "SELECT id, (qty + {p}) * 2 AS r FROM item",
                "SELECT id, CAST(price + {p} AS FLOAT) AS r FROM item",
                "SELECT id, CAST(1 + {p} AS FLOAT) AS r FROM item",
                "SELECT id, qty + {p} + {q} AS r FROM item",
                "SELECT id, CAST(qty + {p} + name AS VARCHAR(20)) AS r FROM item",
                "SELECT grp, SUM(qty) AS s FROM item GROUP BY grp HAVING SUM(qty) + {p} > 8",
                // Another column that needs the second try, with a text in it.
                "SELECT id, name || {t} AS t, qty + {p} AS r FROM item",
                "SELECT id, {p} + 1 AS r, name || {t} AS t FROM item",
                "SELECT a.id FROM item AS a JOIN item AS b ON a.id + {p} = b.id WHERE a.name || {t} = 'x'",
                "SELECT id FROM item AS a WHERE EXISTS (SELECT 1 FROM item AS b WHERE (b.qty + {p}) * 2 > a.qty)",
                "SELECT id, name || {t} AS t FROM item ORDER BY qty + {p}",
                "WITH s AS (SELECT id, qty + {p} AS r FROM item) SELECT r + {q} AS u, r + 1 AS v FROM s",
            ).forEach { sql -> test(sql) { sameAs("int", sql) } }
        }

        context("through a call that hands the value on") {
            listOf(
                "SELECT id, COALESCE({p}, 0) + qty AS r FROM item",
                "SELECT id, CAST(COALESCE({p}, 0) + qty AS FLOAT) AS r FROM item",
                "SELECT id, NULLIF({p}, 0) + qty AS r FROM item",
                "SELECT id, CASE WHEN grp = 1 THEN {p} ELSE {q} END + qty AS r FROM item",
                "SELECT id, CAST(COALESCE(qty, {p}) + 1 AS FLOAT) AS r FROM item",
                "SELECT id, COALESCE({p}, 0) + {q} AS r FROM item",
                "SELECT id, IIF(grp = 1, {p}, 2) + qty AS r FROM item",
                "SELECT id, ISNULL({p}, 0) + qty AS r FROM item",
                "SELECT id, CHOOSE(grp, {p}, {q}) + qty AS r FROM item",
                "SELECT id, COALESCE(NULLIF({p}, 0), {q}) + qty AS r FROM item",
                "SELECT grp, MAX({p}) + SUM(qty) AS r FROM item GROUP BY grp",
                "SELECT grp, MAX(COALESCE({p}, 0)) + SUM(qty) AS r FROM item GROUP BY grp",
            ).forEach { sql -> test(sql) { sameAs("int", sql) } }
        }

        context("beside a date it adds days") {
            listOf(
                "SELECT id, ts + {p} AS r FROM item",
                "SELECT id, {p} + ts AS r FROM item",
                "SELECT id FROM item WHERE ts + {p} > ts",
                "SELECT id, COALESCE({p}, 1) + ts AS r FROM item",
            ).forEach { sql -> test(sql) { sameAs("int", sql) } }
        }

        context("beside a text it joins, as before") {
            listOf(
                "SELECT id, name + {p} AS r FROM item",
                "SELECT id, CAST({p} + name AS VARCHAR(20)) AS r FROM item",
                "SELECT id FROM item WHERE name + {p} = 'abx'",
                "SELECT id, 'no. ' + {p} + name AS r FROM item",
                "SELECT id, name + {p} + {q} AS r FROM item",
                "SELECT id, COALESCE({p}, name) + 'x' AS r FROM item",
                "SELECT s.r + 'x' AS r FROM (SELECT id, {p} AS r FROM item) AS s",
            ).forEach { sql -> test(sql) { sameAs("text", sql) } }
        }

        test("a parameter declared text joins beside a number, as the rule has it") {
            text("SELECT id, CAST(qty + {p} AS FLOAT) AS r FROM item", "text", SqlDialect.POSTGRESQL) shouldContain "||"
        }

        test("an author's own cast to text is a text") {
            val sql = "SELECT id, qty + CAST({p} AS VARCHAR) AS r, name || {t} AS t FROM item"
            text(sql, "", SqlDialect.POSTGRESQL) shouldContain """CAST("qty" AS VARCHAR) || """
        }

        context("where nothing tells it, a type is asked for") {
            listOf(
                "SELECT id, {p} + {q} AS r FROM item",
                "SELECT id, {p} + {p} AS r FROM item",
                "SELECT id, CAST({p} + {q} AS FLOAT) AS r FROM item",
                "SELECT id, {p} + {q} + qty AS r FROM item",
                "SELECT id, qty + ({p} + {q}) AS r FROM item",
                "SELECT id, MAX({p}) OVER () + {q} AS r FROM item",
                // The parameter is written somewhere else, so the plus cannot tell it a type.
                "SELECT s.r + 1 AS r FROM (SELECT id, {p} AS r FROM item) AS s",
                "WITH s AS (SELECT id, {p} AS r FROM item) SELECT r + 1 AS r FROM s",
                "SELECT id, (SELECT {p}) + qty AS r FROM item",
                "SELECT r + 1 AS r FROM (SELECT id FROM item UNION ALL SELECT {p} FROM item) AS s(r)",
            ).forEach { sql ->
                test(sql) {
                    val refused = parse(sql, "").shouldBeInstanceOf<ParseResult.Failure>()
                    refused.code shouldBe "validation_failed"
                    refused.message shouldContain "'{p}' was sent without a type"
                    refused.message shouldContain "Send a type with its value"
                }
            }
        }

        // A cast to the type of the column would make 2 of 2.5. The other column needs the typed retry.
        context("beside a number any other operator takes the value as it is") {
            listOf(
                "SELECT id, CAST(qty * {p} AS FLOAT) AS r FROM item",
                "SELECT id, name || {t} AS t, qty * {p} AS r FROM item",
                "SELECT id, name || {t} AS t, {p} * 2 AS r FROM item",
                "SELECT id, name || {t} AS t, qty + {p} * 2 AS r FROM item",
                "SELECT id, name || {t} AS t, qty / {p} AS r FROM item",
                "SELECT id, name || {t} AS t, {p} / qty AS r FROM item",
                "SELECT id, name || {t} AS t, qty * COALESCE({p}, 1) AS r FROM item",
                "SELECT id, name || {t} AS t FROM item WHERE qty < {p}",
                "SELECT id, name || {t} AS t FROM item WHERE qty <= {p}",
                "SELECT id, name || {t} AS t FROM item WHERE qty > {p}",
                "SELECT id, name || {t} AS t FROM item WHERE {p} >= qty",
                "SELECT id, name || {t} AS t FROM item WHERE qty = {p}",
                "SELECT id, name || {t} AS t FROM item WHERE qty <> {p}",
                "SELECT id, name || {t} AS t FROM item WHERE qty IS DISTINCT FROM {p}",
                "SELECT id, name || {t} AS t FROM item WHERE qty BETWEEN {p} AND 6",
                "SELECT id, name || {t} AS t FROM item WHERE qty NOT BETWEEN 1 AND {p}",
                "SELECT id, name || {t} AS t FROM item WHERE {p} BETWEEN qty AND grp",
                "SELECT id, name || {t} AS t FROM item WHERE qty IN ({p}, 3)",
                "SELECT id, name || {t} AS t FROM item WHERE qty NOT IN ({p}, {q})",
                "SELECT id, name || {t} AS t FROM item WHERE {p} IN (qty, grp)",
                "SELECT id, name || {t} AS t FROM item WHERE COALESCE({p}, 0) > qty",
                "SELECT id, name || {t} AS t FROM item WHERE qty > {p} * 2",
                "SELECT id, name || {t} AS t, CASE qty WHEN {p} THEN 1 ELSE 0 END AS r FROM item",
                "SELECT grp, MAX(name || {t}) AS t FROM item GROUP BY grp HAVING SUM(qty) > {p}",
                "SELECT id, name || {t} AS t FROM item WHERE {p} > (SELECT MAX(qty) FROM item)",
                "SELECT id, name || {t} AS t FROM item WHERE {p} IN (SELECT qty FROM item)",
                "SELECT id, {p} + (SELECT MAX(qty) FROM item) AS r FROM item",
            ).forEach { sql -> test(sql) { sameAs("int", sql) } }
            val price = "SELECT id, name || {t} AS t FROM item WHERE price > {p}"
            test(price) { sameAs("float", price) }
        }

        context("a comparison with a date keeps its text") {
            test("the cast to the column's type") {
                val sql = "SELECT id, name || {t} AS t FROM item WHERE ts > {p}"
                text(sql, "", SqlDialect.POSTGRESQL) shouldContain """"ts" > CAST(? AS TIMESTAMP"""
            }
        }

        // An inner query selects a text. Calcite casts that to the type of the column, so 2.5 beside a whole number was 2.
        context("a parameter of an inner query keeps its decimals in a comparison") {
            val amount = "CAST(i.price AS DECIMAL(12, 2))"
            val wide = "DECIMAL(38, 19)"
            val double = "DOUBLE PRECISION"
            listOf(
                "i.qty < a.lim" to wide,
                "i.qty = a.lim" to wide,
                "i.qty BETWEEN 1 AND a.lim" to wide,
                "a.lim BETWEEN 0 AND $amount" to wide,
                "a.lim BETWEEN i.qty AND 9.5" to wide,
                // 19 digits before the point, where Calcite's own cast to DECIMAL(38, 0) took more and no decimals.
                "a.lim BETWEEN 0 AND CAST(i.qty AS DECIMAL(38, 0))" to wide,
                "i.qty IN (1.5, a.lim)" to wide,
                "a.lim IN (SELECT qty FROM item)" to wide,
                "COALESCE(a.lim, 0) > i.qty" to wide,
                "$amount < a.lim" to wide,
                "$amount * a.lim > 3" to wide,
                "$amount / a.lim > 1" to wide,
                "i.price < a.lim" to double,
                "a.lim IS NULL OR i.price < a.lim" to double,
                "i.price * a.lim > 3" to double,
                "i.price / a.lim > 1" to double,
                "i.qty IN (i.price, a.lim)" to double,
            ).forEach { (condition, type) ->
                test(condition) {
                    val sql = "WITH a AS (SELECT {p} AS lim) SELECT i.id FROM item AS i, a WHERE $condition"
                    val casts =
                        Regex("""CAST\("\w+"\."lim" AS ([A-Z ]+(\(\d+, \d+\))?)\)""")
                            .findAll(text(sql, "", SqlDialect.POSTGRESQL))
                            .map { it.groupValues[1] }
                            .toSet()
                    casts shouldBe setOf(type)
                }
            }
            test("a sub-query beside a whole number") {
                text("SELECT id FROM item WHERE qty < (SELECT {p})", "", SqlDialect.POSTGRESQL) shouldContain
                    "AS DECIMAL(38, 19))"
            }
            test("a sub-query, a join and a HAVING beside a float") {
                listOf(
                    "SELECT id FROM item WHERE price < (SELECT {p})",
                    "SELECT i.id FROM item AS i LEFT JOIN (SELECT {p} AS lim) AS a ON i.price < a.lim",
                    "SELECT grp FROM item GROUP BY grp HAVING SUM(price) > (SELECT {p})",
                    "SELECT id FROM item WHERE price IN (SELECT {p})",
                ).forEach { withClue(it) { text(it, "", SqlDialect.POSTGRESQL) shouldContain "AS DOUBLE PRECISION)" } }
            }
        }

        // 7 / 2 is 3 and 7 / 2.0 is 3.5, so no cast is right for both.
        context("a parameter of an inner query is refused where a whole number is multiplied or divided") {
            listOf(
                "SELECT s.r * 2 AS r FROM (SELECT id, {p} AS r FROM item) AS s",
                "SELECT s.id / s.r AS r FROM (SELECT id, {p} AS r FROM item) AS s",
                "SELECT qty * (SELECT {p}) AS r FROM item",
                "SELECT id FROM item WHERE qty IN (SELECT {p})",
            ).forEach { sql ->
                test(sql) {
                    val refused = parse(sql, "").shouldBeInstanceOf<ParseResult.Failure>()
                    refused.message shouldContain "'{p}' was sent without a type"
                    refused.message shouldContain "An inner query selects it"
                }
            }
        }

        // Two columns at once: each place is compared with the one at the same place on the other side.
        context("in a comparison of pairs each place takes the value as it is") {
            listOf(
                "(qty, grp) = ({p}, {q})",
                "({p}, {q}) = (qty, grp)",
                "(qty, grp) <> ({p}, {q})",
                "ROW(qty, grp) = ROW({p}, {q})",
                "({p}, {q}) IN (SELECT qty, grp FROM item)",
                "(qty, grp) IN (({p}, {q}))",
                "(qty, grp) IN (({p}, {q}), (1, 9))",
                "(qty, grp) NOT IN (({p}, {q}), (1, 9))",
                "({p}, {q}) IN ((qty, grp), (grp, qty))",
            ).forEach { condition ->
                val sql = "SELECT id, name || {t} AS t FROM item WHERE $condition"
                test(condition) { sameAs("int", sql) }
            }
            // One place with two types makes Calcite cast all places, so the parameter must not lose its decimals by that.
            test("whatever stands at the other place, the parameter beside a whole number has no cast") {
                listOf(
                    "(qty, grp) = ({p}, 5)",
                    "(qty, price) = ({p}, 5)",
                    "(qty, name) = ({p}, 5)",
                    "(qty, grp) = ({p}, '5')",
                ).forEach { condition ->
                    withClue(condition) {
                        val sql = "SELECT id, name || {t} AS t FROM item WHERE $condition"
                        text(sql, "", SqlDialect.POSTGRESQL) shouldContain """"qty" = ? AND"""
                    }
                }
            }
            test("a COALESCE of the parameter in a pair has no cast either") {
                val sql = "SELECT id, name || {t} AS t FROM item WHERE (qty, grp) = (COALESCE({p}, 0), {q})"
                text(sql, "", SqlDialect.POSTGRESQL) shouldNotContain "CAST("
            }
            test("a date keeps its cast beside a number without one") {
                val sql = "SELECT id, name || {t} AS t FROM item WHERE (qty, ts) = ({p}, {q})"
                text(sql, "", SqlDialect.POSTGRESQL).let {
                    it shouldContain """"qty" = ? AND"""
                    it shouldContain """"ts" = CAST(? AS TIMESTAMP"""
                }
            }
            test("a text beside a number keeps its cast, and the number has none") {
                val sql = "SELECT id, name || {t} AS t FROM item WHERE (qty, name) = ({p}, {q})"
                text(sql, "", SqlDialect.POSTGRESQL) shouldContain """"qty" = ? AND"""
            }
            test("a parameter of an inner query keeps its decimals") {
                val sql =
                    "WITH a AS (SELECT {p} AS lim) SELECT i.id FROM item AS i, a WHERE (i.qty, i.grp) = (a.lim, 5)"
                text(sql, "", SqlDialect.POSTGRESQL) shouldContain """"lim" AS DECIMAL(38, 19))"""
            }
            test("an inner query that selects a pair beside whole numbers is refused") {
                parse("SELECT id FROM item WHERE (qty, grp) IN (SELECT {p}, {q})", "")
                    .shouldBeInstanceOf<ParseResult.Failure>()
                    .message shouldContain "An inner query selects it"
            }
        }

        // Calcite takes these in the first try, before a parameter has a type, so a declared type did not help either.
        val alone =
            listOf(
                "SELECT id FROM item WHERE (qty, grp) = ({p}, 5)",
                "SELECT id FROM item WHERE (grp, qty) = (5, {p})",
                "SELECT id FROM item WHERE (qty, name) = ({p}, 'cd')",
                "SELECT id FROM item WHERE (qty, grp, id) = ({p}, 5, 3)",
                "SELECT id FROM item WHERE id > 0 AND (qty, grp) = ({p}, 5)",
                "SELECT id FROM item WHERE CASE WHEN (qty, grp) = ({p}, 5) THEN 1 ELSE 0 END = 1",
                "SELECT MIN(id) AS id FROM item GROUP BY qty, grp HAVING (qty, grp) = ({p}, 5)",
                "SELECT i.id FROM item i WHERE EXISTS (SELECT 1 FROM item j WHERE j.id = i.id AND (j.qty, j.grp) = ({p}, 5))",
                "SELECT i.id FROM item i JOIN item j ON i.id = j.id AND (i.qty, i.grp) = ({p}, 5)",
            )

        context("a pair beside one known value, with nothing else in the question that asks for a type") {
            alone.forEach { sql ->
                test(sql) {
                    listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach { dialect ->
                        text(sql, "", dialect) shouldContain Regex("""["\]]?qty["\]]? = \?""")
                        listOf("", "float").forEach {
                            text(sql, it, dialect) shouldNotContain Regex("""CAST\(\? AS (BIGINT|INTEGER|INT)\)""")
                        }
                    }
                }
            }
        }

        context("such a pair is the same as its single comparisons, also for a text and a number sent as one") {
            mapOf(
                "(name, qty) = ({p}, 2)" to "name = {p} AND qty = 2",
                "(qty, grp) = ({p}, 5)" to "qty = {p} AND grp = 5",
            ).forEach { (pair, single) ->
                listOf("", "text").forEach { type ->
                    test("$pair, sent as '$type'") {
                        listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach {
                            text("SELECT id FROM item WHERE $pair", type, it) shouldBe
                                text("SELECT id FROM item WHERE $single", type, it)
                        }
                    }
                }
            }
        }

        test("a comparison of pairs without a parameter keeps its text") {
            listOf(
                "(qty, grp) = (2, 5)",
                "(qty, grp) IN ((2, 5), (7, 1))",
                "(qty, grp) NOT IN ((2, 5), (7, 1))",
            ).forEach {
                sameAs("int", "SELECT id, name || {t} AS t FROM item WHERE $it")
            }
        }

        context("a long list of pairs") {
            fun list(
                size: Int,
                first: String,
            ) = (2..size).joinToString(prefix = "($first, 5), ") { "($it, 5)" }
            listOf("2.5", "{p}").forEach { first ->
                listOf(1000, 3000).forEach { size ->
                    test("$size pairs, the first with $first, have a text") {
                        val sql = "SELECT id, name || {t} AS t FROM item WHERE (qty, grp) IN (${list(size, first)})"
                        listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB).forEach {
                            unparse(sql, "", it).output shouldContain "$size"
                        }
                    }
                }
            }
        }

        context("a parameter in VALUES is one of an inner query") {
            listOf(
                "qty IN (VALUES ({p}))",
                "(qty, grp) IN (VALUES ({p}, {q}))",
                "(qty, grp) IN (VALUES (7, 1), ({p}, 5))",
            ).forEach {
                test("$it is refused beside a whole number") {
                    parse("SELECT id FROM item WHERE $it", "")
                        .shouldBeInstanceOf<ParseResult.Failure>()
                        .message shouldContain "Parameter '{p}' was sent without a type"
                }
            }
            test("a join keeps its decimals") {
                val sql = "SELECT i.id FROM item AS i JOIN (VALUES ({p})) AS v (x) ON i.qty < v.x"
                text(sql, "", SqlDialect.POSTGRESQL) shouldContain "DECIMAL(38, 19)"
            }
        }

        // Nothing tells the type, but these two take numbers only. PostgreSQL is right with these decimals, also for
        // 0.1 * 3 beside a 0.30, which two floats would miss. On DuckDB most products end with an error.
        context("a product and a quotient of two parameters keep their decimals") {
            listOf("*", "/").forEach { operator ->
                test("{p} $operator {q}") {
                    val sql = "SELECT id, name || {t} AS t, {p} $operator {q} AS r FROM item"
                    text(sql, "", SqlDialect.POSTGRESQL) shouldContain
                        "CAST(? AS DECIMAL(38, 19)) $operator CAST(? AS DECIMAL(38, 19))"
                }
            }
        }

        test("an order between pairs is refused, as with declared types") {
            listOf("", "int").forEach { type ->
                parse("SELECT id FROM item WHERE (qty, grp) < ({p}, {q})", type)
                    .shouldBeInstanceOf<ParseResult.Failure>()
            }
        }

        context("the values of a COALESCE and of a CASE tell the type to each other") {
            mapOf(
                "COALESCE(qty, {p})" to "int",
                "COALESCE({p}, qty)" to "int",
                "CASE WHEN id > 1 THEN price ELSE {p} END" to "float",
                "ISNULL(qty, {p})" to "int",
                "COALESCE(name, {p})" to "text",
                "COALESCE({p}, {q})" to "text",
            ).forEach { (value, type) ->
                test("$value, beside $type") { sameAs(type, "SELECT id, name || {t} AS t, $value AS r FROM item") }
            }
        }

        context("a type that the translator does not know") {
            val texts = listOf("nvarchar", "NCHAR", "ntext", "clob", "character varying", "nvarchar(50)", "varchar(20)")
            texts.forEach { type ->
                test("$type is a text and joins") {
                    text("SELECT CAST(qty + {p} AS VARCHAR) AS r FROM item", type, SqlDialect.POSTGRESQL) shouldContain
                        "||"
                    parse("SELECT {p} + {p} AS r FROM item", type).shouldBeInstanceOf<ParseResult.Success>()
                }
            }
            test("any other one says nothing, and the message names it") {
                sameAs("int", "SELECT id, CAST(qty + {p} AS FLOAT) AS r FROM item", "smallint")
                parse("SELECT {p} + {p} AS r FROM item", "smallint")
                    .shouldBeInstanceOf<ParseResult.Failure>()
                    .message shouldContain "'{p}' was sent with the unknown type 'smallint'"
                parse("SELECT {p} + {p} AS r FROM item", "decimal(12, 2)")
                    .shouldBeInstanceOf<ParseResult.Failure>()
                    .message shouldContain "'{p}' was sent with the unknown type 'decimal(12, 2)'"
            }
        }

        // The other operators that mean two things: none of them takes the parameter for a text beside something else.
        test("a date minus a parameter without a type is refused, with no wrong rows") {
            parse("SELECT id, ts - {p} AS r FROM item", "").shouldBeInstanceOf<ParseResult.Failure>()
        }

        // `=` is left out: a declared text is compared without regard to case, one without a type is not.
        context("a comparison with a text is one of texts") {
            listOf("<", ">", "LIKE").forEach { operator ->
                val sql = "SELECT id FROM item WHERE name $operator {p} AND name || {q} <> 'x'"
                test(sql) { sameAs("text", sql) }
            }
        }

        test("the rows on PostgreSQL").config(enabled = System.getenv("TTRP_CONFORM_PG") == "1") {
            val at = requireNotNull(System.getenv("TTR_CONN_ERP_PG")?.let(::URI)) { "TTR_CONN_ERP_PG is missing" }
            val (user, password) = at.userInfo.split(":", limit = 2)
            DriverManager.getConnection("jdbc:postgresql://${at.host}:${at.port}${at.path}", user, password).use { c ->
                c.createStatement().use { s ->
                    s.execute(
                        "CREATE TEMP TABLE item " +
                            "(id int, grp int, qty int, price float8, name text, ts timestamp, amt numeric(12, 2))",
                    )
                    s.execute(
                        "INSERT INTO item VALUES (1, 9, 1, 1.5, 'ab', null, 0.30), (2, 1, 7, 2.5, 'zz', null, 4.35), " +
                            "(3, 5, 2, 9.5, 'cd', null, 0.29)",
                    )
                }

                fun rows(
                    sql: String,
                    value: Any,
                    q: Any = value,
                    type: String = "",
                ): List<String> {
                    val question = unparse(sql, type, SqlDialect.POSTGRESQL)
                    return c.prepareStatement(question.output).use { s ->
                        question.parameters.forEachIndexed { at, it ->
                            val sent = mapOf("t" to "x", "q" to q)[it.name] ?: value
                            s.setObject(at + 1, sent)
                        }
                        s.executeQuery().use { r ->
                            buildList {
                                while (r.next()) {
                                    add(BigDecimal(r.getObject(1).toString()).stripTrailingZeros().toPlainString())
                                }
                            }
                        }
                    }
                }

                rows("SELECT qty + {p} AS r FROM item ORDER BY id", 5) shouldBe listOf("6", "12", "7")
                rows("SELECT CAST((qty + {p}) AS FLOAT) AS r FROM item ORDER BY id", 5) shouldBe listOf("6", "12", "7")
                rows("SELECT id FROM item WHERE qty + {p} > 8 ORDER BY id", 5) shouldBe listOf("2")
                rows("SELECT CAST(qty + {p} AS FLOAT) AS r FROM item ORDER BY id", 2.5) shouldBe
                    listOf("3.5", "9.5", "4.5")
                rows("SELECT CAST(COALESCE({p}, 0) + qty AS FLOAT) AS r FROM item ORDER BY id", 5) shouldBe
                    listOf("6", "12", "7")

                rows("SELECT CAST(qty * {p} AS FLOAT) AS r FROM item ORDER BY id", 2.5) shouldBe
                    listOf("2.5", "17.5", "5")
                rows("SELECT CAST(qty / {p} AS FLOAT) AS r FROM item ORDER BY id", 2.5) shouldBe
                    listOf("0.4", "2.8", "0.8")

                // 0.1 * 3 is a little more than 0.3 in floats.
                rows("SELECT id FROM item WHERE amt = {p} * {q} ORDER BY id", 0.1, 3) shouldBe listOf("1")
                rows("SELECT id FROM item WHERE amt < {p} * {q} ORDER BY id", 0.1, 3) shouldBe listOf("3")
                rows("SELECT {p} * {q} AS r FROM item", 12345678901.5, 2) shouldBe List(3) { "24691357803" }
                rows("SELECT {p} / {q} AS r FROM item", 7, 2) shouldBe List(3) { "3.5" }

                fun where(condition: String) =
                    rows("SELECT id FROM item WHERE $condition AND name || {t} <> 'x' ORDER BY id", 2.5)
                where("qty < {p}") shouldBe listOf("1", "3")
                where("qty <= {p}") shouldBe listOf("1", "3")
                where("qty > {p}") shouldBe listOf("2")
                where("qty >= {p}") shouldBe listOf("2")
                where("qty = {p}") shouldBe emptyList()
                where("qty <> {p}") shouldBe listOf("1", "2", "3")
                where("qty BETWEEN {p} AND 6") shouldBe emptyList()
                where("qty IN ({p}, 7)") shouldBe listOf("2")
                where("COALESCE({p}, 0) > qty") shouldBe listOf("1", "3")
                where("(qty, grp) = ({p}, 5)") shouldBe emptyList()
                where("({p}, 5) IN (SELECT qty, grp FROM item)") shouldBe emptyList()
                alone.forEach { sql ->
                    listOf("", "float").forEach { type ->
                        withClue("'$type': $sql") {
                            rows(sql, 2.5, type = type) shouldBe emptyList()
                            rows(sql, 2, type = type) shouldBe listOf("3")
                        }
                    }
                }
                // A text with its type is compared without regard to case, and one without a type with it.
                mapOf("" to emptyList(), "text" to listOf("3")).forEach { (type, found) ->
                    rows("SELECT id FROM item WHERE (name, qty) = ({p}, 2)", "CD", type = type) shouldBe found
                    rows("SELECT id FROM item WHERE (name, qty) = ({p}, 2)", "cd", type = type) shouldBe listOf("3")
                    shouldThrow<SQLException> {
                        rows("SELECT id FROM item WHERE (qty, grp) = ({p}, 5)", "2", type = type)
                    }.message shouldContain "operator does not exist"
                }
                where("(qty, grp) IN (({p}, 5))") shouldBe emptyList()
                where("(qty, grp) NOT IN (({p}, 5))") shouldBe listOf("1", "2", "3")
                where("(qty, grp) IN ((7, 1), ({p}, 5))") shouldBe listOf("2")
                rows("SELECT COALESCE(qty, {p}) AS r, name || {t} AS t FROM item ORDER BY id", 2.5) shouldBe
                    listOf("1", "7", "2")
                // Where the parameter is the value, it keeps its decimals beside whole numbers, also outside the CASE.
                val chosen = "CASE WHEN qty > 1 THEN qty ELSE {p} END"
                rows("SELECT $chosen AS r FROM item ORDER BY id", 2.5) shouldBe listOf("2.5", "7", "2")
                rows("SELECT COALESCE(NULLIF(qty, 7), {p}) AS r FROM item ORDER BY id", 2.5) shouldBe
                    listOf("1", "2.5", "2")
                rows("SELECT SUM($chosen) AS r FROM item", 2.5) shouldBe listOf("11.5")
                where("$chosen = CAST(2 AS BIGINT)") shouldBe listOf("3")
            }
        }
    })
