// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeUnique
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Between two containers stands a file. Every file that a script reads is written, by one script alone, and its name
 * says whose rows it has. The rows themselves are compared in [HandedOverRowsLiveTest].
 */
class HandedOverFilesTest :
    FunSpec({
        fun staged(program: String) = HandOverPrograms.Staged(HandOverPrograms.build(program).dir)

        val programs =
            mapOf(
                "two sources" to HandOverPrograms.twoSources,
                "a flow form" to HandOverPrograms.flowForm,
                "both forms" to HandOverPrograms.bothForms,
                "one source" to HandOverPrograms.oneSource,
                "two stores" to HandOverPrograms.twoStores,
            )

        for ((name, program) in programs) {
            test("$name: each file has one writer, and each file that is read is written") {
                val files = staged(program)
                withClue(files.scripts.entries.joinToString("\n") { "--- ${it.key}\n${it.value}" }) {
                    files.written.map { it.second }.shouldBeUnique()
                    files.written.map { it.second } shouldContainAll files.read.map { it.second }
                }
            }

            test("$name: no script asks for a row that is nobody's") {
                staged(program).scripts.values.forEach { it shouldNotContain "SELECT 1\"" }
            }
        }

        test("two inputs of one name read two files") {
            staged(HandOverPrograms.twoSources).read shouldContainExactlyInAnyOrder
                listOf("a.py" to "staging/a.in.t.arrow", "b.py" to "staging/b.in.t.arrow")
        }

        test("a container in the flow form writes the file of the input that it feeds") {
            staged(HandOverPrograms.flowForm).written shouldBe listOf("first.py" to "staging/second.in.t.arrow")
        }

        test("two stored outputs of one name are two files") {
            staged(HandOverPrograms.twoStores).written.map { it.second } shouldContainExactlyInAnyOrder
                listOf(
                    "staging/left_part.out.kept.arrow",
                    "staging/right_part.in.t.arrow",
                    "staging/right_part.out.kept.arrow",
                )
        }

        test("a table that a container on Polars loads is never the rows of another container") {
            val files = staged(HandOverPrograms.ownTable)
            files.read.filter { it.first == "b.py" }.map { it.second } shouldContainExactlyInAnyOrder
                listOf("staging/b.in.t.arrow", "staging/accounts.arrow")
            files.written.map { it.second } shouldNotContain "staging/accounts.arrow"
        }

        test("two containers that read a value of the model read a file each") {
            val files = HandOverPrograms.Staged(twoValues().dir)
            files.read.filter { "mdstage" in it.second } shouldContainExactlyInAnyOrder
                listOf("one.py" to "staging/one.in.mdstage.arrow", "two.py" to "staging/two.in.mdstage.arrow")
            files.written.map { it.second }.shouldBeUnique()
        }

        test("an input that the author calls like the one of the model's values keeps its own rows") {
            val text =
                """
                uses world "acme.worlds.dev"

                container prep(out part) target erp_pg ""${'"'}sql
                select 1 as amount
                ""${'"'}

                container one(in mdstage, out result) target polars {
                    result = mdstage -> calc { net = plan.name.Kaufland.month.6.net }
                }

                prep.part -> one.mdstage
                one.result -> display(one)
                """.trimIndent()
            val files = HandOverPrograms.Staged(built(text).dir)
            files.read shouldContainExactlyInAnyOrder
                listOf("one.py" to "staging/one.in.mdstage.arrow", "one.py" to "staging/one.in.mdstage_2.arrow")
            files.written.map { it.second } shouldContainExactlyInAnyOrder files.read.map { it.second }
        }
    }) {
    companion object {
        private val project = Paths.get("src/test/resources/fixtures/md-project")

        /** `md-two.ttrp`: two containers on Polars, each with a value of the model of its own. */
        fun twoValues() = built(Files.readString(project.resolve("md-two.ttrp")))

        private fun built(text: String): BundleAssembler.BundleResult =
            BundleAssembler("1.0.0").build(
                source = text,
                fileName = "md-two.ttrp",
                pipelineManifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = project),
                modelsRoot = project.resolve("models"),
                outDir = Files.createTempDirectory("ttrp-md-two"),
            )
    }
}
