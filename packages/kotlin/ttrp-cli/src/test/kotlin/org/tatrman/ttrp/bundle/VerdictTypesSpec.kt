// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import java.nio.file.Files

/**
 * The types of a verdict's columns, for which the service makes a table: each holds every value that the recipe can
 * decide, and none is a text because nobody knew its type. And the columns that a rule set can read.
 */
class VerdictTypesSpec :
    StringSpec({
        val stock = "recipes/release_stock_block"
        val er = "hartland/model/er.ttrm"
        val db = "hartland/model/db.ttrm"
        val operations = "hartland/automation/operations.ttrm"
        val keyAttribute = "def attribute block_id { type: int, isKey: true }"
        val keyColumn = "def column ob_block_id { type: int, isKey: true }"

        /** The key as an attribute of [type] over a column of [column]: a model has the same type for both. */
        fun recipeKey(
            type: String,
            column: String = type,
        ) = arrayOf(
            Triple(er, keyAttribute, keyAttribute.replace("int", type)),
            Triple(db, keyColumn, keyColumn.replace("int", column)),
        )

        /** The verdict's columns in the manifest, after the generated catalog was seen to say the same. */
        fun verdict(b: BundleAssembler.BundleResult): Map<String, String> {
            val schema = b.manifest.recipe!!.verdictSchema
            val catalog = Files.readString(b.dir.resolve("catalog/${schema.entity}.ttrm"))
            return schema.columns.associate { c ->
                catalog shouldContain Regex("def attribute ${c.name} \\{ type: ${c.type}[ ,]")
                c.name to c.type
            }
        }

        fun refused(build: () -> Unit) =
            shouldThrow<BundleAssembler.BundleRefused> { build() }.diagnostics.map { it.id to it.message }

        fun keyed(
            type: String,
            column: String = type,
        ) = HeroProject.build(stock, *recipeKey(type, column))

        /** The recipe over a set that is handed to it, by the types of the set's two columns and of its own key. */
        fun given(
            key: String = "int",
            quantity: String = "int",
            candidates: String = "int",
        ) = HeroProject.build(
            stock,
            *recipeKey(candidates),
            Triple(
                "hartland/$stock.ttrp",
                Files
                    .readString(HeroProject.file("hartland/$stock.ttrp"))
                    .substringAfter("    context missing")
                    .substringBefore("    decision")
                    .let { "    context missing$it" },
                "    context missing given schema handed_lines\n\n",
            ),
            Triple(
                operations,
                "def schema remark_in ",
                "def schema handed_lines { columns: [def column block_id { type: $key }, " +
                    "def column short_quantity { type: $quantity }] }\ndef schema remark_in ",
            ),
        )

        "the key of a verdict has a type that holds each of its values" {
            mapOf(
                "bigint" to "bigint",
                "long" to "bigint",
                "number" to "decimal",
                "money" to "decimal",
                "smallmoney" to "decimal",
                "real" to "decimal",
                "bit" to "bool",
                "datetime2" to "timestamp",
                "smalldatetime" to "timestamp",
                // as they were
                "int" to "int",
                "smallint" to "int",
                "tinyint" to "int",
                "decimal" to "decimal",
                "numeric" to "decimal",
                "float" to "decimal",
                "bool" to "bool",
                "date" to "date",
                "datetime" to "timestamp",
                "timestamp" to "timestamp",
                "text" to "text",
                "nvarchar" to "text",
            ).forEach { (type, said) -> withClue(type) { verdict(keyed(type)).getValue("block_id") shouldBe said } }
        }

        "where the attribute and its column have two types, the key has the column's, for its values are written" {
            verdict(keyed("int", column = "bigint")).getValue("block_id") shouldBe "bigint"
            verdict(keyed("bigint", column = "int")).getValue("block_id") shouldBe "int"
        }

        "a whole number that a rule set sets has 64 bits, and so has its column" {
            val columns = verdict(HeroProject.build(stock))
            columns.getValue("lines_missing") shouldBe "bigint"
            columns.getValue("pieces_short") shouldBe "bigint"
            // What the build itself writes beside it stays as it is.
            columns.getValue("ordinal") shouldBe "int"
            columns.getValue("block_id") shouldBe "int"
        }

        "what a rule set sets besides whole numbers" {
            val columns =
                verdict(
                    HeroProject.build(
                        stock,
                        Triple(
                            "hartland/rules/goods_not_in_stock.ttrp",
                            "    short := sum(missing.short_quantity)\n",
                            "    short := sum(missing.short_quantity)\n    third := n / 3\n    word := \"x\"\n" +
                                "    agreed := substitute_agreed\n",
                        ),
                        Triple(
                            "hartland/rules/goods_not_in_stock.ttrp",
                            "pieces_short := short",
                            "pieces_short := short, a_third := third, a_word := word, was_agreed := agreed",
                        ),
                    ),
                )
            columns.getValue("a_third") shouldBe "decimal"
            columns.getValue("a_word") shouldBe "text"
            columns.getValue("was_agreed") shouldBe "bool"
        }

        "a key of a type that no column has is an error that names it" {
            for (type in listOf("time", "object", "geography")) {
                withClue(type) {
                    refused { keyed(type, column = "int") }.map { it.second } shouldContain
                        "the key `block_id` has the type `$type`, which a recipe does not take"
                }
            }
        }

        "a rule set reads a whole number of any width" {
            for (type in listOf("bigint", "long", "int", "smallint", "tinyint")) {
                withClue(type) { verdict(given(quantity = type)).getValue("pieces_short") shouldBe "bigint" }
            }
            for (type in listOf("money", "real", "numeric", "text")) {
                withClue(type) {
                    val said = refused { given(quantity = type) }.single()
                    said.first shouldBe TtrpDiagnosticId.REC_103
                    said.second shouldContain "is int, and it is given "
                    // A type that is only a name is told without digits; what to write stands behind it.
                    said.second.substringBefore(';') shouldNotContain "("
                }
            }
        }

        "whole numbers of two widths are the same key, and a text beside one is not" {
            for (type in listOf("bigint", "long", "int", "smallint")) {
                withClue(type) { verdict(given(key = type)).getValue("block_id") shouldBe "int" }
            }
            verdict(given(key = "int", candidates = "bigint")).getValue("block_id") shouldBe "bigint"
            val others = listOf("text" to "int", "money" to "int", "real" to "int", "nvarchar" to "bigint")
            for ((type, candidates) in others) {
                withClue("$type beside $candidates") {
                    refused { given(key = type, candidates = candidates) }.map { it.first } shouldContain
                        TtrpDiagnosticId.REC_106
                }
            }
        }
    })
