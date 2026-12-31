// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.string.shouldContain

/**
 * A recipe's SQL runs as a statement made from its graph. For the forms here that statement gives the rows that the
 * database gives for the text itself.
 */
class RecipeSqlRowsSpec :
    FunSpec({
        val q = "\"\"\""

        fun recipe(body: String): String =
            """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: order.order_number
                candidates orders(out rows) target erp ${q}sql
                    SELECT o.order_number FROM er.entity.order o
                $q
                context found(out rows) target erp BODY
                decision verdict(in orders) { orders -> switch { release: true } }
            }
            """.trimIndent().replace("BODY", body)

        fun sql(text: String) = recipe("${q}sql\n$text\n$q")

        val engines =
            buildList {
                add("duckdb")
                if (RecipePolars.enabled) add("polars")
                if (RecipePlanted.pgEnabled) add("pg")
            }

        /** The [columns] of the context in [source] on [engine], and the rows that the database gives for [plain]. */
        fun same(
            engine: String,
            columns: List<String>,
            source: String,
            plain: String,
        ) {
            val database =
                if (engine == "pg") {
                    RecipePlanted.pgEngine("ttrp_sql_rows")
                } else {
                    DuckDbRecipeEngine(RecipePlanted.scripts)
                }
            database.use {
                val plan = RecipePlanted.planSource(source, "sql_rows.ttrp")
                val run =
                    if (engine == "polars") {
                        RecipePolars.run(it.connection, plan, RecipePlanted.AS_OF)
                    } else {
                        RecipeConform().runOn(it, plan, RecipePlanted.AS_OF)
                    }
                val rows = RecipePlanted.rows(run).getValue("found.rows")
                val asked =
                    it.connection.createStatement().use { statement ->
                        statement.executeQuery(plain).use { rs ->
                            buildList {
                                while (rs.next()) add((1..columns.size).map { i -> rs.getObject(i)?.toString() })
                            }
                        }
                    }
                withClue(plain) {
                    asked.shouldNotBeEmpty()
                    rows.map { row -> columns.map { c -> row.getValue(c)?.toString() } } shouldContainExactlyInAnyOrder
                        asked
                }
            }
        }

        val lines = "er.entity.return_request_line"
        val joined = "$lines l JOIN er.entity.return_request r ON r.request_number = l.request_number"
        val joinedTables = "return_request_line JOIN return_request ON rr_request_number = rl_request_number"

        test("DISTINCT over two columns of one name is an error, for one of them would be lost") {
            shouldThrow<AssertionError> {
                RecipePlanted.planSource(sql("SELECT DISTINCT l.state, r.state FROM $joined"), "sql_rows.ttrp")
            }.message.orEmpty() shouldContain "SQL_022"
        }

        test("a quotient of whole numbers that the checker does not see does not build either") {
            val orders = "SELECT o.order_number FROM er.entity.order o"
            val hidden =
                listOf(
                    "SELECT l.customer FROM $lines l GROUP BY l.customer HAVING SUM(l.quantity) / COUNT(*) > 2",
                    "$orders WHERE o.order_number IN (SELECT r.request_number / 2 FROM er.entity.return_request r)",
                    "WITH v AS ($orders) SELECT v.order_number FROM v " +
                        "WHERE v.order_number / 2 IN (SELECT r.request_number FROM er.entity.return_request r)",
                )
            for (text in hidden) {
                withClue(text) {
                    val plan = RecipePlanted.planSource(sql(text), "sql_rows.ttrp")
                    DuckDbRecipeEngine(RecipePlanted.scripts).use {
                        shouldThrowAny { RecipeConform().runOn(it, plan, RecipePlanted.AS_OF) }
                            .message
                            .orEmpty() shouldContain "TTRP-EMT-"
                    }
                }
            }
        }

        for (engine in engines) {
            test("$engine: DISTINCT gives each row once, with its columns") {
                same(
                    engine,
                    listOf("customer"),
                    sql("SELECT DISTINCT o.customer FROM er.entity.order o"),
                    "SELECT DISTINCT so_customer_sk FROM sales_order",
                )
                same(
                    engine,
                    listOf("customer", "state"),
                    sql("SELECT DISTINCT o.customer, o.state FROM er.entity.order o WHERE o.order_number < 9"),
                    "SELECT DISTINCT so_customer_sk, so_state FROM sales_order WHERE so_order_number < 9",
                )
            }

            test("$engine: DISTINCT takes empty values as one") {
                same(
                    engine,
                    listOf("requested_variant"),
                    sql("SELECT DISTINCT l.requested_variant FROM $lines l"),
                    "SELECT DISTINCT rl_requested_variant_sk FROM return_request_line",
                )
            }

            test("$engine: DISTINCT after a join, by the names that the SELECT gives") {
                same(
                    engine,
                    listOf("item", "buyer"),
                    sql("SELECT DISTINCT l.item, r.customer AS buyer FROM $joined"),
                    "SELECT DISTINCT rl_item_sk, rr_customer_sk FROM $joinedTables",
                )
                same(
                    engine,
                    listOf("of_line", "of_request"),
                    sql("SELECT DISTINCT l.state AS of_line, r.state AS of_request FROM $joined"),
                    "SELECT DISTINCT rl_state, rr_state FROM $joinedTables",
                )
            }

            test("$engine: DISTINCT in a WITH, and before a LIMIT") {
                same(
                    engine,
                    listOf("n"),
                    sql(
                        "WITH states AS (SELECT DISTINCT o.customer, o.state FROM er.entity.order o)\n" +
                            "SELECT ${RecipePlanted.count(engine, "customer")} AS n FROM states",
                    ),
                    "SELECT COUNT(*) FROM (SELECT DISTINCT so_customer_sk, so_state FROM sales_order) AS states",
                )
                same(
                    engine,
                    listOf("customer"),
                    sql("SELECT DISTINCT o.customer FROM er.entity.order o ORDER BY customer LIMIT 2"),
                    "SELECT DISTINCT so_customer_sk FROM sales_order ORDER BY so_customer_sk LIMIT 2",
                )
            }

            test("$engine: DISTINCT over a GROUP BY compares what is selected, and no key beside it") {
                val grouped =
                    "SELECT o.customer, o.state, ${RecipePlanted.count(engine, "o.order_number")} AS n\n" +
                        "FROM er.entity.order o GROUP BY o.customer, o.state"
                same(
                    engine,
                    listOf("customer", "state", "n"),
                    sql(grouped.replace("SELECT", "SELECT DISTINCT")),
                    "SELECT DISTINCT so_customer_sk, so_state, COUNT(*) FROM sales_order GROUP BY 1, 2",
                )
                val n = RecipePlanted.count(engine, "o.order_number")
                for (text in listOf(
                    "SELECT DISTINCT $n AS n FROM er.entity.order o GROUP BY o.customer, o.state",
                    "WITH g AS ($grouped)\nSELECT DISTINCT g.n FROM g",
                )) {
                    same(
                        engine,
                        listOf("n"),
                        sql(text),
                        "SELECT DISTINCT COUNT(*) FROM sales_order GROUP BY so_customer_sk, so_state",
                    )
                }
            }

            test("$engine: `distinct()` gives each row once, with its columns") {
                same(
                    engine,
                    listOf("customer", "state"),
                    recipe("{\n load(er.entity.order) -> select(customer, state) -> distinct() -> rows\n}"),
                    "SELECT DISTINCT so_customer_sk, so_state FROM sales_order",
                )
            }

            test("$engine: one row for each value of a column, as TTRP-PRS-011 says to write it") {
                same(
                    engine,
                    listOf("customer", "largest"),
                    recipe(
                        "{\n load(er.entity.order)\n" +
                            "   -> aggregate { group by customer, largest = max(order_number) } -> rows\n}",
                    ),
                    "SELECT so_customer_sk, MAX(so_order_number) FROM sales_order GROUP BY 1",
                )
            }

            test("$engine: COUNT(DISTINCT …) counts each value once") {
                same(
                    engine,
                    listOf("state", "customers", "orders"),
                    sql(
                        "SELECT o.state, COUNT(DISTINCT o.customer) AS customers, COUNT(o.customer) AS orders\n" +
                            "FROM er.entity.order o GROUP BY o.state",
                    ),
                    "SELECT so_state, COUNT(DISTINCT so_customer_sk), COUNT(*) FROM sales_order GROUP BY 1",
                )
            }

            test("$engine: two whole numbers divide with their digits once one of them is a decimal") {
                // 7 / 2, 1 / 3 and -7 / 2, made of a column so that no engine has them ready.
                val zero = "o.order_number - o.order_number"
                val ways =
                    listOf<(Int, Int) -> String>(
                        { a, b -> "CAST($zero + $a AS decimal(19, 2)) / ($zero + $b)" },
                        { a, b -> "($zero + $a) * 1.0 / ($zero + $b)" },
                    )
                for (way in ways) {
                    val quotients = listOf(way(7, 2), way(1, 3), way(-7, 2))
                    val thousands = quotients.mapIndexed { i, x -> "CAST(round($x * 1000) AS int) AS thousands_$i" }
                    val whole = quotients.mapIndexed { i, x -> "CAST(round($x) AS int) AS whole_$i" }
                    val values = (thousands + whole).joinToString(", ")
                    same(
                        engine,
                        listOf("thousands_0", "thousands_1", "thousands_2", "whole_0", "whole_1", "whole_2"),
                        sql("SELECT $values FROM er.entity.order o WHERE o.order_number = 1"),
                        "SELECT 3500, 333, -3500, 4, 0, -4",
                    )
                }
            }

            test("$engine: what TTRP-EXP-008 says to write runs in each language") {
                val cast = "cast(quantity as decimal(19, 2)) / 2"
                val halves = "SELECT CAST(rl_quantity AS decimal(19, 2)) / 2 FROM return_request_line"
                same(engine, listOf("half"), sql("SELECT $cast AS half FROM $lines"), halves)
                same(engine, listOf("half"), recipe("{ load($lines) -> calc(half = $cast) -> rows }"), halves)
                // An entity is loaded by its bare name in TTR-pandas, so the tables are left out of the scope.
                val pandas = recipe("${q}pandas\nload(return_request_line).calc(half: $cast)\n$q")
                same(engine, listOf("half"), pandas.replace("import hartland.*", "import hartland.er.*"), halves)
                val sentences = "Load $lines.\nCompute quantity * 1.0 / 2 as half.\nSend that to output rows."
                same(
                    engine,
                    listOf("half"),
                    recipe("${q}ttrb\n$sentences\n$q"),
                    "SELECT rl_quantity * 1.0 / 2 FROM return_request_line",
                )
            }

            test("$engine: NOT IN over a subquery takes an empty value as the database does") {
                val some =
                    "WITH v AS (SELECT l.line_id, l.item, l.requested_variant FROM $lines l)\n" +
                        "SELECT v.line_id FROM v"
                val plain = "SELECT rl_line_id FROM return_request_line"
                val orders = "SELECT o.order_number FROM er.entity.order o"
                // An empty value of its own leaves a row out, and an empty value of the subquery leaves out every row.
                same(
                    engine,
                    listOf("line_id"),
                    sql("$some WHERE v.requested_variant NOT IN ($orders)"),
                    "$plain WHERE rl_requested_variant_sk NOT IN (SELECT so_order_number FROM sales_order)",
                )
                same(
                    engine,
                    listOf("n"),
                    sql(
                        "WITH a AS ($orders),\nb AS (SELECT a.order_number FROM a\n" +
                            "WHERE a.order_number NOT IN (SELECT l.requested_variant FROM $lines l))\n" +
                            "SELECT ${RecipePlanted.count(engine, "b.order_number")} AS n FROM b",
                    ),
                    "SELECT COUNT(*) FROM sales_order\n" +
                        "WHERE so_order_number NOT IN (SELECT rl_requested_variant_sk FROM return_request_line)",
                )
                // A subquery without a row leaves out none, not even one with an empty value of its own.
                same(
                    engine,
                    listOf("line_id"),
                    sql("$some WHERE v.requested_variant NOT IN ($orders WHERE o.order_number < 0)"),
                    "$plain WHERE rl_requested_variant_sk NOT IN\n" +
                        "(SELECT so_order_number FROM sales_order WHERE so_order_number < 0)",
                )
                same(
                    engine,
                    listOf("line_id"),
                    sql("$some WHERE NOT v.item IN ($orders WHERE o.order_number > 3)"),
                    "$plain WHERE NOT rl_item_sk IN\n" +
                        "(SELECT so_order_number FROM sales_order WHERE so_order_number > 3)",
                )
                same(
                    engine,
                    listOf("line_id"),
                    sql("$some WHERE v.requested_variant IN (SELECT l.requested_variant FROM $lines l)"),
                    "$plain WHERE rl_requested_variant_sk IN (SELECT rl_requested_variant_sk FROM return_request_line)",
                )
            }

            test("$engine: NOT BETWEEN keeps the rows outside, and no empty value") {
                same(
                    engine,
                    listOf("order_number"),
                    sql("SELECT o.order_number FROM er.entity.order o WHERE o.order_number NOT BETWEEN 3 AND 8"),
                    "SELECT so_order_number FROM sales_order WHERE so_order_number NOT BETWEEN 3 AND 8",
                )
                same(
                    engine,
                    listOf("order_number"),
                    sql(
                        "SELECT o.order_number FROM er.entity.order o\n" +
                            "WHERE NOT (o.order_number NOT BETWEEN 3 AND 8) AND o.customer BETWEEN 10 AND 20",
                    ),
                    "SELECT so_order_number FROM sales_order\n" +
                        "WHERE so_order_number BETWEEN 3 AND 8 AND so_customer_sk BETWEEN 10 AND 20",
                )
                same(
                    engine,
                    listOf("line_id"),
                    sql("SELECT l.line_id FROM $lines l WHERE l.requested_variant NOT BETWEEN 1 AND 2"),
                    "SELECT rl_line_id FROM return_request_line WHERE rl_requested_variant_sk NOT BETWEEN 1 AND 2",
                )
                // An empty bound: a value beyond the other one is outside, and any other is neither inside nor outside.
                same(
                    engine,
                    listOf("line_id"),
                    sql("SELECT l.line_id FROM $lines l WHERE l.line_id NOT BETWEEN l.requested_variant AND 905"),
                    "SELECT rl_line_id FROM return_request_line\n" +
                        "WHERE rl_line_id NOT BETWEEN rl_requested_variant_sk AND 905",
                )
                same(
                    engine,
                    listOf("line_id"),
                    sql("SELECT l.line_id FROM $lines l WHERE l.quantity NOT BETWEEN 2 AND l.requested_variant"),
                    "SELECT rl_line_id FROM return_request_line\n" +
                        "WHERE rl_quantity NOT BETWEEN 2 AND rl_requested_variant_sk",
                )
            }
        }
    })
