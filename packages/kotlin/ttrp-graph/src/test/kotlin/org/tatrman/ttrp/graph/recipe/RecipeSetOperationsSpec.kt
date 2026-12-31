// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

/** A recipe's statement has no union, intersect or except yet, and the recipe's check says so with the place. */
class RecipeSetOperationsSpec :
    StringSpec({
        val q = "\"\"\""

        fun found(body: String) =
            RecipeFixtures
                .findings(
                    RecipeFixtures.inline(
                        """
                        key: order.order_number
                        candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                        context c(in orders, out rows) target erp $body
                        decision v(in orders) { orders -> switch { go: value > 0  because: "x" } }
                        """.trimIndent(),
                    ),
                ).filter { it.id == TtrpDiagnosticId.CAP_006 }

        fun flow(text: String) =
            "{\na = orders -> filter(value > 100)\nb = orders -> filter(value < 10)\n$text -> rows\n}"

        "each of them is refused, in every language of a recipe" {
            val ways =
                mapOf(
                    "union" to "give each table a context of its own",
                    "intersect" to "join the other table with `kind: semi`, in SQL `IN (SELECT …)`",
                    // One NULL in the inner column, and a `NOT IN` gives no row at all.
                    "except" to
                        "join the other table with `kind: anti`; " +
                        "in SQL `NOT IN (SELECT …)`, where the inner column is never NULL",
                )
            val sides = "SELECT o.order_number FROM orders o"
            val texts =
                mapOf(
                    flow("union(a, b)") to "union",
                    flow("a -> union(b)") to "union",
                    flow("a -> intersect(b)") to "intersect",
                    flow("except(left: a, right: b)") to "except",
                    "${q}sql\n$sides UNION ALL $sides\n$q" to "union",
                    "${q}sql\n$sides UNION $sides\n$q" to "union",
                    "${q}sql\n$sides INTERSECT $sides\n$q" to "intersect",
                    "${q}sql\n$sides EXCEPT $sides\n$q" to "except",
                    "${q}ttrb\nAppend orders with orders.\nSend that to output rows.\n$q" to "union",
                    "${q}pandas\norders.union(orders.filter(value > 1))\n$q" to "union",
                )
            assertSoftly {
                for ((text, name) in texts) {
                    withClue(text) {
                        found(text).map { it.message to it.suggestedAlternative } shouldBe
                            listOf("`$name` does not run in a recipe yet" to ways.getValue(name))
                    }
                }
                found(flow("a -> filter(value > 200)")).shouldBeEmpty()
            }
        }

        "the place is that of the operation" {
            found(flow("union(a, b)")).single().location.let { it.line to it.column } shouldBe (11 to 0)
        }
    })
