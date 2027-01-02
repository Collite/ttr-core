// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * `{ type: int }` in the schema of a file is the type `int`, on each engine: the same rows, with the same types, as by
 * the plain word. Read as a text, 10 is less than 9 and nobody says a word.
 *
 * A case runs where its engine is, as in [DivisionInAStepTest].
 */
class LongFormTypesTest :
    FunSpec({
        val types = "a int, b int, g int, d date, e date, f float, bo bool, m decimal".split(", ").map { it.split(" ") }
        val digits = ", length: 19, precision: 4"

        fun schema(
            name: String,
            type: (String) -> String,
        ) = "def schema $name { id: int, " + types.joinToString(", ") { (column, of) -> "$column: ${type(of)}" } + " }"

        // The digits of a decimal have no short form there, so `m` has the long one in both.
        val long = { of: String -> "{ type: $of${if (of == "decimal") digits else ""} }" }
        val schemas =
            schema("plain", { if (it == "decimal") long(it) else it }) + "\n        " + schema("long", long) +
                "\n        def schema other { k: int, w: string }\n        "
        val rows =
            listOf(
                "id,a,b,g,d,e,f,bo,m",
                "1,10,9,1,2026-01-02,2025-12-31,10.5,true,130.325",
                "2,9,10,01,2025-12-31,2026-01-02,9.5,false,0.5",
                "3,100,100,1,2026-01-02,2026-01-02,100,true,-2",
                "4,2,30,7,2026-02-01,2025-02-01,2.0,false,9.25",
                "5,,5,,,2025-02-01,,,",
            )

        fun project(): Path {
            val from = MetadataFixtures.erpProjectRoot()
            val root = tempdir("long-form").toPath()
            Files.walk(from).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach {
                    val target = root.resolve("${from.relativize(it)}")
                    Files.createDirectories(target.parent)
                    val first = "def schema sales_csv"
                    Files.writeString(target, Files.readString(it).replaceFirst(first, schemas + first))
                }
            }
            return root
        }

        /** What [steps] bind to `rows` from the file `t`, read by [schema]; null where [engine] is not there. */
        fun run(
            engine: String,
            schema: String,
            steps: String,
            before: String = "",
        ): IslandRun.ArrowFile? {
            val root = project()
            val bundle =
                BundleAssembler("1.0.0").build(
                    source =
                        "uses world \"acme.worlds.dev\"\n\n${before}container few(out rows) target $engine {\n" +
                            "    t = load(files.t, schema: $schema)\n" +
                            steps.lines().joinToString("") { "    $it\n" } + "}\nfew.rows -> display(rows)\n",
                    fileName = "long-form.ttrp",
                    pipelineManifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = root),
                    modelsRoot = root.resolve("models"),
                    outDir = Files.createTempDirectory("ttrp-long-form"),
                )
            val files = Files.createDirectories(bundle.dir.resolve("files"))
            Files.write(files.resolve("t.csv"), rows)
            Files.write(files.resolve("other.csv"), listOf("k,w", "10,ten", "9,nine", "2,two", "1,one"))
            val environment =
                if (engine == "polars") {
                    if (IslandRun.polarsMissing() != null) return null
                    emptyMap()
                } else {
                    if (System.getenv("TTRP_CONFORM_PG") != "1") return null
                    mapOf("TTR_CONN_ERP_PG" to System.getenv("TTR_CONN_ERP_PG"))
                }
            val ran = IslandRun.run(bundle.dir, "islands/few.py", environment)
            withClue(ran.output) { ran.exitCode shouldBe 0 }
            val read = IslandRun.read(bundle.dir, listOf("out/rows.arrow")).getValue("out/rows.arrow")
            return read.copy(rows = read.rows.sortedBy { it.toString() })
        }

        fun made(
            value: String,
            by: String = "",
        ) = "rows = t -> aggregate {\n$by  z = $value\n}"

        fun joined(on: String) =
            "u = load(files.other, schema: other)\n" +
                "rows = join(left: t, right: u, on: $on, type: inner) -> select(id, w)"

        /** [column] of every row in the order of the texts, a number without zeros at its end. */
        fun IslandRun.ArrowFile.values(column: String) =
            this.rows
                .map { row ->
                    val value = row[column] ?: "-"
                    value.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString() ?: value
                }.sorted()
                .joinToString(" ")

        /** Steps, the column that they are about, and what it has in the order of the texts. */
        val programs =
            listOf(
                Triple("rows = filter(t, a > b)", "id", "1"),
                Triple("rows = filter(t, a > 9)", "id", "1 3"),
                Triple("rows = filter(t, f > 9.5)", "id", "1 3"),
                Triple("rows = filter(t, d > e)", "id", "1 4"),
                Triple("rows = filter(t, id = g)", "id", "1"),
                Triple("rows = filter(t, bo)", "id", "1 3"),
                Triple("rows = filter(t, m > 9)", "id", "1 4"),
                Triple("rows = filter(t, coalesce(a, 0) > b)", "id", "1"),
                Triple("rows = t -> sort(by: a) -> limit(2)", "id", "2 4"),
                Triple("rows = t -> sort(by: f) -> limit(2)", "id", "2 4"),
                Triple(made("min(a)"), "z", "2"),
                Triple(made("max(a)"), "z", "100"),
                Triple(made("max(d)"), "z", "2026-02-01"),
                Triple(made("sum(a)"), "z", "121"),
                Triple(made("count(id)", by = "  group by g\n"), "z", "1 1 3"),
                Triple("rows = t -> select(g) -> distinct()", "g", "- 1 7"),
                Triple("rows = t -> calc { z = a + b }", "z", "- 19 19 200 32"),
                Triple("rows = t -> calc { z = a / 2 }", "z", "- 1 4.5 5 50"),
                Triple("rows = t -> select(id, a, d, f, bo)", "a", "- 10 100 2 9"),
                Triple(joined("left.a = right.k"), "w", "nine ten two"),
                Triple(joined("left.g = right.k"), "w", "one one one"),
            )

        for (engine in listOf("polars", "erp_pg")) {
            for ((steps, column, expected) in programs) {
                test("$engine: ${steps.lines().joinToString(" ") { it.trim() }}") {
                    val plain = run(engine, "plain", steps)
                    val long = run(engine, "long", steps)
                    plain?.values(column) shouldBe plain?.let { expected }
                    long shouldBe plain
                }
            }

            test("$engine: a schema of the program is the file's one, however the types are written") {
                val own =
                    "def schema long { id: int, a: int, b: int, g: int, d: date, e: date, f: float, bo: bool, " +
                        "m: decimal(19, 4) }\n\n"
                val made = run(engine, "long", "rows = filter(t, a > b)", before = own)
                made?.values("id") shouldBe made?.let { "1" }
            }

            test("$engine: a decimal with its digits is computed with") {
                for ((quotient, expected) in mapOf(
                    "m / 2" to "- -1 0.25 4.625 65.1625",
                    "m * 2" to "- -4 1 18.5 260.65",
                    "m + 1" to "- -1 1.5 10.25 131.325",
                    "1 - m" to "- -129.325 -8.25 0.5 3",
                )) {
                    withClue(quotient) {
                        val made = run(engine, "long", "rows = t -> calc { z = $quotient }")
                        made?.values("z") shouldBe made?.let { expected }
                    }
                }
            }
        }
    })
