// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.conform.BundleInvoker
import java.nio.file.Files

/**
 * What a container reads is what the container before it made. The programs run on PostgreSQL and Polars, over
 * `hero_seed.sql`.
 *
 * Runs with `TTRP_CONFORM_PG=1` and `TTR_CONN_ERP_PG`. Without them a case prints a SKIP line and passes.
 */
class HandedOverRowsLiveTest :
    FunSpec({
        /**
         * The rows of every display of [bundle], each row as its values with a slash between them, sorted. The
         * connection has the [setting] from its start, as it has those of its role.
         */
        fun rows(
            bundle: BundleAssembler.BundleResult,
            setting: String? = null,
        ): Map<String, List<String>>? {
            if (System.getenv("TTRP_CONFORM_PG") != "1") {
                System.err.println("SKIP: TTRP_CONFORM_PG != 1, the rows between two containers were not compared.")
                return null
            }
            val conn = checkNotNull(System.getenv("TTR_CONN_ERP_PG")) { "TTRP_CONFORM_PG=1 without TTR_CONN_ERP_PG" }
            val options = setting?.let { (if ("?" in conn) "&" else "?") + "options=-c%20" + it.replace("=", "%3D") }
            val run = BundleInvoker(mapOf("TTR_CONN_ERP_PG" to conn + options.orEmpty())).invoke(bundle.dir)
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

        /** Runs [program], which ends with an error, and looks for [words] in the log of the script. */
        fun shouldEnd(
            program: String,
            vararg words: String,
        ) {
            val conn = System.getenv("TTR_CONN_ERP_PG").takeIf { System.getenv("TTRP_CONFORM_PG") == "1" } ?: return
            val dir = HandOverPrograms.build(program).dir
            BundleInvoker(mapOf("TTR_CONN_ERP_PG" to conn)).invoke(dir).exitCode shouldNotBe 0
            val logs =
                Files.list(dir.resolve("logs")).use { all ->
                    all.toList().joinToString("\n") { Files.readString(it) }
                }
            for (word in words) logs shouldContain word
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

        test("an input that goes out as it came has its rows, and a step beside it its own") {
            HandOverPrograms.build(HandOverPrograms.goesThrough).shouldShow(
                "all" to listOf("1", "2", "3"),
                "again" to listOf("1", "2", "3"),
                "one" to listOf("1"),
            )
        }

        test("whole numbers of 32 bits are added up and multiplied as a database does it") {
            HandOverPrograms.build(HandOverPrograms.wholeNumbers).shouldShow(
                "total" to listOf("3000000000/1500000000/3"),
                "fourfold" to
                    listOf("1/2000000000/400040001", "2/4000000000/400080004", "3/6000000000/400120009"),
            )
        }

        for (setting in listOf("on", "off")) {
            test("a backslash in an SQL text before Polars, under a role with standard_conforming_strings $setting") {
                val bundle = HandOverPrograms.build(HandOverPrograms.backslash)
                rows(bundle, "standard_conforming_strings=$setting")?.let {
                    it shouldBe mapOf("next" to listOf("1/C:\\new"))
                }
            }
        }

        test("a product past 32 bits is right on Polars, and PostgreSQL ends with an error") {
            shouldEnd(HandOverPrograms.fourfoldOnDatabase, "integer out of range")
        }

        // Names that the scripts make beside these steps: the one of `k` itself, and the parts of a rejection.
        for (name in listOf("k_1", "k_guard", "k_reject", "j_none", "j_reject")) {
            test("an input called `$name` keeps its rows beside the steps `k` and `j`") {
                HandOverPrograms.build(HandOverPrograms.inputBesideSteps(name)).shouldShow(
                    "odd" to emptyList(),
                    "none" to emptyList(),
                    "mine" to listOf("4/east/east"),
                )
            }

            test("a file called `$name` keeps its rows beside the steps `k` and `j` on PostgreSQL") {
                rows(HandOverPrograms.build(HandOverPrograms.fileBesideSteps(name)))?.let {
                    it shouldBe rows(HandOverPrograms.build(HandOverPrograms.fileBesideSteps("sales_2026")))
                    it.getValue("mine").map { row -> row.substringBefore('/') }.toSet() shouldBe
                        setOf("1", "2", " 3 ", "-", "abc", "12x")
                }
            }
        }

        test("a decimal that a database computes keeps its digits") {
            HandOverPrograms.build(HandOverPrograms.computed("sum(0.5)")).shouldShow(
                "found" to listOf("1.52275600000000000000/0.33333333333333333333/1.50000000000000000000"),
            )
        }

        test("a decimal that would be rounded ends the run, and the error names its column") {
            shouldEnd(
                HandOverPrograms.computed("avg(0.0001 / 3)"),
                "the column v does not fit",
                "Cast it in the SQL text",
            )
            shouldEnd(HandOverPrograms.computed("max(cast('NaN' as numeric))"), "the column v does not fit")
        }

        test("a decimal of a database is a number") {
            HandOverPrograms.build(HandOverPrograms.decimals).shouldShow(
                "ends" to listOf("1500.25/9.00/1629.75"),
                "large" to listOf("1", "3"),
            )
        }

        test("one output that feeds two inputs has the same rows in both") {
            HandOverPrograms
                .build(HandOverPrograms.oneSource)
                .shouldShow("a" to listOf("1", "2", "3"), "b" to listOf("1", "2", "3"))
        }
    })
