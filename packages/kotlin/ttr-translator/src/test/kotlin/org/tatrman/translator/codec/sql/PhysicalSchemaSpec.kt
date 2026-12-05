// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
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
import org.tatrman.translator.tf.TfParam
import org.tatrman.translator.tf.dummyBindings

/**
 * SB-ttr-core-P1 · S1.2 (SB-C4, C5, C7, C8) — a table's physical schema in the SQL. A `db.dbo.<table>`
 * whose model table carries a `physicalSchema` is written `[<physicalSchema>].[<table>]` for SQL Server;
 * an unbound table keeps `[dbo].[<table>]`; Postgres and DuckDB drop the namespace, bound or not. Driven
 * through the orchestrator (`parseToRelNode` → `unparseFromRelNode`), the path translate serves.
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

        "(3) Postgres and DuckDB drop the namespace, bound or not — byte-identical to the unbound table" {
            for (dialect in listOf(SqlDialect.POSTGRESQL, SqlDialect.DUCKDB)) {
                val bound = unparse(listOf(item("Sales")), select, dialect).output
                bound shouldBe unparse(listOf(item(null)), select, dialect).output
                bound shouldBe "SELECT \"ID\", \"NAME\" FROM \"ITEM\" WHERE \"ID\" = 5"
            }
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
            unparse(listOf(item("")), select, SqlDialect.POSTGRESQL).output shouldBe
                "SELECT \"ID\", \"NAME\" FROM \"ITEM\" WHERE \"ID\" = 5"
        }
    })
