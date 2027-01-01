// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.Severity
import java.nio.file.Files

/**
 * A file that is loaded outside every container is read by the container on Polars that takes its rows: the same rows as
 * if it were loaded inside. A case runs with `python3`, `polars` and `pyarrow`; without them its program is built alone.
 */
class FileBeforePolarsTest :
    FunSpec({
        val file = "load(files.sales_2026, schema: sales_csv)"
        val shown = "few.rows -> display(shown)"

        fun few(
            inputs: String,
            body: String,
        ) = "container few($inputs, out rows) target polars {\n    $body\n}\n"

        val programs =
            mapOf(
                "inside" to
                    "container few(out rows) target polars {\n    rows = filter($file, amount > 1.5)\n}\n$shown",
                "outside" to few("in s", "rows = filter(s, amount > 1.5)") + "$file -> few.s\n$shown",
                "outside, with a name" to
                    "sold = $file\n" + few("in s", "rows = filter(s, amount > 1.5)") + "sold -> few.s\n$shown",
                "outside, before an SQL text" to
                    "container few(in s, out rows) target polars \"\"\"sql\n" +
                    "    select customer, region, amount from s where amount > 1.5\n\"\"\"\n$file -> few.s\n$shown",
                "outside, for two inputs" to
                    "sold = $file\n" +
                    few(
                        "in s, in t",
                        "j = join(left: s, right: t, on: left.customer = right.customer, type: inner)\n" +
                            "    rows = filter(j, right.amount > 1.5) -> select(s.customer, s.region, s.amount)",
                    ) + "sold -> few.s\nsold -> few.t\n$shown",
            )

        /** The rows of the display after a run of [bundle] with [lines] in its file; null where there is no Polars. */
        fun rows(
            bundle: BundleAssembler.BundleResult,
            vararg lines: String,
        ): List<String>? {
            bundle.diagnostics.filter { it.severity != Severity.INFO }.shouldBeEmpty()
            val csv = bundle.dir.resolve("files/sales_2026.csv")
            Files.writeString(csv, "customer,region,amount\n" + lines.joinToString("") { "$it\n" })
            IslandRun.polarsMissing()?.let { why ->
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                return null
            }
            val run = IslandRun.run(bundle.dir, "islands/few.py", emptyMap())
            withClue(run.output) { run.exitCode shouldBe 0 }
            val shownRows = IslandRun.read(bundle.dir, listOf("out/shown.arrow")).getValue("out/shown.arrow").rows
            return shownRows.map { it.values.joinToString("/") }
        }

        for ((name, program) in programs) {
            test("a file that is loaded $name") {
                rows(HandOverPrograms.build(program), "\"1\",north,1.5", "\"2\",,2.5", "\"3\",south,3.5")?.let {
                    it shouldBe listOf("2/null/2.5", "3/south/3.5")
                }
            }
        }

        // As a text "10" stands before "9", as a number behind it. The world's first schema of the name has a number.
        for ((name, body) in mapOf("inside" to "$file -> sort(customer) -> limit(1)", "outside" to null)) {
            test("a file is read by the schema of its own storage, $name") {
                val project = HandOverPrograms.project { _, text -> text }
                val world = project.resolve("models/acme/worlds/world.ttrm")
                val before = "    def storage erp_db "
                val text = Files.readString(world)
                check(before in text) { "the shared world has no storage `erp_db`" }
                val early =
                    "    def storage early { type: local_dir, path: \"/data/early\", " +
                        "def schema sales_csv { customer: int, region: string, amount: float } }\n"
                Files.writeString(world, text.replace(before, early + before))
                val program =
                    if (body != null) {
                        "container few(out rows) target polars {\n    rows = $body\n}\n$shown"
                    } else {
                        few("in s", "rows = s -> sort(customer) -> limit(1)") + "$file -> few.s\n$shown"
                    }
                rows(HandOverPrograms.build(program, project), "9,north,1.5", "10,south,2.5")?.let {
                    it shouldBe listOf("10/south/2.5")
                }
                // On PostgreSQL the script makes the table of the file by these columns.
                if (body != null) {
                    val onDatabase = HandOverPrograms.build(program.replace("target polars", "target erp_pg"), project)
                    val script = Files.readString(onDatabase.dir.resolve("islands/few.py"))
                    val same = HandOverPrograms.build(program.replace("target polars", "target erp_pg"))
                    script shouldBe Files.readString(same.dir.resolve("islands/few.py"))
                }
            }
        }
    })
