// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.conform.BundleInvoker

/**
 * What a container reads is what the container before it made. The programs run on PostgreSQL and Polars, over
 * `hero_seed.sql`.
 *
 * Runs with `TTRP_CONFORM_PG=1` and `TTR_CONN_ERP_PG`. Without them a case prints a SKIP line and passes.
 */
class HandedOverRowsLiveTest :
    FunSpec({
        /** The rows of every display of [bundle], each row as its values with a slash between them, sorted. */
        fun rows(bundle: BundleAssembler.BundleResult): Map<String, List<String>>? {
            if (System.getenv("TTRP_CONFORM_PG") != "1") {
                System.err.println("SKIP: TTRP_CONFORM_PG != 1, the rows between two containers were not compared.")
                return null
            }
            val conn = checkNotNull(System.getenv("TTR_CONN_ERP_PG")) { "TTRP_CONFORM_PG=1 without TTR_CONN_ERP_PG" }
            val run = BundleInvoker(mapOf("TTR_CONN_ERP_PG" to conn)).invoke(bundle.dir)
            withClue(run.output) { run.exitCode shouldBe 0 }
            val files = bundle.manifest.displays.associate { it.name to it.file }
            val read = IslandRun.read(bundle.dir, files.values.toList())
            return files.mapValues { (_, file) ->
                read
                    .getValue(file)
                    .rows
                    .map { row -> row.values.joinToString("/") { it ?: "-" } }
                    .sorted()
            }
        }

        fun BundleAssembler.BundleResult.shouldShow(vararg expected: Pair<String, List<String>>) {
            rows(this)?.let { it shouldBe expected.toMap() }
        }

        // The two transfers run side by side, so one run alone could be right by chance.
        for (n in 1..4) {
            test("two inputs of one name have the rows of their own sources, run $n") {
                HandOverPrograms
                    .build(HandOverPrograms.twoSources)
                    .shouldShow("a" to listOf("1", "2", "3"), "b" to listOf("4"))
            }

            test("the rows of a flow form on PostgreSQL arrive on Polars, run $n") {
                HandOverPrograms.build(HandOverPrograms.flowForm).shouldShow("second" to listOf("6"))
            }
        }

        test("an SQL text and a flow form feed one container") {
            HandOverPrograms.build(HandOverPrograms.bothForms).shouldShow(
                "both" to listOf("1/120000.0", "2/50000.0"),
                "numbered" to listOf("6"),
            )
        }

        test("one output that feeds two inputs has the same rows in both") {
            HandOverPrograms
                .build(HandOverPrograms.oneSource)
                .shouldShow("a" to listOf("1", "2", "3"), "b" to listOf("1", "2", "3"))
        }
    })
