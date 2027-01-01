// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest

/** How a script reads a column that is named by its table after a join. The rows are in `SidesOnPolarsTest`. */
class PolarsSidesEmitTest :
    FunSpec({
        fun script(
            kind: String,
            then: String,
        ): String {
            val source =
                """
                uses world "acme.worlds.dev"

                raw = load(files.sales_2026, schema: sales_csv)

                container shaped(in sales, out rows) target polars {
                    a = sales -> filter(amount > 0)
                    j = a -> join(right: sales, kind: $kind, on: left.customer = right.customer)
                    $then -> rows
                }

                raw -> shaped.sales
                shaped.rows -> display(shaped_rows)
                """.trimIndent() + "\n"
            val plan =
                TtrpPipeline(
                    TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
                    MetadataFixtures.erpModelsRoot(),
                ).plan(source, "sides.ttrp")
            withClue(plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok.shouldBeTrue() }
            val island = plan.exec!!.islands.single { it.engine == "polars" }
            val emitter = PolarsGraphEmitter(plan.graph!!, plan.bound!!)
            val steps = emitter.steps(plan.graph!!.containers.getValue(island.id))
            return PolarsIslandEmitter().emit(island.name, steps).text
        }

        val copy = ".with_columns([pl.col(\"amount\").alias(\"_ttrp_of_j_1.amount\")])"

        val on = "left_on=[\"customer\"], right_on=[\"customer\"]"

        test("a column of the right table that is read later gets a copy before the join") {
            val text = script("inner", "j -> select(right.amount)")
            text shouldContain "j_1 = _join(a_1, sales$copy, $on, how=\"inner\")"
            text shouldContain ".select([pl.col(\"_ttrp_of_j_1.amount\").alias(\"amount\")])"
        }

        test("a right join runs with its inputs exchanged, and the copy is that of the left table") {
            val text = script("right", "j -> select(left.amount)")
            text shouldContain "j_1 = _join(sales, a_1$copy, $on, how=\"left\")"
            text shouldContain ".select([pl.col(\"_ttrp_of_j_1.amount\").alias(\"amount\")])"
            script("right", "j -> select(right.amount)") shouldNotContain "_ttrp_of"
        }

        test("a result has no copy, and a script that needs none has none") {
            val written = ".select(pl.all().exclude(\"^_ttrp_of_.*\$\")).write_ipc("
            script("inner", "j -> filter(right.amount > 1)") shouldContain written
            script("inner", "j -> filter(left.amount > 1)") shouldNotContain "_ttrp_of"
        }
    })
