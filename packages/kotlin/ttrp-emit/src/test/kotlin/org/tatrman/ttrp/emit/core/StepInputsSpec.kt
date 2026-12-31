// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.core

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.polars.PolarsGraphEmitter
import org.tatrman.ttrp.emit.sql.SqlGraphEmitter
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.project.TtrpManifest

/** A step that comes to an emitter without one of its tables is told with its operation and its place. */
class StepInputsSpec :
    FunSpec({
        val sales = "load(files.sales_2026, schema: sales_csv)"
        val body =
            "{\n    a = $sales -> filter(region = \"eu\")\n    b = $sales -> filter(region = \"us\")\n" +
                "    a -> join(right: b, kind: inner, on: left.region = right.region) -> select(left.customer) -> o\n}"

        fun plan(target: String) =
            TtrpPipeline(
                TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
                MetadataFixtures.erpModelsRoot(),
            ).plan("uses world \"acme.worlds.dev\"\n\ncontainer c(out o) target $target $body\n", "steps.ttrp")

        fun emit(
            target: String,
            change: (TtrpGraph, Join) -> TtrpGraph,
        ) {
            val plan = plan(target)
            val whole = plan.graph!!
            val changed =
                change(
                    whole,
                    whole.nodes.values
                        .filterIsInstance<Join>()
                        .single(),
                )
            val container = changed.containers.values.single { it.label == "c" }
            if (target == "polars") {
                PolarsGraphEmitter(changed, plan.bound!!).steps(container)
            } else {
                SqlGraphEmitter(changed, plan.bound!!).plansByOutput(container)
            }
        }

        test("each emitter names a join without its right table, and one that reads another container") {
            assertSoftly {
                for (target in listOf("polars", "erp_pg")) {
                    withClue(target) {
                        val without =
                            shouldThrow<TtrpEmitException> {
                                emit(target) { g, join ->
                                    g.copy(edges = g.edges.filterNot { it.to == PortRef(join.id, PortNames.RIGHT) })
                                }
                            }
                        without.id shouldBe EmitDiagnosticId.UNSUPPORTED_NODE
                        without.detail shouldContain "`join`"
                        without.detail shouldContain "has no right table in `c`"
                        without.location?.line shouldBe 6

                        val elsewhere =
                            shouldThrow<TtrpEmitException> {
                                emit(target) { g, join ->
                                    val to = PortRef(join.id, PortNames.RIGHT)
                                    val other = PortRef("n99", PortNames.OUT)
                                    g.copy(edges = g.edges.map { if (it.to == to) it.copy(from = other) else it })
                                }
                            }
                        elsewhere.detail shouldContain "reads `n99`, which is no step and no input of `c`"
                    }
                }
            }
        }
    })
