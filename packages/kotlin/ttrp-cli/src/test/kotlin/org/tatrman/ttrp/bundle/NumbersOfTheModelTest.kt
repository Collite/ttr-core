// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.project.TtrpManifest
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a model says of a number, and what the database holds it as: a column that is called only `number` can be a
 * whole one, a decimal or a float, and a sum of whole numbers can be a decimal. The quotient has its point in each.
 *
 * A case runs where its engine is, as in [DivisionInAStepTest].
 */
class NumbersOfTheModelTest :
    FunSpec({
        val schema =
            "def schema nums { id: int, i: number, l: number, n: number, f: number, r: number, third: number, " +
                "big: bigint, whole: int, d: { type: decimal, length: 19, precision: 4 }, e: { type: int } }"
        val columns = "id,i,l,n,f,r,third,big,whole,d,e"
        val numbers = listOf("1,5,5,5,5,5,3,201,201,130.325,5", "2,-5,-5,-5,-5,-5,3,-201,-201,0.325,-5")

        /** The same rows, each column as its table could hold it. */
        val table =
            numbers.joinToString(" union all ") { row ->
                val types = "int int bigint numeric(24,4) float8 float4 float4 bigint int numeric(19,4) int".split(" ")
                val cells = row.split(",").zip(types.zip(columns.split(",")))
                "select " + cells.joinToString(", ") { (value, of) -> "cast($value as ${of.first}) as ${of.second}" }
            }

        fun project(): Path {
            val from = MetadataFixtures.erpProjectRoot()
            val root = tempdir("numbers").toPath()
            Files.walk(from).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach {
                    val target = root.resolve("${from.relativize(it)}")
                    Files.createDirectories(target.parent)
                    val text = Files.readString(it)
                    val first = "def schema sales_csv"
                    Files.writeString(target, text.replaceFirst(first, "$schema\n        $first"))
                }
            }
            return root
        }

        /** `z` of the rows that [steps] bind to `rows`, by their `id`. They read `nums`, a table or a file. */
        fun run(
            engine: String,
            steps: String,
            ofTable: Boolean = false,
        ): List<String?>? {
            val body = steps.lines().joinToString("") { "    $it\n" }
            val few =
                if (ofTable) {
                    HandOverPrograms.onDatabase("made", table) +
                        "\n\ncontainer few(in nums, out rows) target $engine {\n$body}\nmade -> few.nums\n"
                } else {
                    "container few(out rows) target $engine {\n" +
                        "    nums = load(files.nums, schema: nums)\n$body}\n"
                }
            val root = project()
            val bundle =
                BundleAssembler("1.0.0").build(
                    source = "uses world \"acme.worlds.dev\"\n\n${few}few.rows -> display(rows)\n",
                    fileName = "numbers.ttrp",
                    pipelineManifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = root),
                    modelsRoot = root.resolve("models"),
                    outDir = Files.createTempDirectory("ttrp-numbers"),
                )
            Files.write(
                Files.createDirectories(bundle.dir.resolve("files")).resolve("nums.csv"),
                listOf(columns) + numbers,
            )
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
            return IslandRun
                .read(bundle.dir, listOf("out/rows.arrow"))
                .getValue("out/rows.arrow")
                .rows
                .sortedBy { it["id"] }
                .map { row -> row["z"]?.let { BigDecimal(it).stripTrailingZeros().toPlainString() } }
        }

        /** Where the numbers come from, and the engine that divides them. */
        val places = listOf("erp_pg" to true, "erp_pg" to false, "polars" to false)

        fun summed(
            value: String,
            quotient: String,
        ) = "g = nums -> aggregate {\n  group by id\n  s = $value\n  c = count(id)\n}\n" +
            "rows = g -> calc { z = $quotient }"

        for ((engine, ofTable) in places) {
            val place = "$engine, a ${if (ofTable) "table" else "file"}"

            test("$place: a column that the model calls only a number is divided with its point") {
                for (column in listOf("i", "l", "n", "f", "r")) {
                    for ((steps, expected) in mapOf(
                        "rows = nums -> calc { z = $column / 2 }" to listOf("2.5", "-2.5"),
                        "rows = nums -> calc { z = 7 / $column }" to listOf("1.4", "-1.4"),
                        "rows = nums -> calc { z = $column / id }" to listOf("5", "-2.5"),
                        "rows = nums -> calc { z = ($column + 1) / 4 }" to listOf("1.5", "-1"),
                        "rows = nums -> calc { z = coalesce($column, 0) / l }" to listOf("1", "1"),
                        "rows = nums -> calc { z = case when $column / 2 > 2 then 1 else 0 end }" to listOf("1", "0"),
                        "k = nums -> calc { y = $column * 3 }\nrows = k -> calc { z = y / 2 }" to listOf("7.5", "-7.5"),
                        "k = nums -> calc { y = $column / 2 }\nrows = k -> calc { z = y / 2 }" to
                            listOf("1.25", "-1.25"),
                        summed("sum($column)", "s / 2") to listOf("2.5", "-2.5"),
                        summed("max($column)", "s / 2") to listOf("2.5", "-2.5"),
                        summed("sum($column)", "s / c") to listOf("5", "-5"),
                    )) {
                        withClue(steps) { run(engine, steps, ofTable)?.let { it shouldBe expected } }
                    }
                }
            }

            test("$place: a type with its digits is a type") {
                for ((steps, expected) in mapOf(
                    summed("sum(d)", "s / 4") to listOf("32.58125", "0.08125"),
                    summed("avg(d)", "s / 4") to listOf("32.58125", "0.08125"),
                    summed("sum(d)", "s / c") to listOf("130.325", "0.325"),
                    "rows = nums -> calc { z = d / d }" to listOf("1", "1"),
                    "rows = nums -> calc { z = e / 2 }" to listOf("2.5", "-2.5"),
                )) {
                    withClue(steps) { run(engine, steps, ofTable)?.let { it shouldBe expected } }
                }
            }
        }

        test("erp_pg: a quotient of two columns of the type real has the digits of a double") {
            val expected = listOf("1.6666666666666667", "-1.6666666666666667")
            run("erp_pg", "rows = nums -> calc { z = r / third }", ofTable = true)?.let { it shouldBe expected }
        }

        // 1.005 is the half itself as a decimal, and as a float a little less. PostgreSQL adds up a bigint to a
        // decimal, and a file's whole numbers are bigint there. Polars gives 1.0 for one row, and 1.01 for more.
        test("erp_pg: a sum that PostgreSQL holds as a decimal stays one") {
            for ((steps, ofTable) in listOf(
                summed("sum(big)", "round(s / 200, 2)") to true,
                summed("sum(big)", "round(s / 200, 2)") to false,
                summed("sum(whole)", "round(s / 200, 2)") to false,
                summed("sum(big + id - id)", "round(s / 200, 2)") to true,
            )) {
                withClue(steps) { run("erp_pg", steps, ofTable)?.let { it shouldBe listOf("1.01", "-1.01") } }
            }
        }
    })
