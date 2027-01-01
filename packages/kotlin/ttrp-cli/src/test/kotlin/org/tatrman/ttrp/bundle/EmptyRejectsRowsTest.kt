// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * The rejected rows of a step that can never reject are no rows, with the columns and the types of the rejected rows of
 * a step that can: where an output takes them, where a step of the container reads them, and where a join or a union
 * puts them beside others. On Polars and on PostgreSQL, over the seven sales of `sales_2026.csv`.
 *
 * A case runs where its engine is: Polars with `python3`, `polars` and `pyarrow`, PostgreSQL with `TTRP_CONFORM_PG=1`
 * and `TTR_CONN_ERP_PG`. Without them it prints a SKIP line, and compares the program's script alone.
 */
class EmptyRejectsRowsTest :
    FunSpec({
        /** The environment for the scripts of [engine], or null where it is not there. */
        fun environment(engine: String): Map<String, String>? {
            if (engine == "polars") {
                val why = IslandRun.polarsMissing() ?: return emptyMap()
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                return null
            }
            if (System.getenv("TTRP_CONFORM_PG") == "1") {
                val name = "TTR_CONN_ERP_PG"
                return mapOf(name to checkNotNull(System.getenv(name)) { "TTRP_CONFORM_PG=1 without $name" })
            }
            System.err.println("SKIP: TTRP_CONFORM_PG != 1, the rejected rows on PostgreSQL were not compared.")
            return null
        }

        val plain = "k = s -> calc { twice = amount * 2 }"
        val cast = "c = s -> calc { n = cast(customer as int) }"

        /** What each output of a container with [ports] and [body] shows on [engine], or null where it is not there. */
        fun shown(
            engine: String,
            ports: String,
            vararg body: String,
        ): Map<String, IslandRun.ArrowFile>? {
            val outputs = Regex("(?:out|err) (\\w+)").findAll(ports).map { it.groupValues[1] }.toList()
            val bundle =
                HandOverPrograms.build(
                    "container few($ports) target $engine {\n    s = load(files.sales_2026, schema: sales_csv)\n" +
                        body.joinToString("") { "    $it\n" } + "}\n" +
                        outputs.joinToString("\n") { "few.$it -> display($it)" },
                )
            val run = IslandRun.run(bundle.dir, "islands/few.py", environment(engine) ?: return null)
            withClue(run.output) { run.exitCode shouldBe 0 }
            val read = IslandRun.read(bundle.dir, outputs.map { "out/$it.arrow" })
            return outputs.associateWith { read.getValue("out/$it.arrow") }
        }

        fun IslandRun.ArrowFile.customers() = rows.map { it["customer"] }

        for (engine in listOf("polars", "erp_pg")) {
            test("$engine: an output and a step get no row, in the columns of a step that rejects") {
                val found =
                    shown(
                        engine,
                        "out rows, out odd, out real, err rejects",
                        plain,
                        cast,
                        "rows = filter(k, amount > 0)",
                        "odd = k.rejects -> filter(amount > 0)",
                        "real = c.rejects -> filter(amount > 0)",
                        "rejects = k.rejects",
                    )
                if (found != null) {
                    found.getValue("rows").rows.size shouldBe 6
                    found.getValue("real").customers() shouldContainExactlyInAnyOrder listOf("abc", "12x")
                    for (output in listOf("odd", "rejects")) {
                        withClue(output) {
                            found.getValue(output).rows shouldBe emptyList()
                            found.getValue(output).fields shouldBe found.getValue("real").fields
                        }
                    }
                }
            }

            test("$engine: a join finds no row there") {
                val found =
                    shown(
                        engine,
                        "out both, out all",
                        "k = s -> calc { twice = amount * 2 } -> select(customer, twice)",
                        "none = k.rejects -> select(customer, twice, _ttrp_reject_code)",
                        "both = join(left: s, right: none, on: left.customer = right.customer, type: inner)" +
                            " -> select(customer, amount)",
                        "all = join(left: s, right: none, on: left.customer = right.customer, type: left)" +
                            " -> select(region, twice)",
                    )
                if (found != null) {
                    found.getValue("both").rows shouldBe emptyList()
                    found.getValue("all").rows.size shouldBe 7
                    for (row in found.getValue("all").rows) row["twice"].shouldBeNull()
                }
            }

            test("$engine: a step that can reject and rejects nothing in a run gives no row, as until now") {
                val found =
                    shown(
                        engine,
                        "out rows, err rejects",
                        "good = filter(s, customer = \"1\")",
                        "c = good -> calc { n = cast(customer as int) }",
                        "rows = filter(c, n > 0)",
                        "rejects = c.rejects",
                    )
                if (found != null) {
                    found.getValue("rows").customers() shouldBe listOf("1")
                    found.getValue("rejects").rows shouldBe emptyList()
                    found.getValue("rejects").fields.map { it.first } shouldContainExactlyInAnyOrder
                        listOf("customer", "region", "amount", "_ttrp_reject_code", "_ttrp_reject_expr")
                }
            }
        }

        test("polars: a union with the rejected rows of another step has those, on either side") {
            val found =
                shown(
                    "polars",
                    "out one, out two",
                    plain,
                    cast,
                    "one = union(k.rejects, c.rejects)",
                    "two = union(c.rejects, k.rejects)",
                )
            for (file in found.orEmpty().values) {
                file.customers() shouldContainExactlyInAnyOrder listOf("abc", "12x")
                file.rows.map { it["_ttrp_reject_code"] }.toSet() shouldBe setOf("TTRP-RJ-001")
            }
        }

        test("both engines: PostgreSQL hands no row on, and a union on Polars takes it beside others") {
            val bundle =
                HandOverPrograms.build(
                    "container few(out none, out some) target erp_pg {\n" +
                        "    s = load(files.sales_2026, schema: sales_csv)\n    $plain\n    $cast\n" +
                        "    none = k.rejects -> filter(amount > 0)\n    some = c.rejects -> filter(amount > 0)\n}\n" +
                        "container both(in a, in b, out found) target polars {\n    found = union(a, b)\n}\n" +
                        "few.none -> both.a\nfew.some -> both.b\nboth.found -> display(found)",
                )
            if (environment("polars") == null) return@test
            val env = environment("erp_pg") ?: return@test
            for (island in listOf("islands/few.py", "islands/both.py")) {
                val run = IslandRun.run(bundle.dir, island, env)
                withClue(run.output) { run.exitCode shouldBe 0 }
            }
            val found = IslandRun.read(bundle.dir, listOf("out/found.arrow")).getValue("out/found.arrow")
            found.customers() shouldContainExactlyInAnyOrder listOf("abc", "12x")
        }

        test("the build tells the warning, and a step that never rejects is no site in the manifest") {
            val bundle =
                HandOverPrograms.build(
                    "container few(out rows, err rejects) target polars {\n" +
                        "    s = load(files.sales_2026, schema: sales_csv)\n    $plain\n" +
                        "    rows = filter(k, amount > 0)\n    rejects = k.rejects\n}\n" +
                        "few.rows -> display(shown)\nfew.rejects -> display(bad)",
                )
            bundle.diagnostics.map { it.id.id } shouldBe listOf("TTRP-RJ-101")
            bundle.diagnostics.single().message shouldContain "never hands over a rejected row"
            bundle.manifest.rejectSites.map { it.site } shouldNotContain "k"
        }
    })
