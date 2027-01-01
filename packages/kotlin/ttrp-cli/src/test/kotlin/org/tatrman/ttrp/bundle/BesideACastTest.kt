// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files

/**
 * What a step computes does not depend on a cast that stands beside it, whether somebody reads the rejected rows or
 * not. PostgreSQL gets such a step written in another way than every other step, and it could not say all of it.
 *
 * A case runs where its engine is: Polars with `python3`, `polars` and `pyarrow`, PostgreSQL with `TTRP_CONFORM_PG=1`
 * and `TTR_CONN_ERP_PG`. Without them it prints a SKIP line, and its program is built alone.
 */
class BesideACastTest :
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
            System.err.println("SKIP: TTRP_CONFORM_PG != 1, the steps on PostgreSQL were not compared.")
            return null
        }

        /**
         * The [columns] of the rows that `calc { [assignments] }` lets through, and the customers of the rejected rows
         * where somebody reads them ([read]). Null where the engine is not there.
         */
        fun run(
            engine: String,
            assignments: String,
            columns: List<String>,
            read: Boolean,
        ): Pair<List<List<String?>>, List<String?>>? {
            val bundle =
                HandOverPrograms.build(
                    "container few(out rows${if (read) ", err rejects" else ""}) target $engine {\n" +
                        "    s = load(files.sales_2026, schema: sales_csv)\n    k = s -> calc { $assignments }\n" +
                        "    rows = k\n${if (read) "    rejects = k.rejects\n" else ""}}\n" +
                        "few.rows -> display(rows)\n${if (read) "few.rejects -> display(rejects)" else ""}",
                )
            val file = bundle.dir.resolve("files/sales_2026.csv")
            Files.createDirectories(file.parent)
            val rows =
                listOf("1,10,1.5", " +2 ,20,2.5", ",5,3", "8,,7") +
                    if (read) listOf("abc,4,4.5", "7,x,2") else emptyList()
            Files.write(file, listOf("customer,region,amount") + rows)
            val outputs = listOfNotNull("rows", "rejects".takeIf { read }).map { "out/$it.arrow" }
            val ran = IslandRun.run(bundle.dir, "islands/few.py", environment(engine) ?: return null)
            withClue(ran.output) { ran.exitCode shouldBe 0 }
            val tables = IslandRun.read(bundle.dir, outputs)
            return tables.getValue(outputs[0]).rows.map { row -> columns.map { row[it] } } to
                tables[outputs.getOrNull(1)]?.rows.orEmpty().map { it["customer"] }
        }

        /** An expression without a cast, and what it is in the rows 1, +2, without a customer, 8 and 7. */
        val beside =
            mapOf(
                "case when amount > 2 then 1 else 0 end" to listOf("0", "1", "1", "1", "0"),
                "case when amount > 6 then 'much' when amount > 2 then region end" to
                    listOf(null, "20", "5", "much", null),
                "region in ('10', 'x')" to listOf("True", "False", "False", null, "True"),
                "region not in ('10', 'x')" to listOf("False", "True", "True", null, "False"),
                "region in ('10', null)" to listOf("True", null, null, null, null),
                "region is null" to listOf("False", "False", "False", "True", "False"),
                "region is not null" to listOf("True", "True", "True", "False", "True"),
                "not (region is null or amount in (1.5, 3))" to listOf("False", "True", "False", "False", "True"),
                "concat(region, customer)" to listOf("101", "20 +2 ", null, null, "x7"),
                "concat(coalesce(region, ''), customer)" to listOf("101", "20 +2 ", null, "8", "x7"),
                "upper(concat('no. ', region))" to listOf("NO. 10", "NO. 20", "NO. 5", null, "NO. X"),
                "case when region is null then 'none' else upper(region) end" to listOf("10", "20", "5", "none", "X"),
            )

        for (engine in listOf("polars", "erp_pg")) {
            for ((expression, expected) in beside) {
                test("$engine: $expression") {
                    val read = run(engine, "n = cast(customer as int)  z = $expression", listOf("n", "z"), true)
                    val unread = run(engine, "n = cast(customer as int)  z = $expression", listOf("n", "z"), false)
                    val n = listOf("1", "2", null, "8", "7")
                    read?.let {
                        withClue("the rejected rows are read") {
                            it shouldBe
                                (n.zip(expected) { a, b -> listOf(a, b) } to listOf("abc"))
                        }
                    }
                    unread?.let {
                        withClue("nobody reads them") {
                            it.first shouldBe
                                n.zip(expected) { a, b -> listOf(a, b) }.take(4)
                        }
                    }
                }
            }

            test("$engine: a cast of a case, and a case, a list and a question around a cast") {
                for ((column, expected) in mapOf(
                    "cast(case when amount > 2 then customer else region end as int)" to
                        (listOf("10", "2", null, "8") to listOf("abc", "7")),
                    "cast(case when region is null then '0' when customer in ('8')" +
                        " then '1' else customer end as int)" to
                        (listOf("1", "2", null, "0", "7") to listOf("abc")),
                    "case when amount > 2 then cast(customer as int) else 0 end" to
                        (listOf("0", "2", null, "8", "0") to listOf("abc")),
                    "case when cast(customer as int) in (1, 7) then 1 else 0 end" to
                        (listOf("1", "0", "0", "0", "1") to listOf("abc")),
                    // The cast is judged in every row, also where the case does not take its branch.
                    "case when amount > 5 then cast(customer as int) else 0 end" to
                        (listOf("0", "0", "0", "8", "0") to listOf("abc")),
                    "case when amount <> 2 then 10 / (amount - 2) else 0 end" to
                        (listOf("-20.0", "20.0", "10.0", "2.0", "4.0") to listOf("7")),
                )) {
                    val ran = run(engine, "n = $column", listOf("n"), true) ?: return@test
                    withClue(column) { ran shouldBe (expected.first.map { listOf(it) } to expected.second) }
                }
            }
        }
    })
