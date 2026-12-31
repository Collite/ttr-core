// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/**
 * The type of a `def parameter` where one text is built alone: what the checks of the model say is not read there, so
 * the recipe that lists the parameter is refused.
 */
class RecipeParameterTypeSpec :
    StringSpec({
        val right =
            mapOf(
                "decimal" to "0.5",
                "int" to "3",
                "text" to "\"x\"",
                "date" to "\"2026-01-31\"",
                "days" to "30",
                "working_days" to "5",
                "bool" to "true",
            )
        val wrong =
            listOf(
                "bigint",
                "money",
                "decimla",
                "Decimal",
                "integer",
                "boolean",
                "timestamp",
                "datetime",
                "varchar",
                "object",
            )

        /** The model of the recipes with a parameter of each type, and with two that leave something out. */
        val pipeline by lazy {
            val dir = Files.createTempDirectory("recipes-with-parameters")
            RecipeFixtures.root
                .resolve("model")
                .toFile()
                .copyRecursively(dir.resolve("model").toFile())
            Files.copy(RecipeFixtures.root.resolve("rule_sets.ttrp"), dir.resolve("rule_sets.ttrp"))
            val definitions =
                right.map { (type, value) -> "def parameter right_$type { type: $type, value: $value }" } +
                    wrong.mapIndexed { i, type -> "def parameter wrong_$i { type: $type, value: 5 }" } +
                    "def parameter no_type { value: 5 }" +
                    "def parameter no_value { type: int }"
            Files.writeString(
                dir.resolve("model/hartland/automation/typed_parameters.ttrm"),
                "package hartland.automation\nmodel automation\n\n${definitions.joinToString("\n")}\n",
            )
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }

        /** A recipe that lists [parameter] in its line 6; [rows] is what stands before the decision's `switch`. */
        fun recipe(
            parameter: String,
            condition: String = "value > 0",
            because: String = "over the limit",
            rows: String = "orders",
        ) = """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: order.order_number
                parameters: [$parameter]
                candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                decision v(in orders) { $rows -> switch { go: $condition  because: "$because" } }
            }
            """.trimIndent()

        /** The recipe whose decision names a rule set that takes [parameter]. */
        fun ruled(parameter: String): String {
            val text = Files.readString(RecipeFixtures.root.resolve("ruled-order.ttrp"))
            val changed =
                text
                    .replace("parameters: [tolerance]", "parameters: [$parameter]")
                    .replace("tolerance: :tolerance", "tolerance: :$parameter")
            check(changed.split(parameter).size == 3) { changed }
            return changed
        }

        fun said(text: String): List<String> =
            RecipeFixtures.findings(pipeline.plan(text, "typed.ttrp")).map {
                "${it.id.id} ${it.location.line} ${it.message}"
            }

        fun refusal(
            i: Int,
            line: Int = 6,
        ) = "TTRP-REC-021 $line the parameter `wrong_$i` is `${wrong[i]}`, and the type of a parameter is one of " +
            "`decimal`, `int`, `text`, `date`, `days`, `working_days`, `bool`"

        "a parameter of each of the seven types builds" {
            for (type in right.keys) {
                withClue(type) {
                    val r = pipeline.plan(recipe("right_$type", because = "over {right_$type}"), "typed.ttrp")
                    RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
                    r.ok shouldBe true
                }
            }
        }

        "any other word is an error, once, wherever the recipe reads the parameter" {
            for (i in wrong.indices) {
                val name = "wrong_$i"
                for (text in listOf(
                    recipe(name, because = "over {$name}"),
                    recipe(name, condition = "value > :$name"),
                    recipe(name, rows = "x = orders -> filter(placed_date >= :as_of - days(:$name))  x"),
                    recipe(name, rows = "x = orders -> filter(placed_date >= :as_of - :$name)  x"),
                    recipe(name),
                )) {
                    withClue(text) { said(text) shouldContainExactly listOf(refusal(i)) }
                }
            }
        }

        "a rule set that takes such a parameter says nothing more of it" {
            val line = ruled("wrong_0").lines().indexOfFirst { "parameters:" in it } + 1
            for (i in wrong.indices) {
                withClue(wrong[i]) { said(ruled("wrong_$i")) shouldContainExactly listOf(refusal(i, line)) }
            }
            said(ruled("no_type")) shouldContainExactly
                listOf("TTRP-REC-021 $line the parameter `no_type` has no type")
        }

        "a parameter without a type or without a value is an error" {
            said(recipe("no_type", condition = "value > :no_type")) shouldContainExactly
                listOf("TTRP-REC-021 6 the parameter `no_type` has no type")
            said(recipe("no_value", condition = "value > :no_value")) shouldContainExactly
                listOf("TTRP-REC-021 6 the parameter `no_value` has no value")
        }

        "a parameter that the recipe does not list is no matter of its build" {
            said(recipe("")).shouldBeEmpty()
        }
    })
