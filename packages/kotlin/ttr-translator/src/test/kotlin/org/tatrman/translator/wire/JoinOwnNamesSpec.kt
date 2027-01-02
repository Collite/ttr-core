// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.wire

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.AggregateCall
import org.tatrman.plan.v1.AggregateNode
import org.tatrman.plan.v1.ColumnRef
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.FilterNode
import org.tatrman.plan.v1.FunctionCall
import org.tatrman.plan.v1.JoinNode
import org.tatrman.plan.v1.JoinType
import org.tatrman.plan.v1.Literal
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.framework.TranslatorFramework
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import java.net.URI
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * The second `id` of a join is `id0` in the plan. An input of the join may have a column `id0` of its own, by its table,
 * by an alias, or from an inner query that is tied to two outer tables. The name is the join's all the same.
 *
 * The texts are compared in every run. The rows need a PostgreSQL, with the opt-in of `RowWriteUnparserSpec`: each
 * question gives what it gives when it is sent there as it is written here.
 */
class JoinOwnNamesSpec :
    FunSpec({
        fun table(
            name: String,
            vararg columns: String,
        ) = ModelTable(
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName(name)
                .build(),
            columns.mapIndexed { i, each -> ModelColumn(each, SurfaceType.INT, nullable = i > 0) },
            primaryKey = listOf(columns.first()),
        )

        val model =
            InMemoryModelHandle(
                listOf(
                    table("item", "id", "grp", "qty"),
                    table("sale", "id", "grp", "qty"),
                    table("odd", "id", "id0", "id1", "id00", "grp", "grp0", "qty"),
                    table("cap", "ID", "Id0", "grp", "qty"),
                ),
            )
        val translator = Translator(model)

        fun plan(sql: String): PlanNode =
            withClue(sql) {
                translator.parseToRelNode(sql, Language.SQL).shouldBeInstanceOf<ParseResult.Success>()
            }.plan

        fun text(
            sql: String,
            dialect: SqlDialect = SqlDialect.POSTGRESQL,
        ) = translator
            .unparseFromRelNode(plan(sql), Language.SQL, dialect)
            .shouldBeInstanceOf<UnparseResult.Success>()
            .output
            .replace(Regex("\\s+"), " ")

        val both = "FROM item a JOIN sale c ON c.grp = a.grp"
        val small = "(SELECT b.id AS id0 FROM sale b WHERE b.qty > 2)"
        val questions =
            mapOf(
                "an alias on the other side" to
                    "SELECT a.id, c.id AS j, x.id0 AS k $both LEFT JOIN $small x ON x.id0 = c.id",
                "the alias first" to
                    "SELECT x.id0 AS k, a.id, c.id AS j FROM $small x JOIN item a ON a.id = x.id0 " +
                    "LEFT JOIN sale c ON c.grp = a.grp",
                "a total for two outer tables" to
                    "SELECT a.id, c.id AS j, " +
                    "(SELECT MAX(b.qty) FROM sale b WHERE b.grp = a.grp AND b.id <> c.id) AS r $both",
                "EXISTS for two outer tables" to
                    "SELECT a.id, c.id AS j $both " +
                    "WHERE EXISTS (SELECT 1 FROM sale b WHERE b.id > a.id AND b.id <= c.id)",
                "NOT EXISTS for two outer tables" to
                    "SELECT a.id, c.id AS j $both " +
                    "WHERE NOT EXISTS (SELECT 1 FROM sale b WHERE b.id > a.id AND b.id <= c.id)",
                "IN for two outer tables" to
                    "SELECT a.id, c.id AS j $both " +
                    "WHERE c.qty IN (SELECT b.qty FROM sale b WHERE b.id > a.id AND b.id <= c.id)",
                "a column id0 of a table" to
                    "SELECT a.id, c.id AS j, o.id0 AS k, o.id1 AS l $both JOIN odd o ON o.grp = a.grp",
                "the table with id0 in the middle" to
                    "SELECT a.id, o.id AS j, o.id0 AS k, c.id AS l, c.grp AS m " +
                    "FROM item a JOIN odd o ON o.id0 = a.id JOIN sale c ON c.id > o.id",
                "a table with id0 joined with itself" to
                    "SELECT a.id, a.id0 AS i, b.id AS j, b.id0 AS k, b.id00 AS l " +
                    "FROM odd a LEFT JOIN odd b ON b.id = a.id0",
                "four tables" to
                    "SELECT a.id, b.id AS j, c.id AS k, o.id AS l, o.id0 AS m, o.id00 AS n " +
                    "FROM item a JOIN item b ON b.grp = a.grp JOIN sale c ON c.id = b.id LEFT JOIN odd o ON o.id0 = c.id",
                "a later ON" to
                    "SELECT a.id, d.id AS j FROM item a JOIN odd o ON o.grp = a.grp JOIN sale c ON c.id = o.id0 " +
                    "JOIN item d ON d.id = c.id AND d.id <> o.id",
                "WHERE" to
                    "SELECT a.id, o.id0 AS k $both JOIN odd o ON o.grp = a.grp WHERE c.id > 1 AND o.id0 > 1",
                "GROUP BY, HAVING and a sum" to
                    "SELECT c.id AS j, SUM(o.qty) AS s, MAX(o.id0) AS m $both JOIN odd o ON o.grp = a.grp " +
                    "GROUP BY c.id HAVING MAX(c.id) > 1",
                "a window" to
                    "SELECT a.id, c.id AS j, o.id AS l, o.id0 AS m, " +
                    "ROW_NUMBER() OVER (PARTITION BY c.id ORDER BY o.id, a.id) AS r " +
                    "$both JOIN odd o ON o.grp = a.grp",
                "names that differ in capitals" to
                    "SELECT a.id, b.\"ID\" AS j, b.\"Id0\" AS k, c.id AS l, x.\"ID0\" AS m " +
                    "FROM item a JOIN cap b ON b.grp = a.grp JOIN sale c ON c.grp = a.grp " +
                    "LEFT JOIN (SELECT id AS \"ID0\" FROM sale WHERE qty > 2) x ON x.\"ID0\" = c.id",
                "WITH" to
                    "WITH x AS $small, y AS (SELECT a.id, c.id AS j, x.id0 AS k $both LEFT JOIN x ON x.id0 = c.id) " +
                    "SELECT y.id, y.j, y.k, o.id0 AS l FROM y JOIN odd o ON o.id = y.j",
                "UNION" to
                    "SELECT a.id, c.id AS j, x.id0 AS k $both LEFT JOIN $small x ON x.id0 = c.id " +
                    "UNION ALL SELECT a.id, o.id AS j, o.id0 AS k FROM item a JOIN odd o ON o.id0 = a.id",
            )

        test("the column of the join, and not the one of that name") {
            listOf("an alias on the other side", "a total for two outer tables").forEach { name ->
                text(questions.getValue(name)) shouldContain "SELECT \"item\".\"id\", \"sale\".\"id\" AS \"j\","
                text(questions.getValue(name), SqlDialect.DUCKDB) shouldContain "\"sale\".\"id\" AS \"j\","
                text(questions.getValue(name), SqlDialect.MSSQL) shouldContain "[sale].[id] AS [j],"
            }
        }

        context("a plan that is read and written again is the same") {
            questions.forEach { (name, sql) ->
                test(name) {
                    val first = plan(sql)
                    PlanNodeEncoder.encode(PlanNodeDecoder.decode(first, TranslatorFramework(model))) shouldBe first
                }
            }
        }

        context("the mark of the join's name") {
            fun marks(plan: PlanNode) = plan.toString().split("\"\$J\"").size - 1

            test("stands only where a table has that name too") {
                marks(plan("SELECT a.id, c.id AS j, c.grp AS g $both WHERE c.id > 1")) shouldBe 0
                marks(plan("SELECT a.id, o.grp AS g FROM item a JOIN odd o ON o.grp = a.grp")) shouldBe 1
                marks(plan("SELECT a.id, o.qty AS q FROM item a JOIN odd o ON o.grp = a.grp")) shouldBe 0
            }
            test("a later ON has it beside the side of the join") {
                val join = plan(questions.getValue("a later ON")).project.input.join
                val found = join.condition.toString()
                found shouldContain "alias: \"\$J\""
                found shouldContain "source_alias: \"\$L\""
            }
            test("leads to the column of the join, or to an error, and never to a third one") {
                val first = plan(questions.getValue("an alias on the other side"))
                val project = first.project
                val lost =
                    project
                        .getExpressions(1)
                        .toBuilder()
                        .apply { expressionBuilder.columnRefBuilder.name = "id7" }
                val broken = first.toBuilder().apply { projectBuilder.setExpressions(1, lost) }.build()
                translator
                    .unparseFromRelNode(broken, Language.SQL, SqlDialect.POSTGRESQL)
                    .shouldBeInstanceOf<UnparseResult.Failure>()
                    .message shouldContain "id7"
            }
        }

        context("in a plan that a person wrote, a name is first the column of that name in a table") {
            fun written(
                left: String,
                right: String,
                then: String,
            ) = """
                {"ops": [{"from": {"table": {"schemaCode": "DB", "namespace": "dbo", "name": "$left"}}},
                  {"join": {"rightTable": {"schemaCode": "DB", "namespace": "dbo", "name": "$right"}, "joinType": "INNER",
                    "on": {"function": {"operation": "eq", "operands": [
                      {"columnRef": {"name": "grp", "sourceAlias": "${'$'}L"}},
                      {"columnRef": {"name": "grp", "sourceAlias": "${'$'}R"}}]}}}},
                  $then]}
                """.trimIndent()

            fun sql(question: String): String {
                val plan =
                    translator
                        .parseToRelNode(question, Language.DATAFRAME_DSL)
                        .shouldBeInstanceOf<ParseResult.Success>()
                        .plan
                return translator
                    .unparseFromRelNode(plan, Language.SQL, SqlDialect.POSTGRESQL)
                    .shouldBeInstanceOf<UnparseResult.Success>()
                    .output
                    .replace(Regex("\\s+"), " ")
            }
            val list = """{"select": {"columns": [{"name": "id0", "alias": "k"}]}}"""
            val groups =
                """{"groupby": {"keys": ["id0"], "aggregates": [{"function": "max", "args": [{"name": "id0"}], "alias": "m"}]}}"""

            test("the table's own id0, in a list and in a group") {
                sql(written("item", "odd", list)) shouldContain "SELECT \"odd\".\"id0\" AS \"k\" FROM"
                sql(written("odd", "item", list)) shouldContain "SELECT \"odd\".\"id0\" AS \"k\" FROM"
                sql(written("item", "odd", groups)) shouldContain "GROUP BY \"odd\".\"id0\""
            }
            test("the second id, where no table has an id0") {
                sql(written("item", "sale", list)) shouldContain "SELECT \"sale\".\"id\" AS \"k\" FROM"
            }
            test("a group and a filter over a join, as a path of a cube is written") {
                fun column(
                    name: String,
                    side: String = "",
                ) = ColumnRef.newBuilder().setName(name).setSourceAlias(side)

                fun scan(name: String) =
                    PlanNode.newBuilder().setTableScan(
                        TableScanNode.newBuilder().setTable(table(name, "id").qname),
                    )

                fun equal(
                    left: Expression.Builder,
                    right: Expression.Builder,
                ) = Expression.newBuilder().setFunction(
                    FunctionCall
                        .newBuilder()
                        .setOperation("eq")
                        .addOperands(left)
                        .addOperands(right),
                )

                fun reference(
                    name: String,
                    side: String = "",
                ) = Expression.newBuilder().setColumnRef(column(name, side))

                val join =
                    JoinNode
                        .newBuilder()
                        .setLeft(scan("sale"))
                        .setRight(scan("odd"))
                        .setJoinType(JoinType.INNER)
                        .setCondition(equal(reference("grp", "\$L"), reference("grp", "\$R")))
                val two = Expression.newBuilder().setLiteral(Literal.newBuilder().setIntValue(2).setType("int"))
                val filter =
                    FilterNode
                        .newBuilder()
                        .setInput(PlanNode.newBuilder().setJoin(join))
                        .setCondition(equal(reference("grp0"), two))
                val total =
                    AggregateCall
                        .newBuilder()
                        .setFunction("sum")
                        .addArgs(column("qty"))
                        .setAlias("amount")
                val path =
                    AggregateNode
                        .newBuilder()
                        .setInput(PlanNode.newBuilder().setFilter(filter))
                        .addGroupKeys(column("grp0"))
                        .addAggregates(total)
                val written =
                    translator
                        .unparseFromRelNode(
                            PlanNode.newBuilder().setAggregate(path).build(),
                            Language.SQL,
                            SqlDialect.POSTGRESQL,
                        ).shouldBeInstanceOf<UnparseResult.Success>()
                        .output
                        .replace(Regex("\\s+"), " ")
                written shouldContain "WHERE \"odd\".\"grp0\" = 2 GROUP BY \"odd\".\"grp0\""
            }
        }

        context("the rows on PostgreSQL").config(enabled = System.getenv("TTRP_CONFORM_PG") == "1") {
            val at = requireNotNull(System.getenv("TTR_CONN_ERP_PG")?.let(::URI)) { "TTR_CONN_ERP_PG is missing" }
            val (user, password) = at.userInfo.split(":", limit = 2)
            val connection =
                DriverManager.getConnection("jdbc:postgresql://${at.host}:${at.port}${at.path}", user, password)
            afterSpec { connection.close() }
            connection.createStatement().use { s ->
                s.execute("CREATE TEMP TABLE item (id int, grp int, qty int)")
                s.execute("CREATE TEMP TABLE sale (id int, grp int, qty int)")
                s.execute("CREATE TEMP TABLE odd (id int, id0 int, id1 int, id00 int, grp int, grp0 int, qty int)")
                s.execute("CREATE TEMP TABLE cap (\"ID\" int, \"Id0\" int, grp int, qty int)")
                s.execute(
                    "INSERT INTO item VALUES (1, 1, 2), (2, 2, 3), (3, 1, 5), (4, 2, NULL), (5, 1, 0), (6, NULL, 4)",
                )
                s.execute(
                    "INSERT INTO sale VALUES (1, 1, 2), (2, 1, 3), (3, 2, NULL), (4, 2, 7), (5, NULL, 5), (6, 1, NULL)",
                )
                s.execute(
                    "INSERT INTO odd VALUES (1, 11, 21, 31, 1, 2, 3), (2, 1, 22, 32, 1, NULL, 4), " +
                        "(3, 4, 2, NULL, 2, 1, NULL), (4, NULL, 4, 34, 2, 9, 1), (5, 3, NULL, 5, NULL, 4, 6)",
                )
                s.execute("INSERT INTO cap VALUES (1, 2, 1, 5), (2, 7, 2, NULL), (4, 1, NULL, 3)")
            }

            fun all(r: ResultSet) =
                buildList {
                    while (r.next()) add((1..r.metaData.columnCount).joinToString { "${r.getString(it)}" })
                }.sorted()

            fun rows(sql: String) = connection.createStatement().use { s -> s.executeQuery(sql).use(::all) }

            questions.forEach { (name, sql) ->
                test(name) {
                    val expected = rows(sql)
                    expected.isEmpty() shouldBe false
                    withClue(text(sql)) { rows(text(sql)) shouldBe expected }
                }
            }
        }
    })
