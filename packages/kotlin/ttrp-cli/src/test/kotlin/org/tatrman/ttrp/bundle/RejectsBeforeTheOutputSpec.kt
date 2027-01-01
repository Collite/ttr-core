// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * A recipe's decision reads the output of its candidates and its contexts, never their rejected rows: wherever a head
 * declares them and wherever a step fills them. The right rows here are the open invoices of the placed orders, and the
 * paid invoices and the held orders are another step or the rejected rows.
 */
class RejectsBeforeTheOutputSpec :
    FunSpec({
        val recipes =
            ActionDisplayBundleTest.locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val base = Files.readString(recipes.resolve("base-order.ttrp"))
        val heads = listOf("err rejects, out %s", "out %s, err rejects")

        /** [text] with the part from [from] to [to] replaced by [by]. */
        fun replaced(
            text: String,
            from: String,
            to: String,
            by: String,
        ) = text.substring(0, text.indexOf(from)) + by + text.substring(text.indexOf(to))

        fun named(name: String?) = name?.plus(" = ").orEmpty()

        fun invoices(
            status: String,
            name: String? = null,
        ) = "        ${named(name)}j -> filter(status = \"$status\") -> select(order_number, invoice_id)\n"

        fun orders(
            state: String,
            name: String? = null,
        ) = "        ${named(name)}o -> filter(state = \"$state\") -> select(order_number, customer, value, state)\n"

        /** The recipe whose context `overdue` declares [ports] and ends with [steps]. */
        fun withContext(
            ports: String,
            vararg steps: String,
        ) = replaced(
            base,
            "    context overdue",
            "    decision verdict",
            "    context overdue(in orders, $ports) target erp {\n" +
                "        i = load(er.entity.invoice) -> select(customer, invoice_id, status)\n" +
                "        j = join(left: orders, right: i, type: inner, on: left.customer = right.customer)\n" +
                steps.joinToString("") + "    }\n\n",
        )

        /** The recipe whose candidates declare [ports] and end with [steps]. */
        fun withCandidates(
            ports: String,
            vararg steps: String,
        ) = replaced(
            base,
            "    candidates placed",
            "    context overdue",
            "    candidates placed($ports) target erp {\n        o = load(er.entity.order)\n" +
                steps.joinToString("") + "    }\n\n",
        )

        /** The statements of the bundle that [recipe] is built into. */
        fun statements(recipe: String): Map<String, String> {
            val built =
                BundleAssembler("1.0.0").build(
                    source = recipe,
                    fileName = "order.ttrp",
                    pipelineManifest = TtrpManifest(world = "hartland.worlds.demo", manifestDir = recipes),
                    modelsRoot = recipes.resolve("model"),
                    outDir = Files.createTempDirectory("ttrp-rejects-first"),
                )
            return Files.list(built.dir.resolve("islands")).use { files ->
                files.sorted().toList().associate { file: Path -> "${file.fileName}" to Files.readString(file) }
            }
        }

        /** The decision of [recipe] asks for each of [right] and for none of [wrong]. */
        fun decides(
            recipe: String,
            right: List<String>,
            wrong: List<String>,
        ): Map<String, String> {
            val verdict = statements(recipe).filterKeys { it.startsWith("verdict.") }
            verdict.shouldNotBeEmpty()
            withClue(recipe + verdict.entries.joinToString("\n") { "--- ${it.key}\n${it.value}" }) {
                for (statement in verdict.values) {
                    right.forEach { statement shouldContain it }
                    wrong.forEach { statement shouldNotContain it }
                }
            }
            return verdict
        }

        /** [recipe] is refused with one message, which has [words], and with no advice on another matter beside it. */
        fun refused(
            recipe: String,
            words: String,
        ) = withClue(recipe) {
            val said = shouldThrow<BundleAssembler.BundleRefused> { statements(recipe) }.diagnostics
            said.joinToString("\n") { "${it.severity} ${it.id.id} ${it.message}" } shouldStartWith "ERROR $words"
            said.size shouldBe 1
        }

        fun withoutValue(
            recipe: String,
            output: String,
        ) = refused(recipe, "TTRP-CTL-008 `$output` is read and has no value")

        fun withoutName(recipe: String) = refused(recipe, "TTRP-CTL-009 nobody gets the rows of this step")

        val right = decides(withContext("out rows", invoices("open", "rows")), listOf("'open'"), listOf("'paid'"))

        for ((name, steps) in listOf(
            "a step that nobody reads" to arrayOf(invoices("open", "rows"), invoices("paid", "other")),
            "rejected rows with a value" to arrayOf(invoices("open", "rows"), invoices("paid", "rejects")),
            "the output last" to arrayOf(invoices("paid", "other"), invoices("open", "rows")),
            "the output last, without a name" to arrayOf(invoices("paid", "rejects"), invoices("open")),
        )) {
            for (ports in heads.map { it.format("rows") }) {
                test("a context with $ports, $name: the decision reads the output") {
                    decides(withContext(ports, *steps), listOf("'open'"), listOf("'paid'")) shouldBe right
                }
            }
        }

        test("a step without a name before the switch of a decision is refused, for the switch reads a name") {
            val switch = "        v -> switch {"
            base.split(switch).size shouldBe 2
            withoutName(base.replace(switch, "        v -> filter(n_due = 0)\n$switch"))
        }

        for (ports in heads.map { it.format("orders") }) {
            test("candidates with $ports: the recipe takes the output") {
                for (steps in listOf(
                    arrayOf(orders("placed", "orders"), orders("held", "rejects")),
                    arrayOf(orders("held", "rejects"), orders("placed", "orders")),
                    arrayOf(orders("held", "rejects"), orders("placed")),
                )) {
                    decides(withCandidates(ports, *steps), listOf("'placed'"), listOf("'held'"))
                }
            }

            test("candidates with $ports: a last step that fills the rejected rows is refused") {
                val held = orders("held", "rejects")
                withoutValue(withCandidates(ports, orders("placed", "other"), held), "placed.orders")
                withoutName(withCandidates(ports, orders("placed"), held))
            }
        }

        test("a context that reads the rejected rows of a step is refused, for a statement has none") {
            val ready = "        k = j -> select(order_number, invoice_id, status)\n"
            for (reads in listOf(
                "        rows = k.rejects -> filter(status = \"open\") -> select(order_number, invoice_id)\n",
                "        rows = k.rejects\n",
            )) {
                refused(withContext("out rows", ready, reads), "TTRP-RJ-101 `k#1` never hands over a rejected row")
            }
        }

        for (ports in heads.map { it.format("rows") }) {
            test("a context with $ports: a last step that fills the rejected rows is refused") {
                val paid = invoices("paid", "rejects")
                withoutValue(withContext(ports, invoices("open", "other"), paid), "overdue.rows")
                withoutName(withContext(ports, invoices("open"), paid))
            }

            test("two contexts with $ports, one behind the other: the decision reads the outputs of both") {
                val decision = "    decision verdict(in orders, in "
                val second =
                    "    context kept(in overdue, $ports) target erp {\n" +
                        "        rows = overdue -> filter(invoice_id > 7)\n" +
                        "        rejects = overdue -> filter(invoice_id < 3)\n    }\n\n"
                val recipe =
                    withContext(ports, invoices("open", "rows"), invoices("paid", "rejects"))
                        .replace("${decision}overdue)", "$second${decision}kept)")
                        .replace("n_due = overdue ->", "n_due = kept ->")
                        .replace("detail: overdue", "detail: kept")
                decides(recipe, listOf("'open'", "> 7"), listOf("'paid'", "< 3"))
            }
        }
    })
