// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

/** An expression in a `sort` or a `select` has no name there, so it is an error and not left out. */
class UnnamedValueSpec :
    StringSpec({
        fun errors(op: String) =
            ResolutionFixtures
                .checker()
                .check(
                    "container c target polars {\n" +
                        "    s = load(files.raw, schema: { customer: string, a: integer, b: integer })\n" +
                        "    s = s -> $op\n}\n",
                    "unnamed.ttrp",
                ).errors

        "a key that is an expression is refused, wherever it stands among the keys" {
            for (op in listOf("sort(a - b)", "sort(customer, a - b)", "sort(-a)")) {
                withClue(op) { errors(op).map { it.id.id } shouldContainExactly listOf("TTRP-EXP-002") }
            }
        }

        "an expression without a name is refused in a select, also beside a column" {
            for (op in listOf("select(a - b)", "select(customer, a - b)", "select(customer, upper(customer))")) {
                withClue(op) { errors(op).map { it.id.id } shouldContainExactly listOf("TTRP-EXP-004") }
            }
        }

        "each of them is an error of its own, at its place" {
            val found = errors("select(a - b, customer, a + b)")
            found.map { it.id.id } shouldContainExactly listOf("TTRP-EXP-004", "TTRP-EXP-004")
            found.map { it.location.line } shouldBe listOf(3, 3)
            found.map { it.location.column } shouldBe listOf(20, 37)
        }

        "what the messages say to write is taken" {
            for (op in listOf("calc { k = a - b } -> sort(k)", "select(short = a - b)", "select(customer, a)")) {
                withClue(op) { errors(op).shouldBeEmpty() }
            }
        }
    })
