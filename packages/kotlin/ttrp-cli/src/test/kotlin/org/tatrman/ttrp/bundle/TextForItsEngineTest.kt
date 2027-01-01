// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.project.TtrpManifestReader
import java.nio.file.Files

/**
 * A database runs a text as it is written, so it can run SQL only: the build refuses a TTR-pandas text for it. And a
 * text is built only for the engine that it was checked for.
 */
class TextForItsEngineTest :
    FunSpec({
        val project = ActionDisplayBundleTest.locate("packages/kotlin/ttrp-frontend/src/test/resources/display")
        val manifest = TtrpManifestReader.resolve(project).manifest
        val quotes = "\"\"\""

        fun build(
            world: String,
            target: String,
            body: String,
            before: String = "",
        ) = BundleAssembler("1.0.0").build(
            source =
                "uses world \"shop.worlds.$world\"\n$before\n" +
                    "container review(out found) target $target $body\n\nreview.found -> display(found)\n",
            fileName = "pandas.ttrp",
            pipelineManifest = manifest,
            modelsRoot = manifest.modelsRoot(),
            outDir = Files.createTempDirectory("ttrp-pandas"),
        )

        // The first runs its statements by a script of the bundle, the second by the host.
        for ((world, target, orders) in listOf(
            Triple("local", "pg", "files.orders, schema: orders_csv"),
            Triple("host", "erp", "orders"),
        )) {
            test("a TTR-pandas text for `$target` is refused, with the target and what takes such a text") {
                val text = "${quotes}pandas\no = load($orders)\no.select(order_id)\n$quotes"
                val e = shouldThrow<TtrpEmitException> { build(world, target, text, "import shop.orders.*\n") }
                e.id shouldBe EmitDiagnosticId.UNSUPPORTED_NODE
                e.detail shouldContain "the text of `review` is `pandas` and its target `$target` is a database"
                e.detail shouldContain "needs a target of the type `polars`"
            }
        }

        /** The build of an SQL text for [written], where the caller moves it to the engine [moved]. */
        fun moved(
            written: String,
            moved: String,
        ) = shouldThrow<TtrpEmitException> {
            BundleAssembler("1.0.0").build(
                source =
                    "uses world \"shop.worlds.local\"\nimport shop.orders.*\n\nraw = load(orders)\n\n" +
                        "container review(in orders, out found) target $written ${quotes}sql\n" +
                        "SELECT a.order_id FROM orders a\n$quotes\n\n" +
                        "raw -> review.orders\nreview.found -> display(found)\n",
                fileName = "moved.ttrp",
                pipelineManifest = manifest,
                modelsRoot = manifest.modelsRoot(),
                outDir = Files.createTempDirectory("ttrp-moved"),
                targetOverrides = mapOf("review" to moved),
            )
        }

        // This text says the same on both. What another one says may be read in another way, so none is moved.
        for ((written, moved) in listOf("pg" to "pl", "pl" to "pg")) {
            test("a text that was checked for `$written` is not built for `$moved`") {
                val e = moved(written, moved)
                e.id shouldBe EmitDiagnosticId.UNSUPPORTED_NODE
                e.detail shouldContain "the target of `review` was changed to `$moved` after its text was checked"
            }
        }

        test("an SQL text for a database is run as it is written") {
            val r = build("local", "pg", "${quotes}sql\nSELECT order_id FROM orders\n$quotes")
            val texts = Files.walk(r.dir).use { files -> files.filter { "$it".endsWith(".sql") }.toList() }
            withClue(texts) { texts.any { "SELECT order_id FROM orders" in Files.readString(it) } shouldBe true }
        }
    })
