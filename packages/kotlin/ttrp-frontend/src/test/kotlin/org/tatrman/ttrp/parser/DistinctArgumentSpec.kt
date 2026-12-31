// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.parser

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

/** `distinct` compares whole rows: a column written to it is an error and not left out (TTRP-PRS-011). */
class DistinctArgumentSpec :
    StringSpec({
        fun found(source: String) = TtrpParser.parseString("$source\n", "d.ttrp").diagnostics

        fun recipe(chain: String) =
            """
            recipe {
                key: order.order_number
                candidates orders(out rows) target erp { load(er.entity.order) -> rows }
                context found(out rows) target erp { $chain -> rows }
                decision verdict(in orders) { orders -> switch { release: true } }
            }
            """.trimIndent()

        val refused =
            listOf(
                "distinct(customer)",
                "distinct(customer, state)",
                "distinct(by: customer)",
                "distinct { group by customer }",
            )

        "a column is refused in a program, on every engine, and in a recipe" {
            for (op in refused) {
                val texts =
                    listOf(
                        "container c(out o) target erp_pg { load(files.sales) -> $op -> o }",
                        "container c(out o) target polars { load(files.sales) -> $op -> o }",
                        "x = raw -> $op",
                        recipe("load(er.entity.order) -> $op"),
                    )
                for (text in texts) {
                    withClue(text) { found(text).map { it.id.id } shouldContainExactly listOf("TTRP-PRS-011") }
                }
            }
        }

        "the error stands at the first argument" {
            found("x = raw -> distinct(customer, state)").single().location.column shouldBe 20
        }

        "at the head of a chain the first argument is the source, and only that" {
            found("x = distinct(raw)").shouldBeEmpty()
            found("x = distinct(raw, customer)").map { it.id.id } shouldContainExactly listOf("TTRP-PRS-011")
        }

        "what the message says to write is taken" {
            val ways =
                listOf(
                    "distinct()",
                    "select(customer) -> distinct()",
                    "aggregate { group by customer, largest = max(amount) }",
                )
            for (way in ways) {
                withClue(way) {
                    found("x = raw -> $way").shouldBeEmpty()
                    found(recipe("load(er.entity.order) -> $way")).shouldBeEmpty()
                }
            }
        }
    })
