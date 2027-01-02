// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.cli.TtrpCli
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/** A number beside a date ends the build and the check, with the same words on Polars and on PostgreSQL. */
class DateBesideNumberTest :
    FunSpec({
        fun program(
            target: String,
            step: String,
        ) = "uses world \"acme.worlds.dev\"\n\ncontainer few(out rows) target $target {\n" +
            "    s = load(files.raw, schema: { id: int, sold: date, due: date, quantity: int })\n" +
            "    rows = s -> $step\n}\nfew.rows -> display(rows)\n"

        fun build(source: String) =
            BundleAssembler("1.0.0").build(
                source = source,
                fileName = "dates.ttrp",
                pipelineManifest =
                    TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
                modelsRoot = MetadataFixtures.erpModelsRoot(),
                outDir = Files.createTempDirectory("ttrp-dates"),
            )

        for ((step, piece) in mapOf(
            "filter(sold > 0)" to "sold > 0",
            "filter(sold = quantity)" to "sold = quantity",
            "calc { z = coalesce(sold, 0) }" to "coalesce(sold, 0)",
            "calc { z = case when id > 1 then sold else 0 end }" to "case when id > 1 then sold else 0 end",
        )) {
            test("`$piece` is refused by the build and by the check, on both engines") {
                val said =
                    listOf("polars", "erp_pg").map { target ->
                        withClue(target) {
                            val source = program(target, step)
                            val refused = shouldThrow<BundleAssembler.BundleRefused> { build(source) }
                            val message = refused.diagnostics.single { it.id.id == "TTRP-TYP-003" }.message

                            val root = tempdir("dates").toPath()
                            Files.writeString(root.resolve("modeler.toml"), "[ttrp]\nworld = \"acme.worlds.dev\"\n")
                            val file = Files.writeString(root.resolve("dates.ttrp"), source)
                            val lines = mutableListOf<String>()
                            val models = MetadataFixtures.erpModelsRoot()
                            TtrpCli.runCheck(file, { lines += it }, modelsRootOverride = models) shouldBe 1
                            lines.count { "TTRP-TYP-003 $message" in it } shouldBe 1
                            message
                        }
                    }
                said.distinct() shouldBe
                    listOf("a whole number stands beside a date in `$piece`, and a number is not a date")
            }
        }

        test("a date beside a date is built") {
            build(program("polars", "calc { z = coalesce(sold, due) }"))
            build(program("polars", "filter(sold >= due and quantity > 0)"))
        }
    })
