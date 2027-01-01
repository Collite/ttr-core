// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files

/**
 * A text that is no number ends the run, or it is a rejected row that somebody reads. It is never empty without a word,
 * and who reads the rejected rows of one step changes nothing in another step. On Polars and on PostgreSQL.
 *
 * A case runs where its engine is: Polars with `python3`, `polars` and `pyarrow`, PostgreSQL with `TTRP_CONFORM_PG=1`
 * and `TTR_CONN_ERP_PG`. Without them it prints a SKIP line, and its program is built alone.
 */
class BadTextRowsTest :
    FunSpec({
        /** The environment for the scripts of [engine], or null where it is not there. */
        fun environment(engine: String): Map<String, String>? {
            if (engine == "polars") {
                val why = IslandRun.polarsMissing() ?: return emptyMap()
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                return null
            }
            if (System.getenv("TTRP_CONFORM_PG") == "1") {
                val name = "TTR_CONN_ERP_PG"
                return mapOf(name to checkNotNull(System.getenv(name)) { "TTRP_CONFORM_PG=1 without $name" })
            }
            System.err.println("SKIP: TTRP_CONFORM_PG != 1, the casts on PostgreSQL were not compared.")
            return null
        }

        /** What a run said and the column `n` of each output that has one, by the output's name. */
        class Ran(
            val exitCode: Int,
            val said: String,
            val n: Map<String, List<String?>>,
        )

        /**
         * Runs a container on [engine] that reads a file with these [customers], an empty one as no value, and the
         * amounts 1.5, 2.5 and so on. Null where the engine is not there.
         */
        fun run(
            engine: String,
            body: String,
            customers: List<String>,
        ): Ran? {
            val outputs = Regex("(?m)^(rows|more|odd|rejects) = ").findAll(body).map { it.groupValues[1] }.toList()
            val ports = outputs.joinToString { if (it == "rejects") "err rejects" else "out $it" }
            val bundle =
                HandOverPrograms.build(
                    "container few($ports) target $engine {\n    s = load(files.sales_2026, schema: sales_csv)\n" +
                        body.trim().lines().joinToString("") { "    $it\n" } + "}\n" +
                        outputs.joinToString("\n") { "few.$it -> display($it)" },
                )
            val file = bundle.dir.resolve("files/sales_2026.csv")
            Files.createDirectories(file.parent)
            val lines = customers.mapIndexed { i, it -> (if (it == "") "" else "\"$it\"") + ",north,${i + 1}.5" }
            Files.write(file, listOf("customer,region,amount") + lines)
            val ran = IslandRun.run(bundle.dir, "islands/few.py", environment(engine) ?: return null)
            if (ran.exitCode != 0) return Ran(ran.exitCode, ran.output, emptyMap())
            val read = IslandRun.read(bundle.dir, outputs.map { "out/$it.arrow" })
            val n =
                outputs.associateWith { read.getValue("out/$it.arrow") }.filterValues { file ->
                    file.fields.any { it.first == "n" }
                }
            return Ran(0, ran.output, n.mapValues { (_, file) -> file.rows.map { it["n"] } })
        }

        val cast = "calc { n = cast(customer as int) }"
        val halves = "calc { half = amount / 2 }"

        /** Where the cast stands, seen from a step whose rejected rows are read. That step divides by 2. */
        val places =
            mapOf(
                "without a reader" to "rows = s -> $cast",
                "beside the step" to "rows = s -> $cast\na = s -> $halves\nrejects = a.rejects",
                "above the step" to "b = s -> $cast\na = b -> $halves\nrows = a\nrejects = a.rejects",
                "below the step" to "a = s -> $halves\nrejects = a.rejects\nrows = a -> $cast",
                "beside two such steps" to
                    "rows = s -> $cast\na = s -> $halves\nrejects = a.rejects\n" +
                    "c = s -> calc { part = amount / 3 }\nodd = c.rejects -> limit(5)",
                "beside a step that never rejects" to
                    "rows = s -> $cast\na = s -> calc { twice = amount * 2 }\nrejects = a.rejects",
                "beside the same cast with a reader" to
                    "rows = s -> $cast\na = s -> calc { m = cast(customer as int) }\nrejects = a.rejects",
            )

        for (engine in listOf("polars", "erp_pg")) {
            for ((place, body) in places) {
                test("$engine: a bad text ends the run, $place") {
                    val ran = run(engine, body, listOf("1", "abc")) ?: return@test
                    withClue(ran.n.toString()) { ran.exitCode shouldNotBe 0 }
                    ran.said shouldContain "abc"
                }

                test("$engine: good texts have their numbers, $place") {
                    val ran = run(engine, body, listOf("1", " +2 ", "-3", "")) ?: return@test
                    withClue(ran.said) { ran.exitCode shouldBe 0 }
                    ran.n.getValue("rows") shouldBe listOf("1", "2", "-3", null)
                }
            }

            test("$engine: a bad text ends the run from inside an expression, a filter, a branch and a total") {
                val reader = "\na = s -> $halves\nrejects = a.rejects"
                for (rows in listOf(
                    "rows = s -> calc { n = cast(customer as int) + 1 }",
                    "rows = s -> filter(cast(customer as int) > 0)",
                    "b = s -> branch(cast(customer as int) > 0)\nrows = b.true",
                    "rows = s -> aggregate { group_by: region  n = sum(cast(customer as int)) }",
                )) {
                    val ran = run(engine, rows + reader, listOf("1", "abc")) ?: return@test
                    withClue(rows) { ran.exitCode shouldNotBe 0 }
                }
            }

            test("$engine: a cast keeps its type and its digits beside a reader") {
                for ((column, expected) in mapOf(
                    "cast(customer as decimal(10, 2))" to listOf("1.24", "1000.00", null),
                    "cast(customer as float)" to listOf("1.235", "1000.0", null),
                    "cast(amount as int)" to listOf("2", "2", "4"),
                    "cast(amount as decimal(10, 2))" to listOf("1.50", "2.50", "3.50"),
                )) {
                    val step = "a = s -> $halves\nrejects = a.rejects\n"
                    for (body in listOf("rows = s -> ", "${step}rows = s -> ", "${step}rows = a -> ")) {
                        val ran = run(engine, "${body}calc { n = $column }", listOf("1.235", "1000", ""))
                        withClue("$body$column\n${ran?.said}") { (ran ?: return@test).n["rows"] shouldBe expected }
                    }
                }
            }

            test("$engine: a guard for a division does not stand for the cast beside it") {
                val columns = "half = amount / 2  n = cast(customer as decimal(10, 2))"
                val body = "k = s -> calc { $columns }\nrows = k\nrejects = k.rejects"
                val good = run(engine, body, listOf("1.235", "")) ?: return@test
                withClue(good.said) { good.n["rows"] shouldBe listOf("1.24", null) }
                val bad = run(engine, body, listOf("1.235", "12x")) ?: return@test
                withClue(bad.n.toString()) { bad.exitCode shouldNotBe 0 }
            }

            test("$engine: a guard for a cast to int does not stand for another cast of the same text") {
                val columns = "m = cast(customer as int)  n = cast(customer as decimal(10, 2))"
                val body = "k = s -> calc { $columns }\nrows = k\nrejects = k.rejects"
                val ran = run(engine, body, listOf("12", "", "abc")) ?: return@test
                withClue(ran.said) { ran.n["rows"] shouldBe listOf("12.00", null) }
                withClue("more digits than the decimal has") {
                    (run(engine, body, listOf("12", "99999999999")) ?: return@test).exitCode shouldNotBe 0
                }
            }

            test("$engine: of a step whose rejected rows are read, each bad text is such a row and none is empty") {
                val good = listOf("9223372036854775807", "-9223372036854775808", "007", " +5 ")
                val bad = listOf("9223372036854775808", "1_000", "1.0", "1e3", "٣", "\u00a04", "--6", "+", "1 2", "0x1")
                val body = "k = s -> $cast\nrows = k\nrejects = k.rejects -> calc { n = customer }"
                val ran = run(engine, body, good + bad) ?: return@test
                withClue(ran.said) { ran.exitCode shouldBe 0 }
                ran.n.getValue("rows") shouldBe listOf("9223372036854775807", "-9223372036854775808", "7", "5")
                ran.n.getValue("rejects") shouldBe bad
            }
        }
    })
