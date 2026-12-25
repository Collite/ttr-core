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

        for ((form, what, before, after) in listOf(
            listOf(yaml, "a tab", "  inputs:", "\tinputs:"),
            listOf(yaml, "a second document", "def schema remark:", "a: 1\n---\ndef schema remark:"),
            listOf(
                ttr,
                "a head that does not parse",
                "rules comment_block(state: text,",
                "rules comment_block(state text,",
            ),
        )) {
            "a rule set in both forms is not used when one cannot be read: $what in $form" {
                val hartland = project(ttr, yaml)
                change(hartland.resolve(form), before, after)
                val twice = "TTRP-REC-100 the rule set `comment_block` is written twice, in "
                val other = if (form == ttr) yaml else ttr
                findings(hartland, recipe) shouldBe listOf("$twice$other and in $form")
                findings(hartland, "workflows/release_blocked_order.ttrp") shouldBe
                    listOf("TTRP-WF-006 the recipe `release_comment_block` has an error of its own, in $recipe")
                // Also in another folder, under another name.
                Files.createDirectories(hartland.resolve("old"))
                val moved = "old/kept" + form.removePrefix("rules/comment_block")
                Files.move(hartland.resolve(form), hartland.resolve(moved))
                findings(hartland, recipe) shouldBe listOf("$twice$other and in $moved")
                findings(hartland, other) shouldBe
                    listOf("TTRP-RUL-001 the rule set `comment_block` is also written in $moved")
            }
        }

        "the other form beside a rule set counts, whatever it holds" {
            val hartland = project(ttr)
            Files.writeString(hartland.resolve(yaml), "rulez comment_block: {}\n# rules\n")
            findings(hartland, recipe) shouldBe
                listOf("TTRP-REC-100 the rule set `comment_block` is written twice, in $ttr and in $yaml")
        }

        "a rule set that another one uses is written twice, once so that it cannot be read" {
            val hartland = project(ttr)
            Files.writeString(
                hartland.resolve("rules/block_state.ttrp.yaml"),
                "rules block_state:\n\tswitch: [state]\n",
            )
            findings(hartland, ttr) shouldBe
                listOf("TTRP-RUL-019 `block_state` does not pass its checks — see rules/block_state.ttrp:3")
            findings(hartland, recipe) shouldBe
                listOf("TTRP-REC-100 the rule set `comment_block` has an error of its own, in $ttr")
        }

        "a file that cannot be read and only uses the rule set, or has another, is no second one" {
            val hartland = project(ttr)
            Files.createDirectories(hartland.resolve("old"))
            Files.writeString(
                hartland.resolve("old/comment_block.ttrp"),
                "recipe {{\n    decide rules comment_block(\n",
            )
            Files.writeString(hartland.resolve("old/a.ttrp.yaml"), "rules comment_block_2:\n\tinputs: {}\n")
            Files.writeString(hartland.resolve("old/b.ttrp.yaml"), "# rules comment_block:\nrules b:\n\tinputs: {}\n")
            findings(hartland, recipe).shouldBeEmpty()
        }

        "a recipe is written twice, once so that it cannot be read" {
            val hartland = project(ttr)
            val from = fixtures.resolve("hero-yaml/hartland/$recipe.yaml")
            val to = "old/release_comment_block.ttrp.yaml"
            Files.createDirectories(hartland.resolve("old"))
            Files.writeString(hartland.resolve(to), Files.readString(from) + "\tx: 1\n")
            findings(hartland, "workflows/release_blocked_order.ttrp") shouldBe
                listOf("TTRP-WF-006 the recipe `release_comment_block` is written twice, in $to and in $recipe")
        }

        "a name that goes on is another name" {
            val accent = String(Character.toChars(0x30C))
            for ((next, isSame) in listOf("č", "α", accent, "2", "_", "-b").map { it to false } + (" " to true)) {
                val hartland = project(ttr)
                Files.createDirectories(hartland.resolve("old"))
                val text = "rules comment_block$next: {}\n---\n"
                for (file in listOf(
                    "old/other.ttrp.yaml",
                    "old/other.ttrp",
                )) {
                    Files.writeString(hartland.resolve(file), text)
                }
                withClue(next) { findings(hartland, recipe).isEmpty() shouldBe !isSame }
            }
        }

        "a rule set after a byte order mark counts" {
            val hartland = project(ttr)
            Files.createDirectories(hartland.resolve("old"))
            val text = String(Character.toChars(0xFEFF)) + "rules comment_block:\n\tinputs: {}\n"
            Files.writeString(hartland.resolve("old/other.ttrp.yaml"), text)
            findings(hartland, recipe) shouldBe
                listOf("TTRP-REC-100 the rule set `comment_block` is written twice, in $ttr and in old/other.ttrp.yaml")
        }

        "a workflow that another one runs is written twice, once so that it cannot be read" {
            val hartland = project(ttr)
            val sound = "workflows/format_release.ttrp"
            Files.createDirectories(hartland.resolve("old"))
            for (broken in listOf("old/kept.ttrp.yaml", "old/kept.ttrp")) {
                Files.writeString(hartland.resolve(broken), "workflow format_release:\n\tsteps: []\n")
                withClue(broken) {
                    findings(hartland, "workflows/release_blocked_order.ttrp") shouldBe
                        listOf("TTRP-WF-007 the workflow `format_release` is written twice, in $sound and in $broken")
                    findings(hartland, sound) shouldBe
                        listOf("TTRP-WF-001 the workflow `format_release` is also written in $broken")
                }
                Files.writeString(hartland.resolve(broken), "workflow format_release_2:\n\tsteps: []\n")
                findings(hartland, "workflows/release_blocked_order.ttrp").shouldBeEmpty()
                Files.delete(hartland.resolve(broken))
            }
        }

        "a cell that cannot be read brings no second finding, in a table of any mode" {
            for (table in listOf(
                "mode: first\n  cases:\n    - {case: ['\"x'], then: x}\n    - {case: ['-'], then: y}",
                "mode: first\n  cases:\n    - {case: [True], then: x}\n    - {case: ['-'], then: y}",
                "mode: exclusive\n  cases:\n    - {case: [True], then: x}\n    - {case: ['false'], then: y}",
            )) {
                val hartland = project(ttr)
                val file = hartland.resolve("rules/cells.ttrp.yaml")
                Files.writeString(
                    file,
                    "rules cells:\n  inputs: {b: bool}\n  values: {a: 'coalesce(b, false)'}\n  switch: [a]\n  $table\n",
                )
                val dir = hartland.parent
                withClue(table) {
                    TtrpPipeline(TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir), dir)
                        .plan(Files.readString(file), file.toString())
                        .diagnostics
                        .map { it.id.id }
                        .distinct() shouldBe listOf("TTRP-PRS-001")
                }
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
