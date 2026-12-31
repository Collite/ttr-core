// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.emit.polars.PolarsGraphEmitter
import org.tatrman.ttrp.emit.polars.PolarsIslandEmitter
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.sql.DriverManager

/** `distinct()` in a program: each row once, with its columns, on a database and in Polars. */
class DistinctProgramSpec :
    FunSpec({
        fun planned(program: String): TtrpPipeline.PlanResult {
            val plan =
                TtrpPipeline(
                    TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
                    MetadataFixtures.erpModelsRoot(),
                ).plan("uses world \"acme.worlds.dev\"\n\n$program\n", "distinct.ttrp")
            withClue(plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok.shouldBeTrue() }
            return plan
        }

        fun plan(
            engine: String,
            chain: String,
        ) = planned(
            "container c(out o) target $engine {\n" +
                "    load(files.sales_2026, schema: sales_csv) -> $chain -> o\n}",
        )

        fun script(plan: TtrpPipeline.PlanResult): String {
            val graph = plan.graph!!
            val island = plan.exec!!.islands.single { it.engine == "polars" }
            val steps = PolarsGraphEmitter(graph, plan.bound!!).steps(graph.containers.getValue(island.id))
            return PolarsIslandEmitter().emit(island.name, steps).text
        }

        /** The rows that the statement of [chain] gives over a small `sales_2026`. */
        fun rows(chain: String): List<List<String?>> {
            val plan = plan("erp_pg", chain)
            val sql =
                SqlIslandEmitter(plan.bound!!)
                    .emit(plan.exec!!.islands.single { it.engine == "erp_pg" }, plan.graph!!)
                    .text
            return DriverManager.getConnection("jdbc:duckdb:").use { db ->
                db.createStatement().use { statement ->
                    statement.execute("CREATE TABLE sales_2026 (customer VARCHAR, region VARCHAR, amount INTEGER)")
                    statement.execute(
                        "INSERT INTO sales_2026 VALUES ('1', 'eu', 10), ('1', 'eu', 20), ('1', 'us', 5), " +
                            "(NULL, 'eu', 1), (NULL, 'eu', 2), ('2', 'us', 7), ('2', 'us', 7)",
                    )
                    withClue(sql) {
                        statement.executeQuery(sql).use { rs ->
                            buildList {
                                while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getString(it) })
                            }
                        }
                    }
                }
            }
        }

        test("a statement has each row once") {
            rows("select(region) -> distinct()") shouldContainExactlyInAnyOrder listOf(listOf("eu"), listOf("us"))
            rows("select(customer, region) -> distinct()") shouldContainExactlyInAnyOrder
                listOf(listOf("1", "eu"), listOf("1", "us"), listOf(null, "eu"), listOf("2", "us"))
        }

        test("what stands after it reads its columns") {
            rows("select(customer, region) -> distinct() -> filter(region = \"us\") -> select(customer)")
                .shouldContainExactlyInAnyOrder(listOf(listOf("1"), listOf("2")))
        }

        test("a Polars script takes the unique rows") {
            val script = script(plan("polars", "select(customer, region) -> distinct()"))
            withClue(script) {
                script shouldContain ".unique(maintain_order=True)"
                script shouldNotContain ".select([])"
            }
        }

        test("in Polars a UNION gives each row once, and a UNION ALL every row") {
            fun of(words: String): String {
                val q = "\"\"\""
                val side = "SELECT s.region FROM sales s"
                return script(
                    planned(
                        "raw = load(files.sales_2026, schema: sales_csv)\n" +
                            "container c(in sales, out rows) target polars ${q}sql\n$side $words $side\n$q\n" +
                            "raw -> c.sales\nc.rows -> display(c_rows)",
                    ),
                )
            }
            for ((words, once) in mapOf("UNION" to true, "UNION ALL" to false)) {
                val script = of(words)
                withClue(script) {
                    script shouldContain "pl.concat("
                    (".unique(" in script) shouldBe once
                }
            }
        }
    })
