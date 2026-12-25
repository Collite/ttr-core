// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** A recipe takes no rule set that has an error in its text or is written twice, and says so; nor does what decides by it. */
class BrokenRuleSetSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val fixtures = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val ttr = "rules/comment_block.ttrp"
        val yaml = "rules/comment_block.ttrp.yaml"
        val recipe = "recipes/release_comment_block.ttrp"

        /** The hero project in TTR, its rule set `comment_block` in the forms [forms]. */
        fun project(vararg forms: String): Path {
            val dir = Files.createTempDirectory("rules")
            fixtures.resolve("hero").toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "[ttrp]\nworld = \"hartland.worlds.hero\"\n")
            if (ttr !in forms) Files.delete(dir.resolve("hartland/$ttr"))
            if (yaml in forms) {
                Files.copy(fixtures.resolve("hero-yaml/hartland/$yaml"), dir.resolve("hartland/$yaml"))
            }
            return dir.resolve("hartland")
        }

        fun findings(
            hartland: Path,
            file: String,
        ): List<String> {
            val path = hartland.resolve(file)
            val dir = hartland.parent
            return TtrpPipeline(TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir), dir)
                .plan(Files.readString(path), path.toString())
                .diagnostics
                .filter { it.severity == Severity.ERROR }
                .map { "${it.id.id} ${it.message.replace("$hartland/", "")}" }
        }

        fun change(
            file: Path,
            before: String,
            after: String,
        ) {
            val text = Files.readString(file)
            check(text.split(before).size == 2) { "$before is not once in $file" }
            Files.writeString(file, text.replace(before, after))
        }

        fun slip(
            form: String,
            before: String,
            after: String,
        ) = "$form with ${after.lines().first().trim()} is not used" {
            val hartland = project(form)
            findings(hartland, recipe).shouldBeEmpty()
            change(hartland.resolve(form), before, after)
            findings(hartland, form).isNotEmpty() shouldBe true
            findings(hartland, recipe) shouldBe
                listOf("TTRP-REC-100 the rule set `comment_block` has an error of its own, in $form")
            findings(hartland, "workflows/release_blocked_order.ttrp") shouldBe
                listOf("TTRP-WF-006 the recipe `release_comment_block` has an error of its own, in $recipe")
        }
        slip(yaml, "['-', '-', 'true', '-']", "['-', '-', True, '-']")
        slip(yaml, "['-', '-', 'true', '-']", "['-', '- -', 'true', '-']")
        slip(yaml, "['\"active\"', '-', '-', 'true']", "['\"active', '-', '-', 'true']")
        slip(yaml, "then: hand_over\n      because: a remark", "then: 1\n      because: a remark")
        slip(yaml, "then: keep", "than: keep")
        slip(yaml, "because: the customer asks to wait", "because: 12")
        slip(yaml, "because: the customer asks to wait", "becuase: the customer asks to wait")
        slip(
            yaml,
            "def schema remark:",
            "rules second: {if: [{if: true, then: a}], else: {then: b}}\ndef schema remark:",
        )
        slip(yaml, "rules comment_block:\n", "rules comment_block:\n  note: a word\n")
        slip(ttr, "case -; -; true ", "case -; -; true; ")
        slip(
            ttr,
            "keep       because \"the customer asks to wait\"",
            "keep       becuase \"the customer asks to wait\"",
        )
        slip(ttr, "mode: first", "mode first")

        for (forms in listOf(listOf(ttr, yaml), listOf(yaml, ttr))) {
            "a rule set in both forms is not used, whichever is changed: ${forms.first()}" {
                val hartland = project(*forms.toTypedArray())
                change(hartland.resolve(forms.first()), "could not be read", "was not read")
                findings(hartland, recipe) shouldBe
                    listOf("TTRP-REC-100 the rule set `comment_block` is written twice, in $ttr and in $yaml")
            }
        }

        "a rule set written twice in one document is not used" {
            val hartland = project(ttr)
            val file = hartland.resolve(ttr)
            Files.writeString(
                file,
                Files.readString(file) + "\nrules comment_block() { if true then release else keep }\n",
            )
            findings(hartland, recipe) shouldBe
                listOf("TTRP-REC-100 the rule set `comment_block` is written twice, in $ttr")
        }

        "a recipe that is written twice is not used by a workflow, in whatever folders and forms" {
            for ((from, to) in listOf(
                "hero/hartland/$recipe" to "old/release_comment_block.ttrp",
                "hero-yaml/hartland/$recipe.yaml" to "old/release_comment_block.ttrp.yaml",
            )) {
                val hartland = project(ttr)
                Files.createDirectories(hartland.resolve("old"))
                Files.copy(fixtures.resolve(from), hartland.resolve(to))
                findings(hartland, "workflows/release_blocked_order.ttrp") shouldBe
                    listOf("TTRP-WF-006 the recipe `release_comment_block` is written twice, in $to and in $recipe")
            }
        }

        "a rule set that uses one with an error in its text is not used either" {
            val hartland = project(yaml)
            Files.writeString(
                hartland.resolve("rules/outer.ttrp"),
                "rules outer(a: bool) {\n    inner := inner_one(a: a)\n    if inner.route = \"x\" then x else y\n}\n",
            )
            Files.writeString(
                hartland.resolve("rules/inner_one.ttrp.yaml"),
                "rules inner_one:\n  inputs: {a: bool}\n  if: [{if: a, then: x, becuase: z}]\n  else: {then: y}\n",
            )
            withClue("outer") {
                findings(hartland, "rules/outer.ttrp") shouldBe
                    listOf("TTRP-RUL-019 `inner_one` does not pass its checks — see rules/inner_one.ttrp.yaml:1")
            }
        }
    })
