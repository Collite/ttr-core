// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.tatrman.ttrp.parser.TtrpParser

/**
 * A recipe's SQL is compiled from its graph, and the graph groups and sorts by the names of columns, with empty values
 * last, and sorts what the SELECT gives out. So a `GROUP BY` or `ORDER BY` item that is no column is refused at its
 * place, and so are `NULLS FIRST`, `OFFSET` and a column that the SELECT or the grouping has not. A program's SQL runs
 * as it is written, so nothing of it is.
 */
class TtrSqlKeysSpec :
    StringSpec({
        val q = "\"\"\""

        fun recipe(sql: String) =
            """
            recipe {
                key: order.order_number
                candidates orders(out rows) target erp ${q}sql
            SQL
            $q
                decision d(in orders) { orders -> switch { yes: true } }
            }
            """.trimIndent().replace("SQL\n", "$sql\n")

        fun program(sql: String) = "container c(in sales, out rows) target erp ${q}sql\n$sql\n$q\n"

        /** Each diagnostic of [source] as its id and the text at its place. */
        fun refused(source: String): List<Pair<String, String>> =
            TtrpParser.parseString(source, "q.ttrp").diagnostics.map {
                it.id.id to source.substring(it.location.offsetStart, it.location.offsetEnd)
            }

        val noColumn =
            listOf(
                "upper(channel)",
                "quantity * unit_price",
                "-quantity",
                "CASE WHEN quantity > 10 THEN 'many' ELSE 'few' END",
                "CAST(sold_date AS date)",
                "COALESCE(s.channel, 'none')",
                "rollup(channel, customer)",
                ":as_of",
                "2",
                "'web'",
            )

        for (item in noColumn) {
            "a recipe is not grouped by $item" {
                refused(recipe("SELECT COUNT(*) AS n FROM sales s GROUP BY $item")) shouldContainExactly
                    listOf("TTRP-SQL-016" to item)
            }

            "a recipe is not sorted by $item" {
                refused(recipe("SELECT order_number FROM sales s ORDER BY $item LIMIT 10")) shouldContainExactly
                    listOf("TTRP-SQL-017" to item)
            }
        }

        "an aggregate is no column to sort by, and its name in the SELECT is one" {
            val counted = "SELECT customer, COUNT(*) AS n FROM sales GROUP BY customer ORDER BY"
            refused(recipe("$counted COUNT(*) LIMIT 10")) shouldContainExactly listOf("TTRP-SQL-017" to "COUNT(*)")
            refused(recipe("$counted n LIMIT 10")).shouldBeEmpty()
        }

        "each such item is refused, and a column beside it is not" {
            refused(
                recipe("SELECT COUNT(*) AS n FROM sales GROUP BY customer, upper(channel), item, 2 ORDER BY n, n + 1"),
            ) shouldContainExactly
                listOf("TTRP-SQL-016" to "upper(channel)", "TTRP-SQL-016" to "2", "TTRP-SQL-017" to "n + 1")
        }

        val sorted = "SELECT order_number, quantity FROM sales ORDER BY"

        "a recipe is sorted downwards, but not with the empty values first" {
            refused(recipe("$sorted quantity DESC, order_number desc LIMIT 10")).shouldBeEmpty()
            refused(recipe("$sorted quantity NULLS FIRST LIMIT 10")) shouldContainExactly
                listOf("TTRP-SQL-019" to "NULLS FIRST")
            refused(
                recipe("$sorted quantity, order_number desc nulls\n  first, abs(quantity) DESC NULLS LAST LIMIT 10"),
            ) shouldContainExactly
                listOf("TTRP-SQL-019" to "nulls\n  first", "TTRP-SQL-017" to "abs(quantity)")
        }

        "a recipe has no OFFSET" {
            refused(recipe("$sorted quantity LIMIT 10 OFFSET 20")) shouldContainExactly
                listOf("TTRP-SQL-020" to "OFFSET 20")
        }

        "what a recipe does anyway may be written out" {
            for (order in listOf("quantity ASC", "quantity NULLS LAST", "quantity ASC NULLS LAST, order_number asc")) {
                withClue(order) { refused(recipe("$sorted $order LIMIT 10 OFFSET 0")).shouldBeEmpty() }
            }
        }

        "a DISTINCT over a GROUP BY need not select each of the grouped columns" {
            val joined = "FROM lines l JOIN requests r ON r.id = l.request"
            val taken =
                listOf(
                    "SELECT DISTINCT COUNT(*) AS n FROM sales s GROUP BY customer, s.channel",
                    "SELECT DISTINCT s.customer FROM sales s GROUP BY s.customer, s.channel",
                    "SELECT DISTINCT customer + 1 AS k FROM sales GROUP BY customer",
                    "SELECT DISTINCT l.state AS a, r.state AS b $joined GROUP BY l.state, r.state",
                    "WITH a AS (SELECT DISTINCT COUNT(*) AS n FROM sales GROUP BY item)\nSELECT n FROM a",
                )
            for (select in taken) {
                withClue(select) {
                    refused(recipe(select)).shouldBeEmpty()
                    refused(program(select)).shouldBeEmpty()
                }
            }
        }

        "in a WITH and in a subquery too" {
            refused(
                recipe(
                    "WITH a AS (SELECT COUNT(*) AS n FROM sales GROUP BY upper(channel))\nSELECT n FROM a",
                ),
            ) shouldContainExactly listOf("TTRP-SQL-016" to "upper(channel)")
            refused(
                recipe(
                    "SELECT order_number FROM sales\n" +
                        "WHERE customer IN (SELECT customer FROM sales GROUP BY customer, abs(quantity))",
                ),
            ) shouldContainExactly listOf("TTRP-SQL-016" to "abs(quantity)")
            refused(
                recipe(
                    "WITH a AS (SELECT order_number FROM sales ORDER BY order_number DESC LIMIT 10 OFFSET 5)\n" +
                        "SELECT order_number FROM a",
                ),
            ) shouldContainExactly listOf("TTRP-SQL-020" to "OFFSET 5")
        }

        "a recipe sorts only by what its SELECT gives out, by either of its names" {
            fun by(order: String) =
                refused(
                    recipe(
                        "SELECT s.order_number, s.customer AS buyer\n" +
                            "FROM sales s JOIN accounts a ON a.id = s.account ORDER BY $order LIMIT 10",
                    ),
                )
            for (order in listOf("buyer", "s.customer", "customer", "s.customer DESC")) {
                withClue(order) { by(order).shouldBeEmpty() }
            }
            for (order in listOf("a.customer", "quantity", "s.quantity")) {
                withClue(order) { by(order) shouldContainExactly listOf("TTRP-SQL-024" to order) }
            }
        }

        "a grouped SELECT of a recipe reads the grouped columns and aggregates only" {
            val by = "FROM sales GROUP BY customer, item"
            for (item in listOf("customer AS buyer", "abs(customer) AS k", "'web' AS c", "MAX(channel) AS channel")) {
                withClue(item) { refused(recipe("SELECT $item, COUNT(*) AS n $by")).shouldBeEmpty() }
            }
            refused(recipe("SELECT channel, COUNT(*) AS n $by")) shouldContainExactly
                listOf("TTRP-SQL-023" to "channel")
            refused(recipe("SELECT customer, SUM(quantity) * unit_price AS total $by")) shouldContainExactly
                listOf("TTRP-SQL-023" to "unit_price")
        }

        "of two grouped columns with one name each needs a name of its own" {
            val from = "FROM sales s JOIN accounts a ON a.id = s.account GROUP BY s.customer, a.customer"
            refused(recipe("SELECT s.customer AS x, a.customer AS y, COUNT(*) AS n $from")).shouldBeEmpty()
            refused(recipe("SELECT s.customer, a.customer AS y, COUNT(*) AS n $from")).shouldBeEmpty()
            refused(recipe("SELECT s.customer AS x, COUNT(*) AS n $from")) shouldContainExactly
                listOf("TTRP-SQL-022" to "a.customer")
            refused(recipe("SELECT s.customer, a.customer, COUNT(*) AS n $from")) shouldContainExactly
                listOf("TTRP-SQL-022" to "a.customer")
        }

        "of two selected columns with one name too, and their name alone is no key in HAVING" {
            val from = "FROM sales s JOIN accounts a ON a.id = s.account"
            refused(recipe("SELECT s.customer, a.customer $from")) shouldContainExactly
                listOf("TTRP-SQL-022" to "a.customer")
            refused(recipe("SELECT s.customer, s.customer, s.item AS customer $from")) shouldContainExactly
                listOf("TTRP-SQL-022" to "s.item AS customer")
            refused(recipe("SELECT s.customer, a.customer AS other $from ORDER BY a.customer LIMIT 5")).shouldBeEmpty()
            val groups = "SELECT s.customer AS x, a.customer AS y, COUNT(*) AS n $from GROUP BY s.customer, a.customer"
            refused(recipe("$groups HAVING customer > 10")) shouldContainExactly listOf("TTRP-SQL-022" to "customer")
            for (having in listOf("a.customer > 10", "x > 10", "n > 1")) {
                withClue(having) { refused(recipe("$groups HAVING $having")).shouldBeEmpty() }
            }
        }

        "HAVING reads the grouped columns, not another table's column with the name of one" {
            val from = "FROM sales s JOIN accounts a ON a.id = s.account GROUP BY s.customer"
            refused(recipe("SELECT s.customer, COUNT(*) AS n $from HAVING a.customer > 10")) shouldContainExactly
                listOf("TTRP-SQL-023" to "a.customer")
            refused(recipe("SELECT s.customer, COUNT(*) AS n $from HAVING s.customer > 10 AND n > 1")).shouldBeEmpty()
            refused(recipe("SELECT customer FROM sales s GROUP BY s.customer HAVING s.item > 10")) shouldContainExactly
                listOf("TTRP-SQL-023" to "s.item")
        }

        "on each side of a UNION too" {
            val side = "SELECT COUNT(*) AS n FROM sales GROUP BY"
            refused(recipe("$side abs(item) UNION ALL $side abs(customer)")) shouldContainExactly
                listOf("TTRP-SQL-016" to "abs(item)", "TTRP-SQL-016" to "abs(customer)")
        }

        "a column is taken in each way it can be written" {
            for (item in listOf("customer", "s.customer", "\"Customer\"", "(customer)", "customer, s.item")) {
                withClue(item) {
                    refused(recipe("SELECT COUNT(*) AS n FROM sales s GROUP BY $item")).shouldBeEmpty()
                    refused(recipe("SELECT customer, \"Customer\", item FROM sales s ORDER BY $item LIMIT 10"))
                        .shouldBeEmpty()
                }
            }
        }

        "what the messages say to write is taken" {
            refused(
                recipe(
                    "WITH named AS (SELECT upper(channel) AS channel FROM sales)\n" +
                        "SELECT channel, COUNT(*) AS n FROM named GROUP BY channel",
                ),
            ).shouldBeEmpty()
            for (named in listOf("quantity * unit_price AS k", "-quantity AS k", ":as_of - sold_date AS k")) {
                refused(recipe("SELECT order_number, $named FROM sales ORDER BY k LIMIT 10")).shouldBeEmpty()
            }
            refused(
                recipe(
                    "SELECT order_number, quantity, CASE WHEN quantity IS NULL THEN 0 ELSE 1 END AS k\n" +
                        "FROM sales ORDER BY k, quantity LIMIT 10",
                ),
            ).shouldBeEmpty()
        }

        "a program's SQL runs as it is written, so nothing of it is refused" {
            for (item in noColumn) {
                withClue(item) {
                    refused(program("SELECT COUNT(*) AS n FROM sales s GROUP BY $item")).shouldBeEmpty()
                    refused(program("SELECT order_number FROM sales s ORDER BY $item LIMIT 10")).shouldBeEmpty()
                }
            }
            refused(program("$sorted quantity DESC NULLS FIRST LIMIT 10 OFFSET 20")).shouldBeEmpty()
        }
    })
