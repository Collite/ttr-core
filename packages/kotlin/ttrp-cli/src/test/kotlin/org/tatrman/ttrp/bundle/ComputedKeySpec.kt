// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/** The type that a verdict's key has where the candidates compute it. */
class ComputedKeySpec :
    StringSpec({
        val stock = "recipes/release_stock_block"
        val attribute = "def attribute block_id { type: int, isKey: true }"

        /** The recipe whose key is [key], over a model where the attribute `block_id` is a [type]. */
        fun keyed(
            key: String,
            type: String,
        ) = HeroProject.build(
            stock,
            Triple("hartland/model/er.ttrm", attribute, attribute.replace("int", type)),
            Triple("hartland/$stock.ttrp", "SELECT b.block_id, b.order", "SELECT $key AS block_id, b.order"),
        )

        fun typeOf(
            key: String,
            type: String,
        ) = keyed(key, type)
            .manifest.recipe!!
            .verdictSchema.columns
            .single { it.name == "block_id" }
            .type

        val sums =
            listOf("b.block_id * 10", "b.block_id + 1", "-b.block_id", "coalesce(b.block_id, 0)", "abs(b.block_id)")

        "a key computed over a whole number of 64 bits has 64 bits" {
            for (key in sums) {
                for (type in listOf("bigint", "long")) {
                    withClue("$key, $type") { typeOf(key, type) shouldBe "bigint" }
                }
            }
            withClue("the wider one is the second") {
                typeOf("CASE WHEN b.state = 'x' THEN 0 ELSE b.block_id END", "bigint") shouldBe "bigint"
                typeOf("coalesce(b.order_number, b.block_id)", "bigint") shouldBe "bigint"
            }
        }

        "a key computed over a smaller whole number stays what it was" {
            for (key in sums) {
                for (type in listOf("int", "smallint", "tinyint")) {
                    withClue("$key, $type") { typeOf(key, type) shouldBe "int" }
                }
            }
        }

        "a key by a function whose type is known has that type" {
            typeOf("upper(b.state)", "int") shouldBe "text"
            typeOf("length(b.state)", "int") shouldBe "int"
        }

        "a key by a function that nobody knows is an error that asks for a cast" {
            for (key in listOf("reverse(b.state)", "coalesce(ascii(b.state), 0)", "nullif(ascii(b.state), 0)")) {
                val said =
                    shouldThrow<BundleAssembler.BundleRefused> { keyed(key, "int") }
                        .diagnostics
                        .map { it.message }
                withClue("$key: $said") {
                    said.single() shouldContain "`block_id`"
                    // Most functions that nobody knows give text, so that one stands first.
                    said.single() shouldContain "`cast(… as text)`, or `as int`"
                }
            }
            typeOf("CAST(reverse(b.state) AS text)", "int") shouldBe "text"
        }
    })
