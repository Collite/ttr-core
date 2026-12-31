// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

/** The table before a decision's `switch` is a variable or an input of the decision, as at the start of a chain. */
class SwitchTableSpec :
    StringSpec({
        fun said(decision: String) =
            RecipeFixtures
                .findings(
                    RecipeFixtures.inline(
                        """
                        key: order.order_number
                        candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                        context big(in orders, out rows) target erp { orders -> filter(value > 100) -> rows }
                        decision v(in orders, in big) { $decision -> switch { go: value > 0  because: "x" } }
                        """.trimIndent(),
                    ),
                ).map { it.id.id to it.message }

        "a variable and an input are tables" {
            assertSoftly {
                for (text in listOf("orders", "late = orders -> filter(value > 7)\nlate")) {
                    withClue(text) { said(text).shouldBeEmpty() }
                }
            }
        }

        "any other name is refused by that name" {
            val texts =
                mapOf(
                    "ordres" to "`ordres` is no variable and no input here",
                    // A part of the recipe that is no input of the decision.
                    "placed" to "`placed` is another container",
                    // `big` is another input. Its rows were taken.
                    "orders.big" to "`orders` has no output `big`",
                )
            assertSoftly {
                for ((text, told) in texts) {
                    withClue(text) { said(text) shouldBe listOf("TTRP-RES-001" to told) }
                }
            }
        }
    })
