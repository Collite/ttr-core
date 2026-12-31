// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.string.shouldContain

/**
 * A recipe is not grouped or sorted by an expression. What the two messages say to write instead gives the rows that
 * the database gives for the expression itself.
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

        test("the expression itself is refused before anything is built") {
            shouldThrow<AssertionError> {
                RecipePlanted.planSource(
                    recipe("SELECT COUNT(*) AS n FROM er.entity.order o GROUP BY ${size("o.value")}"),
                )
            }.message.orEmpty() shouldContain "SQL_016"
        }
    })
