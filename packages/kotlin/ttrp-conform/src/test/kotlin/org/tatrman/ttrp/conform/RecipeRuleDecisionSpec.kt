// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.emit.recipe.RecipeStatements
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** A decision that names a rule set, run on DuckDB over the sample; the routes are held to a query written apart. */
class RecipeRuleDecisionSpec :
    FunSpec({
        lateinit var engine: DuckDbRecipeEngine
        beforeSpec { engine = DuckDbRecipeEngine(RecipePlanted.scripts) }
        afterSpec { engine.close() }

        val root = Path.of("../ttrp-graph/src/test/resources/fixtures/recipes").toAbsolutePath().normalize()
        val plan by lazy {
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = root), root.resolve("model"))
                .plan(Files.readString(root.resolve("ruled-order.ttrp")), "ruled-order.ttrp")
        }

        test("one row per candidate, with the route its overdue invoices give") {
            plan.diagnostics.map { it.render() } shouldBe emptyList()
            val run = RecipeConform().runOn(engine, plan, RecipePlanted.AS_OF)
            run.failures shouldBe emptyMap()

            fun column(
                output: String,
                name: String,
            ) = run.outputs.getValue(output).let { t ->
                val i = t.columns.indexOfFirst { it.name == name }
                t.rows.map { it[i]?.toString() }
            }
            val owed =
                column("overdue.rows", "order_number")
                    .zip(column("overdue.rows", "open_amount"))
                    .groupBy({ it.first }, { it.second!!.toBigDecimal() })
            val tolerance = "0.01".toBigDecimal()
            val expected =
                column("placed.orders", "order_number").associateWith { o ->
                    val open = owed[o].orEmpty()
                    if (open.isEmpty() || open.reduce { x, y -> x + y } < tolerance) "release" else "keep"
                }
            val decided = column("verdict.verdict", "order_number")
            decided.size shouldBe expected.size
            decided.zip(column("verdict.verdict", "route")).toMap() shouldContainExactly expected
            // the sample has both kinds, so that the comparison says something
            expected.values.distinct().sorted() shouldContainExactly listOf("keep", "release")
        }

        test("in a bundle the decision reads the parts the other islands are") {
            val statements = RecipeStatements.plan(plan)
            val verdict = statements.single { it.island == "verdict" }
            verdict.file shouldBe "islands/verdict.verdict.duckdb.sql"
            verdict.parts.shouldNotBeEmpty()
            verdict.parts.map { it.sql } shouldContainExactly
                listOf("placed", "overdue").map { i -> statements.single { it.island == i }.sql }
            verdict.params shouldContainExactly listOf("tolerance")
            verdict.columns.map { it.name } shouldContainExactly
                listOf(
                    "order_number",
                    "route",
                    "because",
                    "amount_owed",
                    "ttr_refused",
                    "ttr_refused_names",
                    "ttr_explain",
                )
        }
    })
