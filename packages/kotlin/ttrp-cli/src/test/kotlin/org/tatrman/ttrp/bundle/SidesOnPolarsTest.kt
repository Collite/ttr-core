// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.project.TtrpManifestReader
import java.nio.file.Files

/**
 * A program that Polars runs reads a column of a joined table from the table that the text names. Every case joins the
 * orders with themselves, so each column has its name twice and with other values, and compares the rows that the
 * script wrote.
 *
 * Needs `python3` with `polars` and `pyarrow`. Without them a case prints a SKIP line and passes, but not where the
 * run asks for Polars (`TTRP_CONFORM_POLARS=1`, as CI does).
 */
class SidesOnPolarsTest :
    FunSpec({
        val project = ActionDisplayBundleTest.locate("packages/kotlin/ttrp-frontend/src/test/resources/display")
        val manifest = TtrpManifestReader.resolve(project).manifest
        val q = "\"\"\""

        /** Runs [program] and gives the rows of its display `found`, each as its values with a slash between them. */
        fun rowsOf(program: String): List<String>? {
            IslandRun.polarsMissing()?.let { why ->
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                return null
            }
            val r =
                BundleAssembler("1.0.0").build(
                    source = "uses world \"shop.worlds.local\"\n\n$program\nreview.found -> display(found)\n",
                    fileName = "sides.ttrp",
                    pipelineManifest = manifest,
                    modelsRoot = manifest.modelsRoot(),
                    outDir = Files.createTempDirectory("ttrp-sides"),
                )
            // What the transfer before the island does: the port `o` has the orders of the file.
            val stage = r.dir.resolve("stage.py")
            Files.writeString(
                stage,
                "import polars as pl\n" +
                    "types = {\"order_id\": pl.Int64, \"email\": pl.String, \"amount\": pl.Decimal(19, 2), " +
                    "\"status\": pl.Int64}\n" +
                    "pl.read_csv(\"files/orders.csv\", schema=types).write_ipc(\"staging/o.arrow\")\n",
            )
            val island =
                r.manifest.islands
                    .single { it.name == "review" }
                    .file
            for (script in listOf("stage.py", island)) {
                val run = IslandRun.run(r.dir, script)
                withClue("${Files.readString(r.dir.resolve(script))}\n---\n${run.output}") { run.exitCode shouldBe 0 }
            }
            val found = IslandRun.read(r.dir, listOf("out/found.arrow")).getValue("out/found.arrow")
            // What the script needs to tell two columns apart is no part of a result.
            for ((name, _) in found.fields) name shouldNotContain "_ttrp"
            return found.rows.map { row -> row.values.joinToString("/") { it?.substringBefore("@") ?: "-" } }
        }

        /** Without Polars there are no rows to compare. */
        fun List<String>?.shouldGive(vararg rows: String) {
            if (this != null) this shouldBe rows.toList()
        }

        fun List<String>?.shouldGiveInAnyOrder(vararg rows: String) {
            if (this != null) this shouldContainExactlyInAnyOrder rows.toList()
        }

        /** The orders [few] as `a` beside those whose status is their number, `b`. */
        fun joined(
            then: String,
            few: String = "order_id < 4",
            kind: String = "inner",
        ) = rowsOf(
            """
            container review(out found) target pl {
                o = load(files.orders, schema: orders_csv)
                a = o -> filter($few)
                b = o -> filter(status > 0)
                j = a -> join(right: b, kind: $kind, on: left.order_id = right.status)
                $then -> found
            }
            """.trimIndent(),
        )

        val both = "calc { l = left.email  r = right.email } -> select(l, r)"

        test("a select, a calc and a filter read the side that is named") {
            joined("j -> select(right.email)").shouldGiveInAnyOrder("ann", "cid", "bob", "dee")
            joined("j -> $both").shouldGiveInAnyOrder("ann/ann", "ann/cid", "bob/bob", "cid/dee")
            joined("j -> filter(right.order_id = 4) -> select(left.order_id)").shouldGive("3")
            joined("j -> filter(left.order_id = 1) -> select(right.order_id)").shouldGiveInAnyOrder("1", "3")
        }

        test("a table can be named by its variable") {
            joined("j -> select(b.email)").shouldGiveInAnyOrder("ann", "cid", "bob", "dee")
            joined("j -> filter(b.order_id = 4) -> select(a.email)").shouldGive("cid")
        }

        test("a sort and an aggregate read the side that is named") {
            joined("j -> sort(right.order_id) -> limit(2) -> select(left.order_id)").shouldGive("1", "2")
            joined("j -> aggregate { n = max(right.order_id)  m = max(left.order_id) }").shouldGive("4/3")
        }

        test("after a left join the right side is empty where there is no partner, its key too") {
            val none = "j -> filter(right.status is null) -> select(left.order_id)"
            joined(none, few = "order_id > 0", kind = "left").shouldGive("4")
        }

        test("after a right join the left side is empty where there is no partner") {
            joined("j -> $both", few = "order_id < 3", kind = "right")
                .shouldGiveInAnyOrder("ann/ann", "ann/cid", "bob/bob", "-/dee")
            joined("j -> calc { l = a.email  r = b.email } -> select(l, r)", few = "order_id < 3", kind = "right")
                .shouldGiveInAnyOrder("ann/ann", "ann/cid", "bob/bob", "-/dee")
        }

        test("a second join reads the table that its condition names, and so does what comes after it") {
            joined(
                "c = o -> filter(order_id > 0)\n" +
                    "j -> join(right: c, kind: left, on: b.order_id = right.status) " +
                    "-> calc { x = a.email  y = b.email  z = right.email } -> select(x, y, z)",
            ).shouldGiveInAnyOrder("ann/ann/ann", "ann/ann/cid", "ann/cid/dee", "bob/bob/bob", "cid/dee/-")
        }

        test("a semi join, a distinct and a select keep the tables of the join before them") {
            val semi = "c = o -> filter(order_id > 0)\nj -> join(right: c, kind: semi, on: b.order_id = right.status)"
            joined("$semi -> select(b.email)").shouldGiveInAnyOrder("ann", "bob", "cid")
            joined(semi)?.let { it.size shouldBe 3 }
            joined("j -> distinct() -> select(right.email)").shouldGiveInAnyOrder("ann", "bob", "cid", "dee")
            joined("j -> select(left.order_id, right.email) -> filter(right.email = \"dee@example.com\")")
                .shouldGive("3/dee")
        }

        test("a joined table on the right side of a join keeps both of its own") {
            joined(
                "c = o -> filter(order_id > 0)\n" +
                    "c -> join(right: j, kind: inner, on: left.order_id = right.order_id) " +
                    "-> calc { x = c.email  y = right.email  z = b.email } -> select(x, y, z)",
            ).shouldGiveInAnyOrder("ann/ann/ann", "ann/ann/cid", "bob/bob/bob", "cid/cid/dee")
        }

        test("a union and a result have the columns of the text and no other") {
            joined("j -> filter(right.order_id < 3)")?.let { it.size shouldBe 2 }
            joined(
                "early = j -> filter(right.order_id < 3)\n" +
                    "whole = a -> join(right: b, kind: inner, on: left.order_id = right.status)\n" +
                    "union(early, whole) -> aggregate { n = count(order_id) }",
            ).shouldGive("6")
        }

        /** A fragment over the port `o`, which has the orders. */
        fun fragment(
            language: String,
            text: String,
        ) = rowsOf(
            "raw = load(files.orders, schema: orders_csv)\n\n" +
                "container review(in o, out found) target pl $q$language\n$text\n$q\n\nraw -> review.o",
        )

        test("TTR-SQL reads the table of the alias, also in a condition, a later ON, a grouping and a sort") {
            val pair = "FROM o a JOIN o b ON a.order_id = b.status"
            fragment("sql", "SELECT a.email AS l, b.email AS r\n$pair\nWHERE b.order_id > 1\nORDER BY b.email")
                .shouldGive("bob/bob", "ann/cid", "cid/dee")
            fragment("sql", "SELECT b.email, COUNT(a.order_id) AS n\n$pair\nGROUP BY b.email")
                .shouldGiveInAnyOrder("ann/1", "bob/1", "cid/1", "dee/1")
            fragment("sql", "WITH j AS (SELECT a.email, b.order_id AS n $pair)\nSELECT x.email FROM j x WHERE x.n > 2")
                .shouldGiveInAnyOrder("ann", "cid")
            fragment("sql", "SELECT a.email AS l, c.email AS r\n$pair\nLEFT JOIN o c ON b.order_id = c.status")
                .shouldGiveInAnyOrder("ann/ann", "ann/cid", "ann/dee", "bob/bob", "cid/-")
        }

        test("TTR-pandas groups and sorts by the side that is named") {
            val pair = "j = o.join(right: o, type: inner, on: left.order_id == right.status)\n"
            fragment("pandas", pair + "j.aggregate(by: right.email, n: count(left.order_id))")
                .shouldGiveInAnyOrder("ann/1", "bob/1", "cid/1", "dee/1")
            fragment("pandas", pair + "j.sort(by: right.order_id).select(left.order_id)").shouldGive("1", "2", "1", "3")
        }
    })
