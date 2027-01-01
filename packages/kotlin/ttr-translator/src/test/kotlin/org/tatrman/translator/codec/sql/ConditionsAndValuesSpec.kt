// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.calcite.sql.parser.SqlParser
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.dialects.Dialects
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam

/** SQL Server takes a condition only where a condition belongs, and a value only where a value belongs. */
class ConditionsAndValuesSpec :
    StringSpec({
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
                    ModelColumn("grp", SurfaceType.INT, nullable = false),
                    ModelColumn("qty", SurfaceType.INT, nullable = true),
                    ModelColumn("ok", SurfaceType.BOOL, nullable = true),
                ),
                listOf("id"),
                null,
            )
        val translator = Translator(InMemoryModelHandle(listOf(item)))

        fun text(
            sql: String,
            dialect: SqlDialect = SqlDialect.MSSQL,
        ): String {
            val params = listOf("p" to "int", "b" to "bool").filter { "{${it.first}}" in sql }
            val parsed =
                translator.parseToRelNode(
                    sql,
                    Language.SQL,
                    parameters = params.map { SqlParam(it.first, it.second, null) },
                )
            val plan = withClue(sql) { parsed.shouldBeInstanceOf<ParseResult.Success>() }.plan
            val bindings =
                params.map {
                    ParameterBinding
                        .newBuilder()
                        .setName(it.first)
                        .setType(it.second)
                        .build()
                }
            val unparsed = translator.unparseFromRelNode(plan, Language.SQL, dialect, parameters = bindings)
            return withClue(
                sql,
            ) { unparsed.shouldBeInstanceOf<UnparseResult.Success>() }.output.replace(Regex("\\s+"), " ")
        }

        fun where(condition: String) = text("SELECT id FROM item WHERE $condition").substringAfter(" WHERE ")

        fun selected(expression: String) =
            text("SELECT $expression AS r FROM item").removePrefix("SELECT ").substringBefore(" AS [r]")

        /** A condition that can be unknown, as a number: 1, 0 or NULL. */
        fun number(condition: String) = "CASE WHEN $condition THEN 1 WHEN NOT $condition THEN 0 ELSE NULL END"

        fun bit(condition: String) = "CAST(${number(condition)} AS BIT)"

        for ((condition, expected) in listOf(
            // A CASE with conditions in its branches.
            "COALESCE(grp = {p}, FALSE)" to
                "CASE WHEN ? IS NOT NULL THEN ${number("[grp] = ?")} ELSE 0 END = 1",
            "CASE WHEN {p} IS NULL THEN TRUE ELSE grp = {p} END" to
                "CASE WHEN ? IS NULL THEN 1 ELSE ${number("[grp] = ?")} END = 1",
            "COALESCE(CAST(qty AS FLOAT) > 2, FALSE)" to
                "CASE WHEN CAST([qty] AS FLOAT) IS NOT NULL THEN ${number(
                    "CAST([qty] AS FLOAT) > 2.0E0",
                )} ELSE 0 END = 1",
            "NOT COALESCE(grp = {p}, FALSE)" to
                "CASE WHEN ? IS NOT NULL THEN CASE WHEN NOT [grp] = ? THEN 1 WHEN [grp] = ? THEN 0 ELSE NULL END " +
                "ELSE 1 END = 1",
            "ok = COALESCE({b}, ok)" to
                "CASE WHEN ? IS NOT NULL THEN ${number("[ok] = CAST(CAST(? AS BIT) AS BIT)")} " +
                "ELSE CASE WHEN [ok] IS NOT NULL THEN 1 ELSE 0 END END = 1",
            // A yes/no column or parameter is a value.
            "ok" to "[ok] = 1",
            "NOT ok OR qty > 1" to "NOT [ok] = 1 OR [qty] > 1",
            "COALESCE({b}, TRUE)" to "CASE WHEN ? IS NOT NULL THEN CAST(? AS BIT) ELSE 1 END = 1",
            // A CASE that is compared is not taken apart: a branch that is always met would be the condition (1 = 1).
            "CASE WHEN qty IS NULL THEN 4.7 ELSE CAST(qty AS FLOAT) END < 4.8" to
                "CASE WHEN [qty] IS NULL THEN 4.7E0 ELSE CAST(CAST([qty] AS FLOAT) AS FLOAT) END < 4.8E0",
            // A condition compared with a value.
            "(qty > 1) = ok" to "${bit("[qty] > 1")} = [ok]",
            // A condition where a condition belongs stays as it is.
            "{p} IS NULL OR grp = {p}" to "? IS NULL OR [grp] = ?",
            "qty + 1 BETWEEN 1 AND 3 AND NOT qty IN (1, 2)" to "[qty] + 1 BETWEEN 1 AND 3 AND [qty] NOT IN (1, 2)",
        )) {
            "WHERE $condition" { where(condition) shouldBe expected }
        }

        for ((expression, expected) in listOf(
            "COALESCE(grp = {p}, FALSE)" to
                "CAST(CASE WHEN ? IS NOT NULL THEN ${number("[grp] = ?")} ELSE 0 END AS BIT)",
            "CASE WHEN COALESCE(grp = {p}, FALSE) THEN 1 ELSE 0 END" to
                "CASE WHEN CASE WHEN ? IS NOT NULL THEN ${number("[grp] = ?")} ELSE 0 END = 1 THEN 1 ELSE 0 END",
            "qty > 1" to bit("[qty] > 1"),
            "qty IS NULL" to "CAST(CASE WHEN [qty] IS NULL THEN 1 ELSE 0 END AS BIT)",
            "TRUE" to "CAST(1 AS BIT)",
            "ok" to "[ok]",
            // As a text it is `true` elsewhere, and a BIT is `1`: refused is better than another answer.
            "CAST(qty > 1 AS VARCHAR)" to "CAST([qty] > 1 AS VARCHAR(MAX))",
            // IIF takes a condition; of any other function that is not known.
            "IIF(qty > 1, 2, 3)" to "IIF([qty] > 1, 2, 3)",
            "IIF(ok, 2, 3)" to "IIF([ok] = 1, 2, 3)",
            "COUNT(qty > 1)" to "COUNT(${bit("[qty] > 1")})",
        )) {
            "SELECT $expression" { selected(expression) shouldBe expected }
        }

        for ((test, expected) in listOf(
            "IS TRUE" to "CASE WHEN [a] > 5 THEN 1 ELSE 0 END = 1",
            "IS NOT TRUE" to "CASE WHEN [a] > 5 THEN 0 ELSE 1 END = 1",
            "IS FALSE" to "CASE WHEN NOT [a] > 5 THEN 1 ELSE 0 END = 1",
            "IS NOT FALSE" to "CASE WHEN NOT [a] > 5 THEN 0 ELSE 1 END = 1",
        )) {
            "$test, which the optimizer writes and SQL Server does not know" {
                val statement = SqlParser.create("SELECT a FROM t WHERE (a > 5) $test").parseStmt()
                val sql = ConditionsAndValues.apply(statement).toSqlString { it.withDialect(Dialects.MSSQL) }.sql
                sql.replace(Regex("\\s+"), " ").substringAfter(" WHERE ").lowercase() shouldBe expected.lowercase()
            }
        }

        "the condition of a join, HAVING, GROUP BY and ORDER BY" {
            text("SELECT a.id FROM item AS a LEFT JOIN item AS b ON a.id = b.grp AND COALESCE(b.qty = 1, FALSE)")
                .substringAfter(" ON ") shouldBe
                "[item].[id] = [item0].[grp] AND " +
                "CASE WHEN [item0].[qty] IS NOT NULL THEN ${number("[item0].[qty] = 1")} ELSE 0 END = 1"
            text("SELECT grp FROM item GROUP BY grp HAVING COALESCE(MAX(qty) = 1, TRUE)")
                .substringAfter(" HAVING ") shouldBe
                "CASE WHEN MAX([qty]) IS NOT NULL THEN ${number("MAX([qty]) = 1")} ELSE 1 END = 1"
            val asked = bit("[qty] > 1")
            text("SELECT qty > 1 AS r, COUNT(*) AS n FROM item GROUP BY qty > 1") shouldBe
                "SELECT $asked AS [r], COUNT(*) AS [n] FROM [dbo].[item] GROUP BY $asked"
            text("SELECT id FROM item ORDER BY qty > 1, id").substringAfter(" ORDER BY ") shouldBe "$asked, [id]"
        }

        "PostgreSQL has a boolean value, and its text stays" {
            val sql = "SELECT id, qty > 1 AS r FROM item WHERE ok AND COALESCE(qty = 1, FALSE)"
            text(sql, SqlDialect.POSTGRESQL) shouldBe
                "SELECT \"id\", \"qty\" > 1 AS \"r\" FROM \"item\" WHERE \"ok\" AND " +
                "CASE WHEN \"qty\" IS NOT NULL THEN CAST(\"qty\" = 1 AS BOOLEAN) ELSE FALSE END"
        }
    })
