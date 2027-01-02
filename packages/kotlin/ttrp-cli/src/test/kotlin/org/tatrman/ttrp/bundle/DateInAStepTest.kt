// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import java.nio.file.Path

/**
 * A fixed date in a step gives the same rows on Polars and on PostgreSQL, as a text beside a date and as a cast.
 *
 * A case runs where its engine is: Polars with `python3`, `polars` and `pyarrow`, PostgreSQL with `TTRP_CONFORM_PG=1`
 * and `TTR_CONN_ERP_PG`. Without them it prints a SKIP line, and its program is built alone.
 */
class DateInAStepTest :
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
                // The offset of the session decides what day a timestamp of a file is.
                return mapOf(
                    name to checkNotNull(System.getenv(name)) { "TTRP_CONFORM_PG=1 without $name" },
                    "PGTZ" to "UTC",
                )
            }
            System.err.println("SKIP: TTRP_CONFORM_PG != 1, the dates on PostgreSQL were not compared.")
            return null
        }

        /** A program whose [steps] bind `r` from `w`: a date `d`, a timestamp `at`, the text `s` and the key `amount`. */
        fun bundle(
            engine: String,
            steps: String,
            lines: List<String>,
        ): Path {
            val built =
                HandOverPrograms.build(
                    "container few(out rows) target $engine {\n    x = load(files.sales_2026, schema: sales_csv)\n" +
                        "    w = x -> calc { s = customer  d = cast(customer as date)  " +
                        "at = cast(region as timestamp) }\n" +
                        "    $steps\n    rows = r\n}\nfew.rows -> display(rows)",
                )
            Files.write(built.dir.resolve("files/sales_2026.csv"), listOf("customer,region,amount") + lines)
            return built.dir
        }

        val lines =
            listOf(
                "2026-01-02,2026-01-02 10:00,1",
                " 2026-1-1 ,2026-01-01,2",
                "2025-12-31,2025-12-31T23:59:59.5Z,3",
                ",,4",
            )

        fun run(
            engine: String,
            steps: String,
        ): List<Map<String, String?>>? {
            val dir = bundle(engine, steps, lines)
            val ran = IslandRun.run(dir, "islands/few.py", environment(engine) ?: return null)
            withClue(ran.output) { ran.exitCode shouldBe 0 }
            return IslandRun.read(dir, listOf("out/rows.arrow")).getValue("out/rows.arrow").rows
        }

        fun key(row: Map<String, String?>) = row.getValue("amount")!!.toBigDecimal().toInt()

        /** A condition, with the keys of the rows that it takes. */
        val conditions =
            mapOf(
                "d = \"2026-01-01\"" to "2",
                "d <> \"2026-01-01\"" to "1 3",
                "d < \"2026-01-01\"" to "3",
                "d <= \"2026-1-1\"" to "2 3",
                "d > \"2026-01-01\"" to "1",
                "d >= \" 2026-01-01 \"" to "1 2",
                "\"2026-01-01\" < d" to "1",
                "d between \"2026-01-01\" and \"2026-01-31\"" to "1 2",
                "not (d between \"2026-01-01\" and \"2026-01-31\")" to "3",
                "d in (\"2026-01-02\", \"2025-12-31\")" to "1 3",
                "d not in (\"2026-01-02\")" to "2 3",
                "at > \"2026-01-01\"" to "1",
                "at = \"2026-01-02 10:00\"" to "1",
                "at >= \"2025-12-31 23:59:59.5\"" to "1 2 3",
                "s = \"2026-01-02\"" to "1",
                "s in (\"2026-01-02\", \"x\")" to "1",
                "d = cast(\"2026-01-01\" as date)" to "2",
                "at < cast(\"2026-01-02 10:00:00\" as timestamp)" to "2 3",
                "cast(at as date) = \"2025-12-31\"" to "3",
                "cast(s as date) >= \"2026-01-01\"" to "1 2",
                "coalesce(d, cast(\"2026-01-01\" as date)) = \"2026-01-01\"" to "2 4",
                "coalesce(at, cast(\"2026-01-01\" as date)) = \"2026-01-01\"" to "2 4",
            )

        /** A value, with what it is in the four rows. */
        val values =
            mapOf(
                "cast(\"2026-01-01\" as date)" to "2026-01-01 2026-01-01 2026-01-01 2026-01-01",
                "cast(null as date)" to "- - - -",
                "cast(cast(s as date) as string)" to "2026-01-02 2026-01-01 2025-12-31 -",
                "coalesce(d, cast(\"2026-01-09\" as date))" to "2026-01-02 2026-01-01 2025-12-31 2026-01-09",
                "case when d > \"2026-01-01\" then cast(\"2026-01-09\" as date) else d end" to
                    "2026-01-09 2026-01-01 2025-12-31 -",
                "case when d > \"2026-01-01\" then \"new\" else \"old\" end" to "new old old old",
            )

        for (engine in listOf("polars", "erp_pg")) {
            for ((condition, expected) in conditions) {
                test("$engine: $condition") {
                    val rows = run(engine, "r = w -> filter($condition)")
                    if (rows != null) rows.map(::key).sorted().joinToString(" ") shouldBe expected
                }
            }
            for ((value, expected) in values) {
                test("$engine: $value") {
                    val rows = run(engine, "r = w -> calc { z = $value }")?.sortedBy(::key)
                    if (rows != null) rows.joinToString(" ") { it["z"] ?: "-" } shouldBe expected
                }
            }
            test("$engine: a list of 10,000 texts, beside dates, timestamps and texts") {
                fun texts(last: String) =
                    (0 until 9_999)
                        .map { "${1900 + it / 336}-${it / 28 % 12 + 1}-${it % 28 + 1}" }
                        .plus(last)
                        .joinToString(", ") { "\"$it\"" }
                for ((name, last) in mapOf("d" to "2026-01-02", "at" to "2026-01-02 10:00", "s" to "2026-01-02")) {
                    val rows = run(engine, "r = w -> filter($name in (${texts(last)}))")
                    withClue(name) { if (rows != null) rows.map(::key) shouldBe listOf(1) }
                }
            }
            test("$engine: beside an aggregate") {
                val steps = "r = w -> aggregate { group by amount  m = max(d) } -> filter(m >= \"2026-01-01\")"
                val rows = run(engine, steps)
                if (rows != null) rows.map(::key).sorted() shouldBe listOf(1, 2)
            }
        }

        test("a text of the rows that is no date ends the run on Polars, and its words stay out of the message") {
            val dir = bundle("polars", "r = w", listOf("2026-01-02,2026-01-02,1", "secret,2026-01-02,2"))
            environment("polars")?.let {
                val ran = IslandRun.run(dir, "islands/few.py", it)
                ran.exitCode shouldNotBe 0
                ran.output shouldContain "customer: 1 of 2 texts are no date. Write 2026-09-18"
                ran.output shouldNotContain "secret"
            }
        }
    })
