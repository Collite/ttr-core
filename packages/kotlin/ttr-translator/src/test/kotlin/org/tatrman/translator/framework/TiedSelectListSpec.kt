// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import java.net.URI
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * A select list with an inner query that is tied to the outer row, where the outer query reads another select or a join
 * with a calculation in its `ON`. Every column of the list is the one that is written there: see [TiedSelectList].
 *
 * The texts are compared in every run. The rows need a PostgreSQL, with the opt-in of `RowWriteUnparserSpec`: each
 * question gives what it gives when it is sent there as it is written here.
 */
class TiedSelectListSpec :
    FunSpec({
        fun table(name: String) =
            ModelTable(
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace("dbo")
                    .setName(name)
                    .build(),
                listOf("id", "grp", "qty", "more").mapIndexed { i, each ->
                    ModelColumn(each, SurfaceType.INT, nullable = i > 0)
                },
                primaryKey = listOf("id"),
            )

        val translator = Translator(InMemoryModelHandle(listOf(table("item"), table("sale"))))

        fun text(
            sql: String,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
        ): String {
            val plan =
                withClue(
                    sql,
                ) { translator.parseToRelNode(sql, Language.SQL).shouldBeInstanceOf<ParseResult.Success>() }.plan
            return translator
                .unparseFromRelNode(plan, Language.SQL, dialect)
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
        }

        val tied = "(SELECT MAX(m.qty) FROM sale m WHERE m.grp = x.g)"
        val inner = "(SELECT qty AS q, grp AS g, id AS i FROM item)"
        val twice = "(SELECT z.g, z.i, z.q FROM (SELECT qty AS q, more AS l, id AS i, grp AS g FROM item) z)"
        val questions =
            mapOf(
                "columns in another order" to "SELECT x.i, x.q, x.g, $tied AS r FROM $inner x",
                "one left out in the middle" to
                    "SELECT x.i, x.q, x.g, $tied AS r FROM (SELECT id AS i, qty AS q, more AS l, grp AS g FROM item) x",
                "two levels" to "SELECT x.i, x.q, x.g, $tied AS r FROM $twice x",
                "a star over WITH" to "WITH x AS $twice SELECT x.*, $tied AS r FROM x",
                "two inner queries" to
                    "SELECT x.q, $tied AS r, x.i, (SELECT MIN(n.id) FROM sale n WHERE n.id = x.i) AS s, x.g FROM $inner x",
                "one that is not tied beside it" to
                    "SELECT x.q, $tied AS r, x.i, (SELECT MIN(id) FROM sale) AS s FROM $inner x",
                "a UNION inside" to
                    "SELECT x.q, x.i, (SELECT MAX(u.qty) FROM (SELECT grp, qty FROM sale UNION ALL " +
                    "SELECT grp, id AS qty FROM item) u WHERE u.grp = x.g) AS r FROM $inner x",
                "grouped outside" to
                    "SELECT w.g, SUM(w.r) AS s, MAX(w.q) AS q FROM (SELECT x.q, x.g, $tied AS r FROM $twice x) w GROUP BY w.g",
                "a sum of it" to
                    "SELECT x.g, SUM($tied) AS r, MAX(x.q) AS m " +
                    "FROM (SELECT id AS i, qty AS q, more AS l, grp AS g FROM item) x GROUP BY x.g",
                "over groups" to
                    "SELECT x.i, x.q, x.g, $tied AS r " +
                    "FROM (SELECT MAX(qty) AS q, grp AS g, MIN(id) AS i FROM item GROUP BY grp) x",
                "the first rows" to "SELECT x.i, x.q, $tied AS r FROM $inner x ORDER BY x.i DESC LIMIT 3",
                "sorted by it" to "SELECT x.i, x.q, $tied AS r FROM $inner x ORDER BY r, x.i",
                "a calculation in ON" to
                    "SELECT a.id, b.id AS j, b.qty AS q, (SELECT MAX(m.qty) FROM sale m WHERE m.id = b.id) AS r " +
                    "FROM item a LEFT JOIN item b ON b.id = a.id + 1",
                "a calculation in ON, by the first table" to
                    "SELECT a.id, b.id AS j, b.qty AS q, (SELECT MAX(m.qty) FROM sale m WHERE m.grp = a.grp) AS r " +
                    "FROM item a JOIN item b ON b.id = a.id + 1",
                "the list in the order of the table" to
                    "SELECT x.i, x.g, x.q, $tied AS r FROM (SELECT id AS i, grp AS g, qty AS q FROM item) x",
            )

        test("each column is the one that is written") {
            val sql = questions.getValue("columns in another order")
            val columns = "SELECT \"t\".\"i\", \"t\".\"q\", \"t\".\"g\","
            text(sql) shouldStartWith columns
            text(sql, SqlDialect.DUCKDB) shouldStartWith columns
            text(sql, SqlDialect.MSSQL) shouldStartWith columns.replace(Regex("\"([a-z]+)\""), "[$1]")
        }

        context("the rows on PostgreSQL").config(enabled = System.getenv("TTRP_CONFORM_PG") == "1") {
            val at = requireNotNull(System.getenv("TTR_CONN_ERP_PG")?.let(::URI)) { "TTR_CONN_ERP_PG is missing" }
            val (user, password) = at.userInfo.split(":", limit = 2)
            val connection =
                DriverManager.getConnection("jdbc:postgresql://${at.host}:${at.port}${at.path}", user, password)
            afterSpec { connection.close() }
            connection.createStatement().use { s ->
                s.execute("CREATE TEMP TABLE item (id int, grp int, qty int, more int)")
                s.execute("CREATE TEMP TABLE sale (id int, grp int, qty int, more int)")
                s.execute(
                    "INSERT INTO item VALUES (1, 11, 21, 31), (2, 12, 22, 32), (3, 11, NULL, 33), (4, 19, 24, 34), (5, NULL, 25, 35)",
                )
                s.execute(
                    "INSERT INTO sale VALUES (1, 11, 41, 51), (2, 11, 42, 52), (3, 12, 43, 53), (4, 12, NULL, 54), (5, NULL, 45, 55)",
                )
            }

            fun all(r: ResultSet) =
                buildList {
                    while (r.next()) add((1..r.metaData.columnCount).joinToString { "${r.getString(it)}" })
                }.sorted()

            fun rows(sql: String) = connection.createStatement().use { s -> s.executeQuery(sql).use(::all) }

            questions.forEach { (name, sql) ->
                test(name) { withClue(text(sql)) { rows(text(sql)) shouldBe rows(sql) } }
            }
        }
    })
