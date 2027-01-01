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

        for ((name, program) in programs) {
            test("a file that is loaded $name") {
                val bundle = HandOverPrograms.build(program)
                bundle.diagnostics.filter { it.severity != Severity.INFO }.shouldBeEmpty()
                val csv = bundle.dir.resolve("files/sales_2026.csv")
                Files.createDirectories(csv.parent)
                Files.writeString(csv, "customer,region,amount\n\"1\",north,1.5\n\"2\",,2.5\n\"3\",south,3.5\n")
                IslandRun.polarsMissing()?.let { why ->
                    check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                    System.err.println("SKIP: $why")
                    return@test
                }
                val run = IslandRun.run(bundle.dir, "islands/few.py", emptyMap())
                withClue(run.output) { run.exitCode shouldBe 0 }
                val rows = IslandRun.read(bundle.dir, listOf("out/shown.arrow")).getValue("out/shown.arrow").rows
                rows.map { it.values.joinToString("/") } shouldBe listOf("2/null/2.5", "3/south/3.5")
            }
        }
    })
