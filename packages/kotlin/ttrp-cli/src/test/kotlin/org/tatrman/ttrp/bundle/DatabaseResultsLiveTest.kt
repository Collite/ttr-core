// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.conform.BundleInvoker
import java.nio.file.Files

/**
 * A `display` and a `store` have the rows that PostgreSQL gives: those of an SQL text, of a bare SQL file, and of an
 * input, a file or a table that goes out of a container as it came. Over the accounts of `hero_seed.sql`, where 1, 2
 * and 3 are active and 4 is closed.
 *
 * Runs with `TTRP_CONFORM_PG=1` and `TTR_CONN_ERP_PG`. Without them a case builds its bundle, prints a SKIP line and
 * passes.
 */
class DatabaseResultsLiveTest :
    FunSpec({
        /** A run of [bundle], or null without a database; its connection looks for a name along the [path]. */
        fun run(
            bundle: BundleAssembler.BundleResult,
            path: String? = null,
        ) = if (System.getenv("TTRP_CONFORM_PG") != "1") {
            System.err.println("SKIP: TTRP_CONFORM_PG != 1, the rows of a database were not compared.")
            null
        } else {
            val conn =
                checkNotNull(System.getenv("TTR_CONN_ERP_PG")) { "TTRP_CONFORM_PG=1 without TTR_CONN_ERP_PG" }
            val options = path?.let { "?options=-csearch_path%3D" + it.replace(",", "%2C") }.orEmpty()
            BundleInvoker(mapOf("TTR_CONN_ERP_PG" to conn + options)).invoke(bundle.dir)
        }

        /** The rows of each of the [files] after a run of [bundle], sorted, with slashes between the values. */
        fun rows(
            bundle: BundleAssembler.BundleResult,
            files: List<String>,
            path: String? = null,
        ): Map<String, List<String>>? {
            val run = run(bundle, path) ?: return null
            withClue(run.output) { run.exitCode shouldBe 0 }
            return IslandRun.read(bundle.dir, files).mapValues { (_, file) ->
                file.rows.map { row -> row.values.joinToString("/") { it ?: "-" } }.sorted()
            }
        }

        fun BundleAssembler.BundleResult.shouldGive(vararg expected: Pair<String, List<String>>) {
            rows(this, expected.map { it.first })?.let { it shouldBe expected.toMap() }
        }

        val active = HandOverPrograms.accounts("active", "ACTIVE")
        val accounts = listOf("1/north/north", "2/south/south", "3/north/north")
        val shown = "out/shown.arrow"

        fun few(
            ports: String,
            vararg body: String,
        ) = "container few($ports) target erp_pg {\n" + body.joinToString("") { "    $it\n" } + "}"

        // ---- an SQL text ----

        test("an SQL text, a display and a store") {
            HandOverPrograms
                .build("$active\nactive -> display(shown)\nactive -> store(files.kept)")
                .shouldGive(shown to accounts, "staging/active.out.out.arrow" to accounts)
        }

        test("a bare file with a condition, with a whole table and with a WITH") {
            val result = "out/main_result.arrow"
            HandOverPrograms
                .bare("select account_id, region from erp.accounts where region = 'north'")
                .shouldGive(result to listOf("1/north", "3/north"))
            HandOverPrograms
                .bare("select * from erp.accounts")
                .shouldGive(result to accounts.map { "$it/ACTIVE" } + "4/east/east/CLOSED")
            HandOverPrograms
                .bare("with a as (select * from erp.accounts where status = 'ACTIVE') select count(*) as n from a")
                .shouldGive(result to listOf("3"))
        }

        test("an SQL text that ends with a remark") {
            val text = HandOverPrograms.onDatabase("one", "select account_id from erp.accounts -- all of them")
            HandOverPrograms.build("$text\none -> display(shown)").shouldGive(shown to listOf("1", "2", "3", "4"))
        }

        test("an SQL text without a row gives the file with its columns") {
            val text = HandOverPrograms.onDatabase("none", "select account_id from erp.accounts where 1 = 0")
            val built = HandOverPrograms.build("$text\nnone -> display(shown)")
            rows(built, listOf(shown))?.let {
                IslandRun
                    .read(built.dir, listOf(shown))
                    .getValue(shown)
                    .fields
                    .map { it.first } shouldBe
                    listOf("account_id")
                it.getValue(shown) shouldHaveSize 0
            }
        }

        test("who takes the rows of an SQL text has the same ones, and the database is asked once for them") {
            val text = HandOverPrograms.onDatabase("dice", "select account_id, random() as r from erp.accounts")
            val program =
                listOf(
                    text,
                    HandOverPrograms.shows("a", "t.account_id, t.r FROM t"),
                    HandOverPrograms.shows("b", "t.account_id, t.r FROM t"),
                    "dice -> a.t\ndice -> b.t\ndice -> display(shown)\ndice -> store(files.kept)\n" +
                        "a.found -> display(a)\nb.found -> display(b)",
                ).joinToString("\n\n")
            val built = HandOverPrograms.build(program)
            built.manifest.transfers
                .map { it.file }
                .distinct() shouldHaveSize 1
            rows(built, listOf(shown, "staging/dice.out.out.arrow", "out/a.arrow", "out/b.arrow"))?.let {
                it.values.distinct() shouldHaveSize 1
                it.getValue(shown) shouldHaveSize 4
            }
        }

        test("beside a container on PostgreSQL the text runs for the display on its own") {
            val north = few("in accounts, out rows", "rows = filter(accounts, region = \"north\")")
            HandOverPrograms
                .build("$active\n$north\nactive -> few.accounts\nactive -> display(shown)\nfew.rows -> display(north)")
                .shouldGive(shown to accounts, "out/north.arrow" to listOf("1/north/north", "3/north/north"))
        }

        test("a container on PostgreSQL that hands its input on shows the rows that it reads") {
            val text = "select account_id, branch_code, cast(random() as text) as region from erp.accounts"
            val dice = HandOverPrograms.onDatabase("dice", text)
            val rest = "rows = filter(accounts, account_id <> \"x\")"
            val steps = few("in accounts, out rows, out same", rest, "same = accounts")
            val built =
                HandOverPrograms.build(
                    "$dice\n$steps\ndice -> few.accounts\nfew.rows -> display(shown)\nfew.same -> display(same)",
                )
            rows(built, listOf(shown, "out/same.arrow"))?.let {
                it.values.distinct() shouldHaveSize 1
                it.getValue(shown) shouldHaveSize 4
            }
        }

        // ---- rows that no step makes ----

        val next = HandOverPrograms.shows("next", "COUNT(*) AS n FROM t")
        val kept = "staging/few.out.rows.arrow"
        val everywhere =
            "few.rows -> display(shown)\nfew.rows -> store(files.kept)\nfew.rows -> next.t\nnext.found -> display(n)"

        test("an input that goes out as it came, to a display, a store and a container on Polars") {
            for (body in listOf("rows = accounts", "accounts -> rows")) {
                HandOverPrograms
                    .build("$active\n${few("in accounts, out rows", body)}\n$next\nactive -> few.accounts\n$everywhere")
                    .shouldGive(shown to accounts, kept to accounts, "out/n.arrow" to listOf("3"))
            }
        }

        test("a file that is loaded and goes out as it came, alone and beside a step") {
            val load = "rows = load(files.sales_2026, schema: sales_csv)"
            val both = few("out rows, out big", load, "big = filter(rows, amount > 60000)")
            val built = HandOverPrograms.build("$both\n$next\n$everywhere\nfew.big -> display(big)")
            rows(built, listOf(shown, kept, "out/n.arrow", "out/big.arrow"))?.let {
                it.getValue(shown) shouldHaveSize 7
                it.getValue(kept) shouldBe it.getValue(shown)
                it.getValue("out/n.arrow") shouldBe listOf("7")
                it.getValue(shown).containsAll(it.getValue("out/big.arrow")) shouldBe true
            }
        }

        // The models call the schema `dbo`, and no schema of the database has this name.
        test("a table of the model that is loaded and goes out as it came") {
            val all = listOf("north/ann", "south/-")
            HandOverPrograms
                .build("${few("out rows", "rows = load(erp.regions)")}\n$next\n$everywhere", HandOverPrograms.inPublic)
                .shouldGive(shown to all, kept to all, "out/n.arrow" to listOf("2"))
        }

        // `elsewhere` has an `accounts` too, with one row, and the connection finds that one first.
        val first = "elsewhere,erp"
        val seen = "few.rows -> display(shown)"
        val before = "load(erp.accounts) -> few.accounts\n$seen"
        val north = "rows = filter(accounts, region <> \"south\")"

        test("a table of the model is read from the schema that modeler.toml gives it") {
            val all = accounts.map { "$it/ACTIVE" } + "4/east/east/CLOSED"
            val programs =
                mapOf(
                    few("in accounts, out rows", north) + "\n$before" to all.filter { "south" !in it },
                    few("in accounts, out rows", "rows = accounts") + "\n$before" to all,
                    few("out rows", "rows = load(erp.accounts)") + "\n$seen" to all,
                    few("out rows", "a = load(erp.accounts)", "rows = limit(a, 10)") + "\n$seen" to all,
                    few("out rows", "accounts = load(erp.accounts, schema: accounts)", north) + "\n$seen" to
                        all.filter { "south" !in it },
                )
            for ((program, expected) in programs) {
                withClue(program) {
                    rows(HandOverPrograms.build(program, HandOverPrograms.inErp), listOf(shown), first)?.let {
                        it.getValue(shown) shouldBe expected
                    }
                    // Without a `db-schema` the name stands alone, and the path decides.
                    rows(HandOverPrograms.build(program), listOf(shown), first)
                        ?.getValue(shown)
                        ?.single()
                        ?.let { it shouldContain "9/west/west" }
                }
            }
        }

        test("the rows that a container counts are those of that schema") {
            val body = arrayOf("k = accounts -> calc { n = cast(account_id as int) }", "rows = k", "odd = k.rejects")
            val outside = few("in accounts, out rows, out odd", *body) + "\n$before"
            val load = "accounts = load(erp.accounts, schema: accounts)"
            val inside = few("out rows, out odd", load, *body) + "\n$seen"
            for (program in listOf(outside, inside)) {
                val built = HandOverPrograms.build("$program\nfew.odd -> display(odd)", HandOverPrograms.inErp)
                withClue(program) {
                    rows(built, listOf(shown, "out/odd.arrow"), first)?.let {
                        it.getValue(shown) shouldHaveSize 4
                        it.getValue("out/odd.arrow") shouldHaveSize 0
                    }
                }
            }
        }

        test("an input that is called like a table of the model stands beside it") {
            val closed = HandOverPrograms.accounts("closed", "CLOSED")
            val results = "$seen\nfew.mine -> display(mine)"
            val load = "load(erp.accounts)"
            for (table in listOf(listOf("rows = $load"), listOf("a = $load", "rows = limit(a, 10)"))) {
                val body = few("in accounts, out rows, out mine", *table.toTypedArray(), "mine = accounts")
                HandOverPrograms
                    .build("$closed\n$body\nclosed -> few.accounts\n$results", HandOverPrograms.inErp)
                    .shouldGive(
                        shown to accounts.map { "$it/ACTIVE" } + "4/east/east/CLOSED",
                        "out/mine.arrow" to listOf("4/east/east"),
                    )
            }
        }

        test("a table that its schema does not have ends the run with both names") {
            val handed = few("out rows", "rows = load(erp.accounts)") + "\nfew.rows -> display(shown)"
            for (program in listOf(handed, few("in accounts, out rows", north) + "\n$before")) {
                val bundle = HandOverPrograms.build(program, HandOverPrograms.inPublic)
                run(bundle, "erp")?.let {
                    withClue(it.output) { it.exitCode shouldNotBe 0 }
                    val log = Files.readString(bundle.dir.resolve("logs/few.log"))
                    log shouldContain "relation \"public.accounts\" does not exist"
                }
            }
        }
    })
