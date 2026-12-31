// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.tatrman.ttrp.parser.TtrpParser

/**
 * A recipe's SQL is compiled from its graph, and the graph groups and sorts by the names of columns. So a `GROUP BY` or
 * `ORDER BY` item that is no column is refused at its place. A program's SQL runs as it is written, so it is not.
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
                refused(
                    recipe("SELECT order_number FROM sales s ORDER BY $item DESC NULLS LAST LIMIT 10"),
                ) shouldContainExactly listOf("TTRP-SQL-017" to item)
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
        }

        "a column is taken in each way it can be written" {
            for (item in listOf("customer", "s.customer", "\"Customer\"", "(customer)", "customer, s.item")) {
                withClue(item) {
                    refused(recipe("SELECT COUNT(*) AS n FROM sales s GROUP BY $item")).shouldBeEmpty()
                    refused(recipe("SELECT customer, item FROM sales s ORDER BY $item LIMIT 10")).shouldBeEmpty()
                }
            }
        }

        "what the two messages say to write is taken" {
            refused(
                recipe(
                    "WITH named AS (SELECT upper(channel) AS channel FROM sales)\n" +
                        "SELECT channel, COUNT(*) AS n FROM named GROUP BY channel",
                ),
            ).shouldBeEmpty()
            refused(
                recipe("SELECT order_number, quantity * unit_price AS value FROM sales ORDER BY value LIMIT 10"),
            ).shouldBeEmpty()
        }

        "a program's SQL runs as it is written, so nothing of it is refused" {
            for (item in noColumn) {
                withClue(item) {
                    refused(program("SELECT COUNT(*) AS n FROM sales s GROUP BY $item")).shouldBeEmpty()
                    refused(program("SELECT order_number FROM sales s ORDER BY $item LIMIT 10")).shouldBeEmpty()
                }
            }
        }
    })
