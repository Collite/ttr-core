// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain

/**
 * A recipe is not grouped or sorted by an expression, and not sorted with the empty values first. What the messages say
 * to write instead gives the rows that the database gives for the refused text itself, and `DESC` gives its own.
 */
class NamedKeysSpec :
    FunSpec({
        fun recipe(sql: String): String =
            """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: order.order_number
                candidates orders(out rows) target erp ${"\"\"\""}sql
                    SELECT o.order_number FROM er.entity.order o
                ${"\"\"\""}
                context found(out rows) target erp ${"\"\"\""}sql
            TEXT
                ${"\"\"\""}
                decision verdict(in orders) { orders -> switch { release: true } }
            }
            """.trimIndent().replace("TEXT", sql)

        /** The [columns] of the context [sql] in a recipe, and the rows that the database itself gives for [plain]. */
        fun both(
            columns: List<String>,
            sql: String,
            plain: String,
        ): Pair<List<List<String>>, List<List<String>>> =
            DuckDbRecipeEngine(RecipePlanted.scripts).use { engine ->
                val plan = RecipePlanted.planSource(recipe(sql), "named_keys.ttrp")
                val rows = RecipePlanted.rows(RecipeConform().runOn(engine, plan, RecipePlanted.AS_OF))
                val asked =
                    engine.connection.createStatement().use { statement ->
                        statement.executeQuery(plain).use { rs ->
                            buildList {
                                while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getObject(it).toString() })
                            }
                        }
                    }
                rows.getValue("found.rows").map { row -> columns.map { row.getValue(it).toString() } } to asked
            }

        fun size(value: String) = "CASE WHEN $value >= 100 THEN 'large' ELSE 'small' END"

        test("a name in a WITH groups as the expression does") {
            val (rows, asked) =
                both(
                    listOf("customer", "size", "n"),
                    "WITH named AS (SELECT o.customer, ${size("o.value")} AS size FROM er.entity.order o)\n" +
                        "SELECT customer, size, COUNT(*) AS n FROM named GROUP BY customer, size",
                    "SELECT so_customer_sk, ${size("so_value")}, COUNT(*) FROM sales_order GROUP BY 1, 2",
                )
            asked.size shouldBeGreaterThan asked.map { it.first() }.distinct().size
            rows shouldContainExactlyInAnyOrder asked
        }

        test("a name in the SELECT sorts as the aggregate does") {
            val (rows, asked) =
                both(
                    listOf("customer", "n"),
                    "SELECT o.customer, COUNT(*) AS n FROM er.entity.order o GROUP BY o.customer ORDER BY n LIMIT 1",
                    "SELECT so_customer_sk, COUNT(*) FROM sales_order GROUP BY 1 ORDER BY 2 LIMIT 1",
                )
            rows shouldContainExactly asked
        }

        test("DESC sorts downwards, each key by itself, with the empty values last") {
            val orders = listOf("value DESC, order_number", "value DESC, order_number DESC", "value, order_number DESC")
            for (order in orders) {
                val plain = order.replace("value", "so_value").replace("order_number", "so_order_number")
                withClue(order) {
                    val (rows, asked) =
                        both(
                            listOf("order_number"),
                            "SELECT o.order_number, o.value FROM er.entity.order o ORDER BY $order LIMIT 8",
                            "SELECT so_order_number FROM sales_order ORDER BY $plain LIMIT 8",
                        )
                    rows shouldContainExactly asked
                }
            }
            val (last, askedLast) =
                both(
                    listOf("line_id"),
                    "SELECT l.line_id, l.requested_variant FROM er.entity.return_request_line l\n" +
                        "ORDER BY requested_variant DESC, line_id LIMIT 3",
                    "SELECT rl_line_id FROM return_request_line\n" +
                        "ORDER BY rl_requested_variant_sk DESC NULLS LAST, rl_line_id LIMIT 3",
                )
            last shouldContainExactly askedLast
        }

        test("the negative in the SELECT sorts downwards") {
            val (rows, asked) =
                both(
                    listOf("order_number"),
                    "SELECT o.order_number, -o.value AS priority FROM er.entity.order o\n" +
                        "ORDER BY priority, order_number LIMIT 3",
                    "SELECT so_order_number FROM sales_order ORDER BY so_value DESC, so_order_number LIMIT 3",
                )
            rows shouldContainExactly asked
            rows.first() shouldBe listOf("2")
            val (most, askedMost) =
                both(
                    listOf("customer"),
                    "SELECT o.customer, -COUNT(*) AS priority FROM er.entity.order o\n" +
                        "GROUP BY o.customer ORDER BY priority LIMIT 1",
                    "SELECT so_customer_sk FROM sales_order GROUP BY 1 ORDER BY COUNT(*) DESC LIMIT 1",
                )
            most shouldContainExactly askedMost
            val (newest, askedNewest) =
                both(
                    listOf("order_number"),
                    "SELECT o.order_number, :as_of - o.placed_date AS age FROM er.entity.order o\n" +
                        "ORDER BY age, order_number LIMIT 8",
                    "SELECT so_order_number FROM sales_order ORDER BY so_placed_date DESC, so_order_number LIMIT 8",
                )
            newest shouldContainExactly askedNewest
        }

        test("the empty values stand last, and first by the named CASE") {
            fun lines(
                named: String,
                order: String,
            ) = "SELECT l.line_id, l.requested_variant$named FROM er.entity.return_request_line l\n" +
                "ORDER BY $order, line_id LIMIT 3"

            fun asked(order: String) =
                "SELECT rl_line_id FROM return_request_line ORDER BY rl_requested_variant_sk $order, rl_line_id LIMIT 3"

            val (last, askedLast) =
                both(listOf("line_id"), lines("", "requested_variant NULLS LAST"), asked("NULLS LAST"))
            last shouldContainExactly askedLast
            val (first, askedFirst) =
                both(
                    listOf("line_id"),
                    lines(", CASE WHEN l.requested_variant IS NULL THEN 0 ELSE 1 END AS k", "k, requested_variant"),
                    asked("NULLS FIRST"),
                )
            first shouldContainExactly askedFirst
            first shouldNotBe last
        }

        test("the expression itself is refused before anything is built") {
            shouldThrow<AssertionError> {
                RecipePlanted.planSource(
                    recipe("SELECT COUNT(*) AS n FROM er.entity.order o GROUP BY ${size("o.value")}"),
                )
            }.message.orEmpty() shouldContain "SQL_016"
        }
    })
