// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.emit.recipe.RecipeStatements
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** A shared context read on DuckDB for the candidates alone, and the statements over contexts that a run fills. */
class RecipeContextFormsSpec :
    FunSpec({
        lateinit var engine: DuckDbRecipeEngine
        beforeSpec { engine = DuckDbRecipeEngine(RecipePlanted.scripts) }
        afterSpec { engine.close() }

        val root = Path.of("../ttrp-graph/src/test/resources/fixtures/recipes").toAbsolutePath().normalize()
        val pipeline by lazy {
            val dir = Files.createTempDirectory("recipes-with-shared-contexts")
            root.resolve("model").toFile().copyRecursively(dir.resolve("model").toFile())
            root.resolve("shared").toFile().copyRecursively(dir.resolve("model/hartland/shared").toFile())
            Files.copy(root.resolve("rule_sets.ttrp"), dir.resolve("rule_sets.ttrp"))
            Files.copy(root.resolve("shared/typing_rules.ttrp"), dir.resolve("typing_rules.ttrp"))
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }

        fun plan(
            file: String,
            change: (String) -> String = { it },
        ) = pipeline.plan(change(Files.readString(root.resolve(file))), file).also { p ->
            p.diagnostics.map { it.render() }.shouldBeEmpty()
        }

        test("the read of a shared context stays inside the candidates") {
            val all = RecipeConform().runOn(engine, plan("shared-order.ttrp"), RecipePlanted.AS_OF)
            all.failures shouldBe emptyMap()

            fun rows(
                run: RecipeConform.EngineRun,
                output: String,
                vararg names: String,
            ) = run.outputs.getValue(output).let { t ->
                val at = names.map { n -> t.columns.indexOfFirst { it.name == n } }
                t.rows.map { r -> at.map { r[it]?.toString() } }
            }
            val customerOf = rows(all, "placed.orders", "order_number", "customer").associate { it[0] to it[1] }
            val read = rows(all, "overdue.rows", "order_number", "customer", "invoice_id")
            read.shouldNotBeEmpty()
            read.forEach { (order, customer, _) -> customerOf[order] shouldBe customer }

            // with one candidate, exactly that candidate's rows
            val one = read.first()[0]!!
            val narrowed = plan("shared-order.ttrp") { it.replace("o.state = 'placed'", "o.order_number = $one") }
            rows(
                RecipeConform().runOn(engine, narrowed, RecipePlanted.AS_OF),
                "overdue.rows",
                "order_number",
                "customer",
                "invoice_id",
            ) shouldContainExactlyInAnyOrder read.filter { it[0] == one }
        }

        test("the bound of the read stands in the statement") {
            val s = RecipeStatements.plan(plan("shared-order.ttrp")).single { it.island == "overdue" }
            s.sql shouldContain "INNER JOIN"
            s.parts.shouldBeEmpty()
        }

        test("a decision reads the answers of an LLM call as a table of the context's name") {
            val statements = RecipeStatements.plan(plan("typed-order.ttrp"))
            statements.map { it.island } shouldContainExactly listOf("placed", "verdict")
            val verdict = statements.last()
            verdict.contexts shouldContainExactly listOf("typing")
            verdict.file shouldBe "islands/verdict.verdict.duckdb.sql"
            verdict.sql shouldContain "\"typing\""
        }

        test("a decision reads a given set as a table of the context's name") {
            val given =
                plan("shared-order.ttrp") {
                    it.replace(
                        "context overdue(in orders, out rows) query overdue_invoices per customer",
                        "context overdue given schema given_invoices",
                    )
                }
            val verdict = RecipeStatements.plan(given).single { it.island == "verdict" }
            verdict.contexts shouldContainExactly listOf("overdue")
        }
    })
