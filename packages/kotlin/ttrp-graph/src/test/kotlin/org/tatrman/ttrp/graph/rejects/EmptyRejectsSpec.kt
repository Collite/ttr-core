// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.rejects

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.rewrite.RejectElaboration
import org.tatrman.ttrp.project.TtrpManifest

/**
 * Who reads the rejected rows of a step that can never reject gets a stream without a row: inside the container of the
 * step and outside it. An emitter looks for the rows of a step and not for its port, so a wire that is left on
 * `rejects` would hand over the step's own rows.
 */
class EmptyRejectsSpec :
    FunSpec({
        val plain = "k = s -> calc { twice = amount * 2 }"
        val cast = "k = s -> calc { n = cast(customer as int) }"

        fun plan(
            ports: String,
            vararg body: String,
        ): TtrpPipeline.PlanResult {
            val program =
                "uses world \"acme.worlds.dev\"\n\ncontainer few($ports) target polars {\n" +
                    "    s = load(files.sales_2026, schema: sales_csv)\n" +
                    body.joinToString("") { "    $it\n" } + "}\n" +
                    Regex("(?:out|err) (\\w+)").findAll(ports).joinToString("") {
                        "few.${it.groupValues[1]} -> display(${it.groupValues[1]})\n"
                    }
            val manifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot())
            val plan = TtrpPipeline(manifest, MetadataFixtures.erpModelsRoot()).plan(program, "few.ttrp")
            withClue(program + plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok shouldBe true }
            return plan
        }

        fun TtrpGraph.before(nodeId: String): PortRef =
            edges.single { it.kind == EdgeKind.DATA && it.to.nodeId == nodeId }.from

        /** The step that gives the rows of the output [port], and the one that lets no row through before it. */
        fun TtrpGraph.emptyBehind(port: String): Pair<Project, Filter> {
            val outputs = containers.values.single().portMapping
            val given = nodes.getValue(outputs.getValue(port).nodeId) as Project
            return given to nodes.getValue(before(given.id).nodeId) as Filter
        }

        fun TtrpGraph.wiresToRejects() =
            edges.map { it.from.port } + containers.values.flatMap { c -> c.portMapping.values.map { it.port } }

        fun TtrpPipeline.PlanResult.warnings() =
            diagnostics.filter { it.severity == Severity.WARNING }.map { it.id.id to it.location.line }

        test("an output takes them: what the step reads, no row, and the two columns of a rejection") {
            val plan = plan("out rows, err rejects", plain, "rows = filter(k, amount > 0)", "rejects = k.rejects")
            val graph = plan.graph!!
            val (given, none) = graph.emptyBehind("rejects")
            given.aliases shouldBe listOf("_ttrp_reject_code", "_ttrp_reject_expr")
            given.passthrough shouldBe true
            graph.nodes
                .getValue(graph.before(none.id).nodeId)
                .label
                .substringBefore('#') shouldBe "s"
            plan.warnings() shouldBe listOf("TTRP-RJ-101" to 5)
        }

        test("a step of the same container reads them: it reads no row, and not those of the step") {
            val reads = "odd = k.rejects -> filter(amount > 0)"
            val graph = plan("out rows, out odd", plain, "rows = filter(k, amount > 0)", reads).graph!!
            val odd =
                graph.containers.values
                    .single()
                    .portMapping
                    .getValue("odd")
            val given = graph.before(odd.nodeId).nodeId
            val step = graph.synthProvenance[given]
            given shouldBe "${step}_reject"
            graph.before(given).nodeId shouldBe "${step}_none"
            graph.wiresToRejects() shouldNotContain "rejects"
        }

        test("a display in the container reads them") {
            val graph = plan("out rows", plain, "rows = filter(k, amount > 0)", "k.rejects -> display(bad)").graph!!
            graph.wiresToRejects() shouldNotContain "rejects"
        }

        test("the rejected rows of a step behind rejected rows, on both orders of the statements") {
            for (steps in listOf(
                listOf(plain, "m = k.rejects -> filter(amount > 0)", "rows = m.rejects -> filter(amount > 1)"),
                listOf("m = s -> filter(amount > 0)", "k = m.rejects -> filter(amount > 0)", "rows = k.rejects"),
            )) {
                val graph = plan("out rows", *steps.toTypedArray()).graph!!
                graph.wiresToRejects() shouldNotContain "rejects"
                graph.synthProvenance.keys.count { it.endsWith("_none") } shouldBe 2
            }
        }

        test("a step with several inputs, and a load: the columns of its own rows") {
            for (step in listOf(
                "k = join(left: s, right: s, on: left.customer = right.customer, type: inner)",
                "k = union(s, s)",
            )) {
                val graph = plan("out rows", step, "rows = k.rejects -> filter(amount > 1)").graph!!
                val none = graph.nodes.values.single { it.id.endsWith("_none") }
                graph.before(none.id).nodeId shouldBe graph.synthProvenance[none.id]
            }
            val graph = plan("out rows", "rows = s.rejects -> filter(amount > 0)").graph!!
            graph.wiresToRejects() shouldNotContain "rejects"
        }

        test("a step that can reject stays as it is, with a row or without one in a run") {
            val plan = plan("out rows, err rejects", cast, "rows = filter(k, n > 0)", "rejects = k.rejects")
            val graph = plan.graph!!
            graph.synthProvenance.keys
                .filter { it.endsWith("_none") }
                .shouldBeEmpty()
            plan.warnings().shouldBeEmpty()
            val authored = graph.synthProvenance.values.toSet()
            RejectElaboration.neverRejects(graph, authored.single()) shouldBe false
        }

        test("rejected rows that nobody reads add nothing and say nothing") {
            val plan = plan("out rows", plain, "rows = filter(k, amount > 0)")
            plan.graph!!.synthProvenance shouldBe emptyMap()
            plan.warnings().shouldBeEmpty()
        }
    })
