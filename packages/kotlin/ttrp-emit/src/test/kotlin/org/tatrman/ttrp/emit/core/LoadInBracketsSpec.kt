// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.core

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.emit.polars.PolarsGraphEmitter
import org.tatrman.ttrp.emit.polars.PolarsIslandEmitter
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest

/** `join(right: load(files.x, schema: s), …)` is the same program as the one that loads the table first. */
class LoadInBracketsSpec :
    FunSpec({
        val load = "load(files.sales_2026, schema: sales_csv)"

        fun script(body: String): String {
            val plan =
                TtrpPipeline(
                    TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
                    MetadataFixtures.erpModelsRoot(),
                ).plan("uses world \"acme.worlds.dev\"\n\ncontainer c(out o) target polars {\n$body\n}\n", "load.ttrp")
            plan.diagnostics.filter { it.severity == Severity.ERROR }.shouldBeEmpty()
            val container =
                plan.graph!!
                    .containers.values
                    .single { it.label == "c" }
            val steps = PolarsGraphEmitter(plan.graph!!, plan.bound!!).steps(container).shouldNotBeEmpty()
            return PolarsIslandEmitter().emit("c", steps).text
        }

        for (step in listOf(
            "join(right: LOAD, kind: inner, on: left.region = right.region) -> select(left.customer)",
            "union(LOAD)",
        )) {
            test(step) {
                val before = "a = $load -> filter(region = \"eu\")"
                withClue(step) {
                    script("$before\na -> ${step.replace("LOAD", load)} -> o") shouldBe
                        script("$before\n_ld0 = $load\na -> ${step.replace("LOAD", "_ld0")} -> o")
                }
            }
        }
    })
