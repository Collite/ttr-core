// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.sql.DriverManager

/** A TTR-pandas program on a database groups and sorts by the column of the table that the key names. */
class SidesOfKeysSpec :
    FunSpec({
        /** The rows of [chain] over `j`: each sale beside that whose customer has the name of its region. */
        fun rows(chain: String): List<String> {
            val q = "\"\"\""
            val program =
                "uses world \"acme.worlds.dev\"\n\n" +
                    "container c(out o) target erp_pg ${q}pandas\n" +
                    "s = load(files.sales_2026, schema: sales_csv)\n" +
                    "j = s.join(right: s, type: inner, on: left.region == right.customer)\n" +
                    "$chain\n$q\n"
            val plan =
                TtrpPipeline(
                    TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot()),
                    MetadataFixtures.erpModelsRoot(),
                ).plan(program, "keys.ttrp")
            withClue(plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok.shouldBeTrue() }
            val island = plan.exec!!.islands.single { it.engine == "erp_pg" }
            val sql = SqlIslandEmitter(plan.bound!!).emit(island, plan.graph!!).text
            return DriverManager.getConnection("jdbc:duckdb:").use { db ->
                db.createStatement().use { statement ->
                    statement.execute("CREATE TABLE sales_2026 (customer VARCHAR, region VARCHAR, amount INTEGER)")
                    statement.execute(
                        "INSERT INTO sales_2026 VALUES ('a', 'b', 1), ('b', 'x', 5), ('c', 'd', 2), ('d', 'y', 4)",
                    )
                    withClue(sql) {
                        statement.executeQuery(sql).use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add((1..rs.metaData.columnCount).joinToString("/") { rs.getString(it) ?: "-" })
                                }
                            }
                        }
                    }
                }
            }
        }

        test("a key of a grouping") {
            rows("j.aggregate(by: right.region, n: count(left.amount))") shouldContainExactlyInAnyOrder
                listOf("x/1", "y/1")
            rows("j.aggregate(by: left.region, n: count(left.amount))") shouldContainExactlyInAnyOrder
                listOf("b/1", "d/1")
        }

        test("a key of a sort") {
            rows("j.sort(by: right.amount, dir: desc).limit(1).select(left.customer)") shouldBe listOf("a")
            rows("j.sort(by: left.amount, dir: desc).limit(1).select(left.customer)") shouldBe listOf("c")
        }
    })
