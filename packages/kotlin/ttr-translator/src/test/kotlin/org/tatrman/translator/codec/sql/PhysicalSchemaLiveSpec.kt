// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.codec.sql

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.MergeMode
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.Value
import org.tatrman.plan.v1.WriteMode
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.delete
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.insert
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.qname
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.read
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.store
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.table
import org.tatrman.translator.codec.sql.PhysicalSchemaPlans.update
import org.tatrman.translator.framework.InMemoryModelHandle
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

/**
 * Tables outside the connection's search path, read and written on a real PostgreSQL. The same opt-in as
 * [RowWriteUnparserSpec] (`TTRP_CONFORM_PG=1` with `TTR_CONN_ERP_PG`); a configured database that is not reached
 * fails. The spec makes three schemas of its own and drops them: `Sales …` and `Stock …`, whose names need quotes,
 * and the one on the search path. Each holds a table `ITEM` and a table `plan`.
 */
class PhysicalSchemaLiveSpec :
    FunSpec({
        val enabled = System.getenv("TTRP_CONFORM_PG") == "1"
        val tag = UUID.randomUUID().toString().take(8)
        val sales = "Sales \"$tag\""
        val stock = "Stock \"$tag\""
        val path = "ps_$tag"

        fun quoted(name: String) = "\"${name.replace("\"", "\"\"")}\""

        val model =
            InMemoryModelHandle(
                listOf(
                    table("dbo", "ITEM", null),
                    table("sales", "ITEM", sales),
                    table("stock", "ITEM", stock),
                    table("dbo", "plan", null, idColumn = "k", nameColumn = "v"),
                    table("sales", "plan", sales, idColumn = "k", nameColumn = "v"),
                    table("stock", "plan", stock, idColumn = "k", nameColumn = "v"),
                ),
            )

        fun connection(): Connection {
            val endpoint =
                requireNotNull(System.getenv("TTR_CONN_ERP_PG")?.let(::URI)) {
                    "TTRP_CONFORM_PG=1 requires TTR_CONN_ERP_PG"
                }
            val auth = endpoint.userInfo.split(":", limit = 2)
            val port = if (endpoint.port > 0) endpoint.port else 5432
            return DriverManager
                .getConnection("jdbc:postgresql://${endpoint.host}:$port${endpoint.path}", auth[0], auth[1])
                .also { it.createStatement().use { s -> s.execute("SET search_path TO $path") } }
        }

        fun Connection.rows(
            sql: String,
            parameters: List<ParameterBinding> = emptyList(),
        ): List<List<String?>> =
            prepareStatement(sql).use { statement ->
                parameters.forEachIndexed { index, binding ->
                    val value = binding.value
                    statement.setObject(
                        index + 1,
                        when (value.vCase) {
                            Value.VCase.INT_VALUE -> value.intValue
                            Value.VCase.STRING_VALUE -> value.stringValue
                            else -> error("unexpected binding $binding")
                        },
                    )
                }
                if (!statement.execute()) return emptyList()
                statement.resultSet.use { r ->
                    buildList {
                        while (r.next()) add((1..r.metaData.columnCount).map { r.getString(it) })
                    }
                }
            }

        fun Connection.execute(plan: PlanNode): List<List<String?>> {
            val statement = PhysicalSchemaPlans.sql(model, plan)
            return withClue(statement.output) { rows(statement.output, statement.parameters) }
        }

        fun Connection.names(schema: String) =
            rows("SELECT \"NAME\" FROM ${quoted(schema)}.\"ITEM\"").map { it.single() }

        fun Connection.plan(schema: String) =
            rows("SELECT k, v FROM ${quoted(schema)}.plan ORDER BY k").map { (k, v) -> k to v }

        beforeSpec {
            if (enabled) {
                connection().use { c ->
                    c.createStatement().use { s ->
                        for (schema in listOf(path, sales, stock)) {
                            s.execute("CREATE SCHEMA ${quoted(schema)}")
                            s.execute(
                                "CREATE TABLE ${quoted(schema)}.\"ITEM\" (\"ID\" bigint PRIMARY KEY, \"NAME\" text)",
                            )
                            s.execute("CREATE TABLE ${quoted(schema)}.plan (k bigint, v bigint)")
                        }
                        // In one schema only, and that one is not on the search path.
                        s.execute("CREATE TABLE ${quoted(sales)}.\"ONLY_SALES\" (\"ID\" bigint, \"NAME\" text)")
                    }
                }
            }
        }
        afterSpec {
            if (enabled) {
                connection().use { c ->
                    c.createStatement().use { s ->
                        for (schema in listOf(path, sales, stock)) s.execute("DROP SCHEMA ${quoted(schema)} CASCADE")
                    }
                }
            }
        }
        beforeTest {
            if (enabled) {
                connection().use { c ->
                    c.createStatement().use { s ->
                        for ((schema, name) in listOf(path to "path", sales to "sales", stock to "stock")) {
                            s.execute("TRUNCATE ${quoted(schema)}.\"ITEM\", ${quoted(schema)}.plan")
                            s.execute("INSERT INTO ${quoted(schema)}.\"ITEM\" VALUES (1, '$name')")
                        }
                    }
                }
            }
        }

        test("a bound table outside the search path is read, and by its bare name it is not there")
            .config(enabled = enabled) {
                connection().use { c ->
                    val text = "SELECT ID, NAME FROM db.dbo.ONLY_SALES"
                    c.rows("INSERT INTO ${quoted(sales)}.\"ONLY_SALES\" VALUES (7, 'only here')")
                    val bound = InMemoryModelHandle(listOf(table("dbo", "ONLY_SALES", sales)))
                    c.rows(PhysicalSchemaPlans.sql(bound, read(bound, text)).output) shouldBe
                        listOf(listOf("7", "only here"))
                    val unbound = InMemoryModelHandle(listOf(table("dbo", "ONLY_SALES", null)))
                    shouldThrow<SQLException> {
                        c.rows(PhysicalSchemaPlans.sql(unbound, read(unbound, text)).output)
                    }.sqlState shouldBe "42P01"
                }
            }

        test("three tables of one name each give their own rows").config(enabled = enabled) {
            connection().use { c ->
                for ((handle, name) in listOf("dbo" to "path", "sales" to "sales", "stock" to "stock")) {
                    c.execute(read(model, "SELECT NAME FROM db.$handle.ITEM")) shouldBe listOf(listOf(name))
                }
            }
        }

        test("one statement reads tables of one name, each from its own schema").config(enabled = enabled) {
            connection().use { c ->
                c.execute(
                    read(
                        model,
                        "SELECT x.NAME, y.NAME, z.NAME FROM db.sales.ITEM x JOIN db.stock.ITEM y ON x.ID = y.ID " +
                            "JOIN db.dbo.ITEM z ON z.ID = x.ID",
                    ),
                ) shouldBe listOf(listOf("sales", "stock", "path"))
                c.execute(
                    read(model, "SELECT NAME FROM db.sales.ITEM UNION ALL SELECT NAME FROM db.stock.ITEM"),
                ) shouldContainExactlyInAnyOrder listOf(listOf("sales"), listOf("stock"))
                c.execute(
                    read(
                        model,
                        "SELECT x.NAME, (SELECT MAX(y.NAME) FROM db.stock.ITEM y WHERE y.ID = x.ID) AS n " +
                            "FROM db.sales.ITEM x",
                    ),
                ) shouldBe listOf(listOf("sales", "stock"))
                // The row 2 is in one schema only, so a condition that compared a table with itself would keep it.
                c.execute(insert(qname("sales", "ITEM"), id = 2, name = "more"))
                val exists = "FROM db.stock.ITEM y WHERE y.ID = x.ID"
                c.execute(
                    read(model, "SELECT x.NAME FROM db.sales.ITEM x WHERE EXISTS (SELECT 1 $exists)"),
                ) shouldBe listOf(listOf("sales"))
            }
        }

        test("a row write reaches its own table alone, with and without the read before").config(enabled = enabled) {
            connection().use { c ->
                val target = qname("sales", "ITEM")
                c.execute(insert(target, id = 2, name = "two")) shouldBe listOf(listOf("1", null))
                c.execute(update(target, readBefore = true, id = 2, name = "2nd")) shouldBe
                    listOf(listOf("1", "{\"NAME\":\"two\"}"))
                c.execute(update(target, readBefore = false, id = 1, name = "1st")) shouldBe listOf(listOf("1", null))
                c.names(sales) shouldContainExactlyInAnyOrder listOf("1st", "2nd")
                c.execute(delete(target, readBefore = true, id = 2)) shouldBe listOf(listOf("1", "{\"NAME\":\"2nd\"}"))
                c.execute(delete(target, readBefore = false, id = 1)) shouldBe listOf(listOf("1", null))
                c.names(sales) shouldBe emptyList()
                c.names(stock) shouldBe listOf("stock")
                c.names(path) shouldBe listOf("path")
            }
        }

        test("an unbound row write goes to the table on the search path").config(enabled = enabled) {
            connection().use { c ->
                c.execute(update(qname("dbo", "ITEM"), readBefore = true)) shouldBe
                    listOf(listOf("1", "{\"NAME\":\"path\"}"))
                c.names(path) shouldBe listOf("changed")
                c.names(sales) shouldBe listOf("sales")
                c.names(stock) shouldBe listOf("stock")
            }
        }

        test("a store reads one table and writes another of the same name").config(enabled = enabled) {
            connection().use { c ->
                val target = qname("sales", "plan")
                val input = read(model, "SELECT k, v FROM db.stock.plan")
                c.rows("INSERT INTO ${quoted(stock)}.plan VALUES (1, 10), (2, 20)")
                c.rows("INSERT INTO ${quoted(sales)}.plan VALUES (1, 1), (3, 3)")
                // Every place where a store names its target, the front of a column too.
                c.execute(store(input, target, WriteMode.OVERWRITE, MergeMode.ACCUMULATE))
                c.plan(sales) shouldBe listOf("1" to "11", "2" to "20", "3" to "3")
                c.execute(store(input, target, WriteMode.OVERWRITE))
                c.plan(sales) shouldBe listOf("1" to "10", "2" to "20", "3" to "3")
                c.execute(store(input, target, WriteMode.REPLACE))
                c.plan(sales) shouldBe listOf("1" to "10", "2" to "20")
                c.plan(stock) shouldBe listOf("1" to "10", "2" to "20")
                c.plan(path) shouldBe emptyList()
            }
        }
    })
