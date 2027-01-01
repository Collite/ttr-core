// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * A recipe's decision reads the output of a context, wherever the context declares its rejected rows. The context here
 * gives the open invoices, and the paid ones are another step or its rejected rows.
 */
class RejectsBeforeTheOutputSpec :
    FunSpec({
        val recipes =
            ActionDisplayBundleTest.locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val base = Files.readString(recipes.resolve("base-order.ttrp"))

        fun invoices(
            status: String,
            name: String,
        ) = "        $name = j -> filter(status = \"$status\") -> select(order_number, invoice_id)\n"

        /** The statements of the recipe whose context `overdue` declares [ports] and ends with [steps]. */
        fun statements(
            ports: String,
            vararg steps: String,
        ): Map<String, String> {
            val from = base.indexOf("    context overdue")
            val to = base.indexOf("    decision verdict")
            val context =
                "    context overdue(in orders, $ports) target erp {\n" +
                    "        i = load(er.entity.invoice) -> select(customer, invoice_id, status)\n" +
                    "        j = join(left: orders, right: i, type: inner, on: left.customer = right.customer)\n" +
                    steps.joinToString("") + "    }\n\n"
            val built =
                BundleAssembler("1.0.0").build(
                    source = base.substring(0, from) + context + base.substring(to),
                    fileName = "order.ttrp",
                    pipelineManifest = TtrpManifest(world = "hartland.worlds.demo", manifestDir = recipes),
                    modelsRoot = recipes.resolve("model"),
                    outDir = Files.createTempDirectory("ttrp-rejects-first"),
                )
            return Files.list(built.dir.resolve("islands")).use { files ->
                files.sorted().toList().associate { file: Path -> "${file.fileName}" to Files.readString(file) }
            }
        }

        val right = statements("out rows", invoices("open", "rows"))

        for ((name, steps) in listOf(
            "a step that nobody reads" to arrayOf(invoices("open", "rows"), invoices("paid", "other")),
            "rejected rows with a value" to arrayOf(invoices("open", "rows"), invoices("paid", "rejects")),
            "the output last" to arrayOf(invoices("paid", "other"), invoices("open", "rows")),
        )) {
            for (ports in listOf("err rejects, out rows", "out rows, err rejects")) {
                test("$ports, $name: the decision reads the output") {
                    val found = statements(ports, *steps)
                    found.shouldNotBeEmpty()
                    val verdict = found.filterKeys { it.startsWith("verdict.") }
                    verdict.shouldNotBeEmpty()
                    withClue(verdict.entries.joinToString("\n") { "--- ${it.key}\n${it.value}" }) {
                        verdict.values.forEach { it shouldContain "'open'" }
                        verdict.values.forEach { it shouldNotContain "'paid'" }
                        verdict shouldBe right.filterKeys { it.startsWith("verdict.") }
                    }
                }
            }
        }
    })
