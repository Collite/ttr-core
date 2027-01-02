// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.lsp.analysis.AnalysisEngine
import org.tatrman.ttrp.lsp.docs.OpenDocument
import org.tatrman.ttrp.lsp.project.ProjectContext
import org.tatrman.ttrp.lsp.project.ProjectResolver
import org.tatrman.ttrp.project.TtrpManifest

/** The editor marks a number beside a date in a step, as the build refuses it. */
class DateBesideNumberLspSpec :
    FunSpec({
        test("a number beside a date is marked where it stands") {
            val models = MetadataFixtures.erpModelsRoot()
            val manifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = models)
            val context = ProjectContext(manifest, models, emptyList())
            val engine = AnalysisEngine(ProjectResolver { context })

            fun found(condition: String): List<String> {
                val program =
                    "uses world \"acme.worlds.dev\"\n\ncontainer few(out rows) target polars {\n" +
                        "    s = load(files.raw, schema: { id: int, sold: date })\n" +
                        "    rows = s -> filter($condition)\n}\nfew.rows -> display(rows)\n"
                val analysis = engine.analyzeSource(OpenDocument("file:///dates.ttrp", program, 1, "ttrp"))
                return analysis.report.errors.map { "${it.id.id} ${it.location.line}:${it.location.column}" }
            }

            found("id > 1 and sold > 0") shouldBe listOf("TTRP-TYP-003 5:34")
            found("id > 1 and sold is not null") shouldBe emptyList()
        }
    })
