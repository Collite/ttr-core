// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.movement

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest

/**
 * A `display` and a `store` outside every container get the rows of a container's output, or the plan refuses the
 * program: nothing runs a step that stands outside.
 */
class RowsForSinksSpec :
    FunSpec({
        val models = MetadataFixtures.erpModelsRoot()

        fun errors(program: String): List<TtrpDiagnostic> {
            val manifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot())
            val text = "uses world \"acme.worlds.dev\"\n\n$program\n"
            return TtrpPipeline(manifest, models).plan(text, "sinks.ttrp").diagnostics.filter {
                it.severity == Severity.ERROR
            }
        }

        /** [program] is refused once, as [id], at the line that is [at], with [words] in the message. */
        fun refused(
            program: String,
            id: String,
            at: String,
            vararg words: String,
        ) {
            val found = errors(program)
            withClue("$program\n---\n" + found.joinToString("\n") { it.render() }) {
                found.map { it.id.id } shouldBe listOf(id)
                // Two lines stand above the program.
                found.single().location.line shouldBe program.lines().indexOf(at) + 3
                for (word in words) found.single().message shouldContain word
            }
        }

        fun passes(program: String) {
            val found = errors(program)
            withClue("$program\n---\n" + found.joinToString("\n") { it.render() }) { found.shouldBeEmpty() }
        }

        val file = "load(files.sales_2026, schema: sales_csv)"
        val table = "load(erp.accounts)"

        /** A container with [outputs] and [body], whose first line loads the sales as `s`. */
        fun few(
            outputs: String,
            vararg body: String,
            engine: String = "polars",
        ) = "container few($outputs) target $engine {\n    s = $file\n" + body.joinToString("") { "    $it\n" } + "}\n"

        for (sink in listOf("display(shown)", "store(files.kept)")) {
            for (step in listOf(file, table, "$file -> filter(amount > 0)")) {
                test("`$step -> $sink` outside every container is refused at its line") {
                    refused("$step -> $sink", "TTRP-MOV-005", "$step -> $sink", "no rows", "outside every container")
                }
            }

            test("a named step outside every container that goes to $sink is refused at the arrow") {
                refused("x = $file\nx -> $sink", "TTRP-MOV-005", "x -> $sink", "outside every container")
            }

            test("a step between a container and $sink is refused at the arrow") {
                val arrow = "few.rows -> filter(region = \"north\") -> $sink"
                refused(
                    few("out rows", "rows = filter(s, amount > 0)") + arrow,
                    "TTRP-MOV-005",
                    arrow,
                    "outside every container",
                )
            }

            test("$sink that nothing leads to is refused") {
                refused(sink, "TTRP-MOV-005", sink, "no rows")
            }

            test("$sink behind an output, in and after a container, passes") {
                passes(few("out rows", "rows = filter(s, amount > 0)") + "few.rows -> $sink")
                passes(
                    few("out rows", "rows = filter(s, amount > 0)", "rows -> $sink") + "few.rows -> display(other)",
                )
            }
        }

        test("every display that gets no rows is named") {
            val found = errors("$file -> display(one)\n$table -> display(two)")
            withClue(found.joinToString("\n") { it.render() }) {
                found.map { it.id.id } shouldBe listOf("TTRP-MOV-005", "TTRP-MOV-005")
                found.map { it.location.line } shouldBe listOf(3, 4)
                found[0].message shouldContain "one"
                found[1].message shouldContain "two"
            }
        }
    })
