// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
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
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam
import org.tatrman.translator.tf.TfParam
import org.tatrman.translator.tf.dummyBindings

/**
 * SB-ttr-core-P1 · S1.2 (SB-C4, C5, C7, C8) — a table's physical schema in the SQL. A `db.dbo.<table>`
 * whose model table carries a `physicalSchema` is written `[<physicalSchema>].[<table>]` for SQL Server;
 * an unbound table keeps `[dbo].[<table>]`. PostgreSQL writes a bound table with its schema too and an unbound
 * one by its bare name; DuckDB drops the namespace, bound or not. Driven through the orchestrator
 * (`parseToRelNode` → `unparseFromRelNode`), the path translate serves. What is written: [PhysicalSchemaWriteSpec].
 */
class PhysicalSchemaSpec :
    StringSpec({
        fun table(
            name: String,
            physicalSchema: String?,
            vararg columns: Pair<String, SurfaceType>,
        ) = ModelTable(
            qname =
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName(name)
                    .build(),
            columns = columns.map { (n, t) -> ModelColumn(n, t, nullable = true) },
            physicalSchema = physicalSchema,
        )

        fun item(physicalSchema: String?) =
            table(
                "ITEM",
                physicalSchema,
                "ID" to SurfaceType.INT,
                "NAME" to SurfaceType.TEXT,
                "WAREHOUSE_ID" to SurfaceType.INT,
            )

        fun warehouse(physicalSchema: String?) =
            table("WAREHOUSE", physicalSchema, "ID" to SurfaceType.INT, "NAME" to SurfaceType.TEXT)

        fun unparse(
            tables: List<ModelTable>,
            sql: String,
            dialect: SqlDialect,
            params: List<TfParam> = emptyList(),
        ): UnparseResult.Success {
            val translator = Translator(InMemoryModelHandle(tables))
            val parsed =
                translator.parseToRelNode(
                    sql,
                    Language.SQL,
                    parameters = params.map { SqlParam(it.name, it.type, null) },
                )
            parsed.shouldBeInstanceOf<ParseResult.Success>()
            val u = translator.unparseFromRelNode(parsed.plan, Language.SQL, dialect, true, dummyBindings(params))
            u.shouldBeInstanceOf<UnparseResult.Success>()
            return u.copy(output = u.output.replace(Regex("""\s+"""), " ").trim())
        }

        val select = "SELECT i.ID, i.NAME FROM ITEM i WHERE i.ID = 5"

        "(1) tsql: a table whose physicalSchema is Sales is written [Sales].[ITEM]" {
            unparse(listOf(item("Sales")), select, SqlDialect.MSSQL).output shouldBe
                "SELECT [ID], [NAME] FROM [Sales].[ITEM] WHERE [ID] = 5"
        }

        "(2) tsql: a table without a physicalSchema keeps [dbo].[ITEM]" {
            unparse(listOf(item(null)), select, SqlDialect.MSSQL).output shouldBe
                "SELECT [ID], [NAME] FROM [dbo].[ITEM] WHERE [ID] = 5"
        }

        "(3) Postgres: a bound table is written with its schema, an unbound one by its bare name" {
            unparse(listOf(item("Sales")), select, SqlDialect.POSTGRESQL).output shouldBe
                "SELECT \"ID\", \"NAME\" FROM \"Sales\".\"ITEM\" WHERE \"ID\" = 5"
            unparse(listOf(item(null)), select, SqlDialect.POSTGRESQL).output shouldBe
                "SELECT \"ID\", \"NAME\" FROM \"ITEM\" WHERE \"ID\" = 5"
        }

        "(3a) DuckDB drops the namespace, bound or not — byte-identical to the unbound table" {
            val bound = unparse(listOf(item("Sales")), select, SqlDialect.DUCKDB).output
            bound shouldBe unparse(listOf(item(null)), select, SqlDialect.DUCKDB).output
            bound shouldBe "SELECT \"ID\", \"NAME\" FROM \"ITEM\" WHERE \"ID\" = 5"
        }

        "(3b) MySQL/MariaDB keeps the namespace: the physical schema when bound, the handle when not (review-559 F3)" {
            unparse(listOf(item("Sales")), select, SqlDialect.MYSQL_MARIADB).output shouldBe
                "SELECT `ID`, `NAME` FROM `Sales`.`ITEM` WHERE `ID` = 5"
            unparse(listOf(item(null)), select, SqlDialect.MYSQL_MARIADB).output shouldBe
                "SELECT `ID`, `NAME` FROM `dbo`.`ITEM` WHERE `ID` = 5"
        }

        "(4) a join of two tables bound to two physical schemas writes each its own" {
            unparse(
                listOf(item("Sales"), warehouse("Stock")),
                "SELECT i.NAME, w.NAME FROM ITEM i JOIN WAREHOUSE w ON w.ID = i.WAREHOUSE_ID",
                SqlDialect.MSSQL,
            ).output shouldBe
                "SELECT [ITEM].[NAME], [WAREHOUSE].[NAME] AS [NAME0] FROM [Sales].[ITEM] " +
                "INNER JOIN [Stock].[WAREHOUSE] ON [ITEM].[WAREHOUSE_ID] = [WAREHOUSE].[ID]"
        }

        "(5) with parameters: the physical names, and the same parameter order as the unbound model" {
            val sql =
                "SELECT i.NAME FROM ITEM i JOIN WAREHOUSE w ON w.ID = i.WAREHOUSE_ID " +
                    "WHERE i.ID = {item} AND w.ID > {wh} AND i.WAREHOUSE_ID <> {item}"
            val params = listOf(TfParam("item", "int"), TfParam("wh", "int"))
            val bound = unparse(listOf(item("Sales"), warehouse("Stock")), sql, SqlDialect.MSSQL, params)
            val unbound = unparse(listOf(item(null), warehouse(null)), sql, SqlDialect.MSSQL, params)

            bound.output shouldBe
                unbound.output
                    .replace("[dbo].[ITEM]", "[Sales].[ITEM]")
                    .replace("[dbo].[WAREHOUSE]", "[Stock].[WAREHOUSE]")
            bound.output.contains("[dbo]") shouldBe false
            bound.parameters.map(ParameterBinding::getName) shouldBe listOf("item", "wh", "item")
            bound.parameters shouldBe unbound.parameters
        }

        "(6) an empty or blank physicalSchema is unbound — byte-identical to null (review-559 F1)" {
            for (blank in listOf("", "  ")) {
                unparse(listOf(item(blank)), select, SqlDialect.MSSQL).output shouldBe
                    "SELECT [ID], [NAME] FROM [dbo].[ITEM] WHERE [ID] = 5"
            }
            for (blank in listOf("", "  ")) {
                unparse(listOf(item(blank)), select, SqlDialect.POSTGRESQL).output shouldBe
                    "SELECT \"ID\", \"NAME\" FROM \"ITEM\" WHERE \"ID\" = 5"
            }
        }

        "(7) Postgres: a schema's name that needs quotes gets them" {
            unparse(listOf(item("Sales \"EU\"")), select, SqlDialect.POSTGRESQL).output shouldBe
                "SELECT \"ID\", \"NAME\" FROM \"Sales \"\"EU\"\"\".\"ITEM\" WHERE \"ID\" = 5"
        }

        "(8) Postgres: one statement with a bound and an unbound table" {
            unparse(
                listOf(item("Sales"), warehouse(null)),
                "SELECT i.NAME, w.NAME FROM ITEM i JOIN WAREHOUSE w ON w.ID = i.WAREHOUSE_ID",
                SqlDialect.POSTGRESQL,
            ).output shouldBe
                "SELECT \"ITEM\".\"NAME\", \"WAREHOUSE\".\"NAME\" AS \"NAME0\" FROM \"Sales\".\"ITEM\" " +
                "INNER JOIN \"WAREHOUSE\" ON \"ITEM\".\"WAREHOUSE_ID\" = \"WAREHOUSE\".\"ID\""
        }

        fun twoItems(
            a: String?,
            b: String?,
        ) = InMemoryModelHandle(
            listOf(PhysicalSchemaPlans.table("a", "ITEM", a), PhysicalSchemaPlans.table("b", "ITEM", b)),
        )

        fun ModelHandle.sql(
            text: String,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
        ) = PhysicalSchemaPlans.unparse(this, PhysicalSchemaPlans.read(this, text), dialect)

        val join = "SELECT x.NAME, y.NAME FROM db.a.ITEM x JOIN db.b.ITEM y ON x.ID = y.ID"
        val twoReads =
            listOf(
                join,
                "SELECT NAME FROM db.a.ITEM UNION ALL SELECT NAME FROM db.b.ITEM",
                "SELECT NAME FROM db.a.ITEM WHERE ID IN (SELECT ID FROM db.b.ITEM)",
                "SELECT x.NAME FROM db.a.ITEM x WHERE EXISTS (SELECT 1 FROM db.b.ITEM y WHERE y.ID = x.ID)",
                "SELECT x.NAME, (SELECT MAX(y.NAME) FROM db.b.ITEM y WHERE y.ID = x.ID) AS n FROM db.a.ITEM x",
            )

        "(9) Postgres: two tables of one name in two schemas join, the second under a name of its own" {
            for ((a, b) in listOf("Sales" to "Stock", "Sales" to null, null to "Stock")) {
                val left = a?.let { "\"$it\"." }.orEmpty()
                val right = b?.let { "\"$it\"." }.orEmpty()
                twoItems(a, b).sql(join).shouldBeInstanceOf<UnparseResult.Success>().output shouldBe
                    "SELECT \"ITEM\".\"NAME\", \"ITEM0\".\"NAME\" AS \"NAME0\" FROM $left\"ITEM\" " +
                    "INNER JOIN $right\"ITEM\" AS \"ITEM0\" ON \"ITEM\".\"ID\" = \"ITEM0\".\"ID\""
            }
        }

        "(10) Postgres: every read of two such tables names both schemas" {
            for (text in twoReads) {
                val output = twoItems("Sales", "Stock").sql(text).shouldBeInstanceOf<UnparseResult.Success>().output
                withClue("$text\n$output") {
                    output shouldContain "FROM \"Sales\".\"ITEM\""
                    output shouldContain " \"Stock\".\"ITEM\""
                    Regex("(FROM|JOIN) \"ITEM\"").containsMatchIn(output) shouldBe false
                }
            }
        }

        "(11) Postgres: two tables that would still be written alike are refused, and the message names the spelling" {
            val alike =
                mapOf(
                    null to "unqualified table \"ITEM\"",
                    "  " to "unqualified table \"ITEM\"",
                    "Sales" to "table \"Sales\".\"ITEM\"",
                )
            for ((schema, written) in alike) {
                for (text in twoReads) {
                    withClue("schema=$schema: $text") {
                        val refusal =
                            twoItems(schema, schema).sql(text).shouldBeInstanceOf<UnparseResult.Failure>()
                        refusal.code shouldBe "sql_unparse_failed"
                        refusal.message shouldContain "a.ITEM"
                        refusal.message shouldContain "b.ITEM"
                        refusal.message shouldContain written
                    }
                }
            }
        }

        "(12) Postgres: one table under two handles is one table, written with its schema both times" {
            val model = PhysicalSchemaPlans.underASecondHandle("b", PhysicalSchemaPlans.table("a", "ITEM", "Sales"))
            model.sql(join).shouldBeInstanceOf<UnparseResult.Success>().output shouldBe
                "SELECT \"ITEM\".\"NAME\", \"ITEM0\".\"NAME\" AS \"NAME0\" FROM \"Sales\".\"ITEM\" " +
                "INNER JOIN \"Sales\".\"ITEM\" AS \"ITEM0\" ON \"ITEM\".\"ID\" = \"ITEM0\".\"ID\""
        }

        "(13) DuckDB: two tables of one name read as before, bound or not" {
            for (text in twoReads) {
                twoItems("Sales", "Stock").sql(text, SqlDialect.DUCKDB) shouldBe
                    twoItems(null, null).sql(text, SqlDialect.DUCKDB)
            }
        }
    })
