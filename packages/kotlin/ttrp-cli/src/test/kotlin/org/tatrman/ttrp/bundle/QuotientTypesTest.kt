// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.cli.TtrpCli
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where the type of the numbers comes from that a step on PostgreSQL divides. Two whole numbers are divided as floats
 * there, and a number without a type is refused, by the build and by the check. The rows are in [DivisionInAStepTest].
 */
class QuotientTypesTest :
    FunSpec({
        val float = "AS DOUBLE PRECISION) / "

        fun copy(
            from: Path,
            to: Path,
        ) = Files.walk(from).use { files ->
            files.filter { Files.isRegularFile(it) }.forEach {
                val target = to.resolve("${from.relativize(it)}")
                Files.createDirectories(target.parent)
                Files.copy(it, target)
            }
        }

        /** The shared project, whose file of sales has some columns more. */
        fun project(): Path {
            val root = tempdir("quotients").toPath()
            copy(MetadataFixtures.erpProjectRoot(), root)
            val world =
                Files.walk(root).use { files ->
                    files.filter { it.fileName.toString() == "world.ttrm" }.toList().single()
                }
            val text = Files.readString(world)
            val amount = "amount: float }"
            val more = "size: smallint, pieces: int8, weight: real, due: number, heap: heaps"
            check(text.split(amount).size == 2) { "the schema of the sales has changed" }
            Files.writeString(
                world,
                text.replace(amount, "amount: float, $more }"),
            )
            return root
        }

        fun program(steps: String) =
            "uses world \"acme.worlds.dev\"\n\ncontainer few(out rows) target erp_pg {\n" +
                "    s = load(files.sales_2026, schema: sales_csv)\n" +
                steps.lines().joinToString("") { "    $it\n" } + "}\nfew.rows -> display(rows)\n"

        fun build(
            source: String,
            root: Path,
        ) = BundleAssembler("1.0.0").build(
            source = source,
            fileName = "quotient.ttrp",
            pipelineManifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = root),
            modelsRoot = root.resolve("models"),
            outDir = Files.createTempDirectory("ttrp-quotient"),
        )

        fun script(steps: String) = Files.readString(build(program(steps), project()).dir.resolve("islands/few.py"))

        test("a type of the file's schema tells a whole number, however PostgreSQL calls it") {
            for (column in listOf("size", "pieces")) {
                withClue(column) { script("rows = s -> calc { z = $column / 2 }") shouldContain float }
            }
            script("rows = s -> calc { z = weight / 2 }") shouldNotContain float
        }

        test("a column without a type is refused where it is divided, by the build and by the check") {
            for ((steps, place) in mapOf(
                "rows = s -> calc { z = heap / 2 }" to "5:27",
                "rows = s -> calc { z = 2 / (heap + 1) }" to "5:32",
                // The type of the sum is only a guess.
                "k = s -> calc { y = heap + 1 }\nrows = k -> calc { z = y / 2 }" to "6:27",
                "rows = s -> filter(heap / size > 2)" to "5:23",
            )) {
                withClue(steps) {
                    val root = project()
                    val refused = shouldThrow<BundleAssembler.BundleRefused> { build(program(steps), root) }
                    val said = refused.diagnostics.single { it.id.id == "TTRP-EXP-010" }
                    "${said.location.line}:${said.location.column}" shouldBe place

                    Files.writeString(root.resolve("modeler.toml"), "[ttrp]\nworld = \"acme.worlds.dev\"\n")
                    val file = root.resolve("quotient.ttrp")
                    Files.writeString(file, program(steps))
                    val lines = mutableListOf<String>()
                    TtrpCli.runCheck(file, { lines += it }, modelsRootOverride = root.resolve("models")) shouldBe 1
                    val told = lines.filter { "TTRP-EXP-010" in it }
                    told.size shouldBe 1
                    told.single() shouldContain ":$place "
                }
            }
        }

        test("a column that is called only a number has its quotient as a decimal or as it is") {
            script("rows = s -> calc { z = due / 2 }") shouldContain "AS DECIMAL(19, 0)) / 2"
        }

        test("a cast or a number with a point says enough") {
            script("rows = s -> calc { z = cast(heap as int) / 2 }") shouldContain float
            script("rows = s -> calc { z = cast(heap as decimal(19, 2)) / 2 }") shouldNotContain float
        }

        test("a table of the model that is loaded without a schema has the types of the model") {
            val program =
                "uses world \"acme.worlds.dev\"\n\ncontainer few(out rows) target erp_pg {\n" +
                    "    a = load(erp.accounts)\n" +
                    "    rows = a -> calc { n = cast(region as int)  half = account_id / 2 }\n" +
                    "}\nfew.rows -> display(rows)\n"
            // Beside a cast another writer makes the statement, in small letters.
            Files.readString(build(program, project()).dir.resolve("islands/few.py")) shouldContain
                "(CAST(\"account_id\" AS double precision) / 2)"
        }

        test("an SQL text goes to the database as its author wrote it") {
            val text = "select length(status) / 2 as half from erp.accounts where length(region) / length(status) > 0"
            val program =
                "uses world \"acme.worlds.dev\"\n\n${HandOverPrograms.onDatabase("few", text)}\n\nfew -> display(few)\n"
            val built = build(program, project())
            val scripts = Files.walk(built.dir).use { files -> files.filter { Files.isRegularFile(it) }.toList() }
            val asking = scripts.map { Files.readString(it) }.filter { "length(status)" in it }
            asking.isEmpty() shouldBe false
            asking.filterNot { text in it } shouldBe emptyList()
        }
    })
