// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.lsp.analysis.AnalysisEngine
import org.tatrman.ttrp.lsp.docs.OpenDocument
import org.tatrman.ttrp.lsp.project.ProjectContext
import org.tatrman.ttrp.lsp.project.ProjectResolver
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/** The editor refuses what the build refuses: a step on PostgreSQL that divides a column without a type. */
class UntypedQuotientSpec :
    FunSpec({
        test("a column without a type is marked where a step divides it") {
            val models = tempdir("quotient").toPath()
            val from = MetadataFixtures.erpModelsRoot()
            Files.walk(from).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach {
                    val target = models.resolve("${from.relativize(it)}")
                    Files.createDirectories(target.parent)
                    val text = Files.readString(it).replace("amount: float }", "amount: float, heap: heaps }")
                    Files.writeString(target, text)
                }
            }
            val manifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = models)
            val context = ProjectContext(manifest, models, emptyList())
            val engine = AnalysisEngine(ProjectResolver { context })

            fun found(quotient: String): List<String> {
                val program =
                    "uses world \"acme.worlds.dev\"\n\ncontainer few(out rows) target erp_pg {\n" +
                        "    s = load(files.sales_2026, schema: sales_csv)\n" +
                        "    rows = s -> calc { z = $quotient }\n}\nfew.rows -> display(rows)\n"
                val analysis = engine.analyzeSource(OpenDocument("file:///quotient.ttrp", program, 1, "ttrp"))
                return analysis.report.errors.map { "${it.id.id} ${it.location.line}:${it.location.column}" }
            }

            found("heap / 2") shouldBe listOf("TTRP-EXP-010 5:27")
            found("amount / 2") shouldBe emptyList()
        }
    })
