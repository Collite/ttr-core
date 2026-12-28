// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.resolve.TtrpChecker
import java.nio.file.Files
import java.nio.file.Path

/** What a recipe can read of its own past verdicts, before a build wrote their entity. */
class RecipeCatalogSpec :
    StringSpec({
        val repo =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isDirectory(it.resolve("packages/kotlin/ttrp-graph")) }
        val fixtures = repo.resolve("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val recipe =
            Files.readString(
                repo.resolve("packages/kotlin/ttrp-frontend/src/test/resources/recipes/monitor_inbound.ttrp"),
            )

        fun check(source: String) =
            TtrpChecker(TtrpManifest(world = "hartland.worlds.demo", manifestDir = fixtures), fixtures.resolve("model"))
                .check(source, "monitor_inbound.ttrp")

        "a recipe reads its own verdicts by the run, the step, the key and the ordinal" {
            val report = check(recipe)
            report.diagnostics.map { "${it.id.id} ${it.message}" }.shouldBeEmpty()
            val own = report.loadSchemas.values.single { columns -> columns.any { it.name == "written_at" } }
            own.map { "${it.name} ${it.type}" } shouldBe
                listOf(
                    "run string",
                    "step string",
                    "line_id integer",
                    "ordinal integer",
                    "route string",
                    "refused string",
                    "as_of timestamp",
                    "verdict_reason string",
                    "parameters_fp string",
                    "run_as string",
                    "written_at timestamp",
                )
        }

        "a side entity of older builds is an unknown entity" {
            for (side in listOf("monitor_inbound_verdict_detail", "monitor_inbound_verdict_current")) {
                withClue(side) {
                    val source = recipe.replace("er.entity.monitor_inbound_verdict v", "er.entity.$side v")
                    (source != recipe) shouldBe true
                    val found = check(source).diagnostics.first()
                    found.id shouldBe TtrpDiagnosticId.RES_001
                    found.message shouldContain side
                    found.location.file shouldBe "monitor_inbound.ttrp"
                    found.location.line shouldBe source.lines().indexOfFirst { side in it } + 1
                }
            }
        }
    })
