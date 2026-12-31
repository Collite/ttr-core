// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.tatrman.ttrp.parser.TtrpParser

/**
 * A recipe's SQL is compiled from its graph, and the graph groups and sorts by the names of columns, upwards and with
 * empty values last. So a `GROUP BY` or `ORDER BY` item that is no column is refused at its place, and so are `DESC`,
 * `NULLS FIRST` and `OFFSET`. A program's SQL runs as it is written, so nothing of it is.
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

        "a recipe is not sorted downwards, nor with the empty values first" {
            refused(recipe("$sorted quantity DESC LIMIT 10")) shouldContainExactly listOf("TTRP-SQL-018" to "DESC")
            refused(recipe("$sorted quantity NULLS FIRST LIMIT 10")) shouldContainExactly
                listOf("TTRP-SQL-019" to "NULLS FIRST")
            refused(
                recipe("$sorted quantity, order_number desc nulls\n  first, abs(quantity) DESC NULLS LAST LIMIT 10"),
            ) shouldContainExactly
                listOf(
                    "TTRP-SQL-018" to "desc",
                    "TTRP-SQL-019" to "nulls\n  first",
                    "TTRP-SQL-017" to "abs(quantity)",
                    "TTRP-SQL-018" to "DESC",
                )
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

        "a DISTINCT over a GROUP BY selects each of the grouped columns" {
            val joined = "FROM lines l JOIN requests r ON r.id = l.request"
            val lost =
                mapOf(
                    "SELECT DISTINCT COUNT(*) AS n FROM sales s GROUP BY customer, s.channel" to
                        listOf("customer", "s.channel"),
                    "SELECT DISTINCT s.customer FROM sales s GROUP BY s.customer, s.channel" to listOf("s.channel"),
                    "SELECT DISTINCT customer + 1 AS k FROM sales GROUP BY customer" to listOf("customer"),
                    "SELECT DISTINCT l.state $joined GROUP BY l.state, r.state" to listOf("r.state"),
                    "SELECT DISTINCT state $joined GROUP BY l.state, r.state" to listOf("l.state", "r.state"),
                    "SELECT DISTINCT r.state $joined GROUP BY l.state" to listOf("l.state"),
                    "WITH a AS (SELECT DISTINCT COUNT(*) AS n FROM sales GROUP BY item)\nSELECT n FROM a" to
                        listOf("item"),
                )
            for ((select, keys) in lost) {
                withClue(select) {
                    refused(recipe(select)) shouldContainExactly keys.map { "TTRP-SQL-021" to it }
                    refused(program(select)).shouldBeEmpty()
                    refused(recipe(select.replace("DISTINCT ", ""))).shouldBeEmpty()
                }
            }
            val taken =
                listOf(
                    "SELECT DISTINCT customer, s.channel, COUNT(*) AS n FROM sales s GROUP BY s.customer, channel",
                    "SELECT DISTINCT s.customer AS who FROM sales s GROUP BY s.customer",
                    "SELECT DISTINCT l.state AS a, r.state AS b $joined GROUP BY l.state, r.state",
                    "SELECT DISTINCT COUNT(*) AS n FROM sales",
                    "WITH g AS (SELECT customer, COUNT(*) AS n FROM sales GROUP BY customer)\nSELECT DISTINCT n FROM g",
                )
            for (select in taken) {
                withClue(select) { refused(recipe(select)).shouldBeEmpty() }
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
            ) shouldContainExactly listOf("TTRP-SQL-018" to "DESC", "TTRP-SQL-020" to "OFFSET 5")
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
                    refused(recipe("SELECT customer, item FROM sales s ORDER BY $item LIMIT 10")).shouldBeEmpty()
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
