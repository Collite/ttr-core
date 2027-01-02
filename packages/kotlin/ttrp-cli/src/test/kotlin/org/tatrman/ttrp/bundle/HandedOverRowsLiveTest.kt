// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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

        // A program of steps has no SQL text to write a cast in.
        for ((made, why) in mapOf(
            "cast(amount as decimal(19, 2)) / 7000000" to "a small quotient",
            "cast(amount as decimal(19, 2)) / 700000 * 1.21" to "a share times a decimal",
            "cast(amount as decimal(38, 2)) * 1000000000000000" to "digits before the point",
        )) {
            test("a number of a step that has no room ends the run, and the cast that the error names helps: $why") {
                val program = HandOverPrograms.computedInSteps(made)
                val script = Files.readString(HandOverPrograms.build(program).dir.resolve("islands/few.py"))
                script shouldContain "Cast it in a step, cast("
                script shouldNotContain "SQL text"
                shouldEnd(program, "the column x does not fit", "cast(x as decimal(38, 6))")

                val cast = "cast(x as decimal(38, 6))"
                rows(HandOverPrograms.build(HandOverPrograms.computedInSteps(made, cast)))?.let {
                    val inside = HandOverPrograms.computedInSteps("cast($made as decimal(38, 6))")
                    it shouldBe rows(HandOverPrograms.build(inside))
                    it.getValue("found").all { x -> x.substringAfter('.').length == 6 } shouldBe true
                }
            }
        }

        test("a number of a step that is none ends the run, and a cast to a float helps") {
            // The amounts are six above zero and one below it. A `nan` stays one in any decimal.
            val made = "cast(case when amount > 0 then \"nan\" else \"1\" end as decimal(19, 2))"
            for (last in listOf("x", "cast(x as decimal(38, 6))")) {
                shouldEnd(HandOverPrograms.computedInSteps(made, last), "the column x does not fit", "or to a float")
            }
            HandOverPrograms
                .build(HandOverPrograms.computedInSteps(made, "cast(x as float)"))
                .shouldShow("found" to listOf("1.0") + List(6) { "nan" })
        }

        test("a long decimal arrives with every digit where it has room") {
            val long = "999999999999999999.99999999999999999999"
            val computed = listOf(long, "0.00001000000000000001", "123456789012345678")
            val wide = "999999999999999999999999999999999999.99"
            val whole = "99999999999999999999999999999999999999"
            val values =
                computed.flatMap { listOf("cast('$it' as numeric)", "cast('-$it' as numeric)") } +
                    listOf(wide, "-$wide").flatMap { v -> listOf(38, 50).map { "cast('$v' as numeric($it, 2))" } } +
                    listOf(whole, "-$whole").map { "cast('$it' as numeric(38, 0))" }
            HandOverPrograms.build(HandOverPrograms.handedOver(*values.toTypedArray())).shouldShow(
                "found" to
                    listOf(
                        "$long/-$long/" +
                            "0.00001000000000000001/-0.00001000000000000001/" +
                            "123456789012345678.00000000000000000000/-123456789012345678.00000000000000000000/" +
                            "$wide/$wide/-$wide/-$wide/$whole/-$whole",
                    ),
            )
        }

        // Each of these arrived as another number once. PostgreSQL has room for it, 38 digits here have not.
        for ((name, value) in listOf(
            "19 digits before the point" to "cast('7500000000000000000.25' as numeric)",
            "19 digits and a minus" to "cast('-6855556097928019334.20' as numeric)",
            "19 digits and no point" to "cast('3485068519269675360' as numeric)",
            "three numbers with digits of their own, added up to 19 digits" to
                List(3) { "cast(2500000000000000001.10 as numeric(30, 2))" }.joinToString(" + "),
            "20 digits" to "cast('37575731782457154299.34' as numeric)",
            "28 digits and a minus" to "cast('-8309137545271279461078839553' as numeric)",
            "29 digits beside ten after the point" to
                "cast('68891675661401288682731334792.96' as numeric(50, 10))",
            "37 digits beside two after the point" to
                "cast('4233939620760622145849250683801051513' as numeric(50, 2))",
            "38 digits" to "cast('80313504181067458874451565308670275854' as numeric)",
            "38 digits, a minus and two after the point" to
                "cast('-65391998632874281860197805402885325238' as numeric(50, 2))",
            // A product has the digits after the point of all its factors: 97 here. With so many the value came as 0.
            "97 digits after the point" to "(1.0/3) * (2.0/7) * (5.0/9) * (8.0/11) * 1.02345678901234567",
            "78 digits, more than 256 bits have room for" to
                "cast('115792089237316195423570985008687907853269984665640564039457584007913129639941' as numeric(78, 0))",
        )) {
            test("a long decimal without room ends the run: $name") {
                val program = HandOverPrograms.handedOver("1", value)
                shouldEnd(program, "the column v1 does not fit", "Cast it in the SQL text")
            }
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
