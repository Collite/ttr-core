// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest

/**
 * AU-core-P1 (review-115 m12): a TTR-SQL select item's `AS alias` names the projected column on the graph path —
 * a SQL fragment the planner places on Polars emits `.alias("<name>")`, not an engine default like `_expr1`.
 */
class SqlAliasPolarsEmitTest :
    FunSpec({
        test("a SQL fragment's aliased computed column keeps its name in the Polars script") {
            val script = script("SELECT s.customer, s.amount * 2 AS doubled FROM sales s")
            withClue(script) {
                script shouldContain ".alias(\"doubled\")"
                script shouldNotContain "_expr"
            }
        }

        test("an IN (SELECT …) on a table with its full name is refused with what can be written instead") {
            val text = "SELECT a.account_id FROM erp.accounts a WHERE a.account_id IN (SELECT s.customer FROM sales s)"
            val refusal = shouldThrow<TtrpEmitException> { script(text) }
            refusal.detail shouldContain "with its full name"
            refusal.suggestedAlternative!! shouldContain "into a WITH"
            val read = "WITH t AS (SELECT a.account_id FROM erp.accounts a)\n${text.replace("erp.accounts", "t")}"
            script(read) shouldContain "how=\"semi\""
        }
    })

private fun script(text: String): String {
    val quotes = "\"\"\""
    val source =
        """
        uses world "acme.worlds.dev"

        raw = load(files.sales_2026, schema: sales_csv)

        container shaped(in sales, out rows) target polars ${quotes}sql
        TEXT
        $quotes

        raw -> shaped.sales
        shaped.rows -> display(shaped_rows)
        """.trimIndent().replace("TEXT", text) + "\n"
    val plan =
        TtrpPipeline(
            TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
            MetadataFixtures.erpModelsRoot(),
        ).plan(source, "alias.ttrp")
    withClue(plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok.shouldBeTrue() }
    val g = plan.graph!!
    val island = plan.exec!!.islands.single { it.engine == "polars" }
    val container = g.containers.getValue(island.id)
    val emitter = PolarsGraphEmitter(g, plan.bound!!)
    return PolarsIslandEmitter()
        .emit(island.name, emitter.steps(container), partitions = emitter.partitions(container))
        .text
}
