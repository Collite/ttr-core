// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Path

/**
 * The bundle names a file for each `display`, and each `store` has one in `staging/`. A script of the bundle writes it,
 * or the build refuses the program and names the display or the store. It never builds a bundle that loses rows.
 */
class PromisedFilesSpec :
    FunSpec({
        val q = "\"\"\""
        val file = "load(files.sales_2026, schema: sales_csv)"
        val prep = "container prep target erp_pg ${q}sql\n    select account_id, region from erp.accounts\n$q\n"

        fun few(
            engine: String,
            ports: String,
            vararg body: String,
        ) = "container few($ports) target $engine {\n" + body.joinToString("") { "    $it\n" } + "}\n"

        /** The files of [dir] that a script writes, in `out/` and in `staging/`. */
        fun written(dir: Path): List<String> {
            val call = Regex("write_ipc\\((?:[^\\n]*, )?\"((?:out|staging)/[^\"]+)\"")
            return HandOverPrograms.Staged(dir).scripts.values.flatMap { text ->
                call.findAll(text).map { it.groupValues[1] }
            }
        }

        /** The file of each display of [built], and of each store of [program]. An SQL text has the output `out`. */
        fun promised(
            program: String,
            built: BundleAssembler.BundleResult,
        ): List<String> =
            built.manifest.displays.map { it.file } +
                Regex("(\\w+)(?:\\.(\\w+))? -> store\\(").findAll(program).map { found ->
                    val (container, output) = found.destructured
                    "staging/$container.out.${output.ifEmpty { "out" }}.arrow"
                }

        /** What becomes of [program]: every promised file is written, or the build refuses it at the line [sink]. */
        fun keepsItsPromise(
            program: String,
            sink: String,
        ) {
            val built = runCatching { HandOverPrograms.build(program) }
            withClue(program) {
                built.onSuccess { b ->
                    val files = promised(program, b)
                    files.shouldNotBeEmpty()
                    written(b.dir) shouldContainAll files
                }
                built.onFailure { e ->
                    withClue(e.toString()) {
                        val refused = e.shouldBeInstanceOf<BundleAssembler.BundleRefused>()
                        val found = refused.diagnostics.filter { it.severity.name == "ERROR" }
                        found shouldHaveSize 1
                        // Two lines stand above the program.
                        found.single().location.line shouldBe program.lines().indexOf(sink) + 3
                        found.single().message shouldContain sink.substringAfter("-> ")
                    }
                }
            }
        }

        /** [program] is built, and every promised file is written. */
        fun written(
            program: String,
            sink: String,
        ) {
            withClue(program) { HandOverPrograms.build(program) }
            keepsItsPromise(program, sink)
        }

        val shown = "few.rows -> display(shown)"
        val kept = "few.rows -> store(files.kept)"

        for (sink in listOf(shown, kept)) {
            for (engine in listOf("polars", "erp_pg")) {
                test("$engine, an input that goes out as it came, $sink") {
                    for (body in listOf("rows = accounts", "accounts -> rows")) {
                        val through = few(engine, "in accounts, out rows", body)
                        written("${prep}${through}prep -> few.accounts\n$sink", sink)
                    }
                }

                test("$engine, a file that is loaded and goes out, $sink") {
                    written(few(engine, "out rows", "rows = $file") + sink, sink)
                }
            }

            test("erp_pg, a table that is loaded and goes out, $sink") {
                written(few("erp_pg", "out rows", "rows = load(erp.accounts)") + sink, sink)
            }

            test("erp_pg, a query of the model that is loaded and goes out is refused at its load, $sink") {
                val query =
                    "def query north { description: \"x\", sourceText: ${q}sql\n" +
                        "SELECT c.id FROM er.entity.customer c\n$q }\n" +
                        "def entity northern { binding: { target: { query: er.query.north } }, " +
                        "attributes: [ def attribute id { type: integer, isKey: true } ] }\n"
                val project = HandOverPrograms.project { name, text -> if (name == "er") "$text\n$query" else text }
                val load = "rows = load(er.entity.northern)"
                val refused =
                    shouldThrow<TtrpEmitException> {
                        HandOverPrograms.build("import erp.*\n" + few("erp_pg", "out rows", load) + sink, project)
                    }
                refused.location?.line shouldBe 5
                refused.message.orEmpty() shouldContain "`er.entity.northern` stands for a query or a view"
                // Nobody reads it here, so nothing is lost.
                val step = arrayOf(load, "s = $file", "other = filter(s, amount > 0)")
                val other = few("erp_pg", "out rows, out other", *step) + "few.other -> display(x)"
                HandOverPrograms.build("import erp.*\n$other", project)
            }

            // The input and the file are temporary tables of the script, and PostgreSQL finds these first.
            test("erp_pg, a table that goes out beside an input or a file of its name is refused at its load, $sink") {
                val load = "load(erp.accounts)"
                val sales = "s = load(files.accounts, schema: sales_csv)"
                val results = "$sink\nfew.mine -> display(mine)"
                // Handed on as it came, and read by a step.
                for (table in listOf(listOf("rows = $load"), listOf("a = $load", "rows = limit(a, 10)"))) {
                    val body = table.toTypedArray()
                    val beside = few("erp_pg", "in accounts, out rows, out mine", *body, "mine = accounts")
                    val input = "${prep}${beside}prep -> few.accounts\n$results"
                    val file = few("erp_pg", "out rows, out mine", sales, *body, "mine = s") + results
                    for ((program, other) in mapOf(input to "an input", file to "a file")) {
                        withClue(program) {
                            val refused = shouldThrow<TtrpEmitException> { HandOverPrograms.build(program) }
                            program.lines()[refused.location!!.line - 3] shouldContain load
                            refused.message.orEmpty() shouldContain "`few` has $other `accounts` too"
                        }
                    }
                    // Before the container a load gives the input no table of its own: the database's is read.
                    written("$beside$load -> few.accounts\n$results", sink)
                }
            }

            test("erp_pg, an input and a file go out beside a step, $sink") {
                val body = arrayOf("s = $file", "all = s", "same = accounts", "rows = filter(s, amount > 0)")
                val through = few("erp_pg", "in accounts, out rows, out all, out same", *body)
                val more = "few.all -> display(all)\nfew.same -> display(same)"
                written("${prep}${through}prep -> few.accounts\n$sink\n$more", sink)
            }

            test("nothing but a load outside every container, ${sink.substringAfter("-> ")}") {
                val outside = "$file -> ${sink.substringAfter("-> ")}"
                keepsItsPromise(outside, outside)
            }
        }

        for (engine in listOf("polars", "erp_pg")) {
            for (sink in listOf(shown, kept)) {
                test("$engine, a step and its output, $sink") {
                    val program = few(engine, "out rows", "s = $file", "rows = filter(s, amount > 0)") + sink
                    written(HandOverPrograms.build(program).dir) shouldHaveSize 1
                    keepsItsPromise(program, sink)
                }
            }

            for (sink in listOf("few.rejects -> display(bad)", "few.rejects -> store(files.bad)")) {
                test("$engine, rejected rows of a step that never rejects, $sink") {
                    val program =
                        few(
                            engine,
                            "out rows, err rejects",
                            "s = $file",
                            "k = s -> calc { twice = amount * 2 }",
                            "rows = filter(k, amount > 0)",
                            "rejects = k.rejects",
                        ) + "$shown\n$sink"
                    keepsItsPromise(program, sink)
                    written(HandOverPrograms.build(program).dir) shouldHaveSize 2
                }
            }
        }

        for (sink in listOf("prep -> display(shown)", "prep -> store(files.kept)")) {
            test("an SQL text on a database, $sink") {
                written("$prep$sink", sink)
            }

            test("an SQL text on a database that feeds a container too, $sink") {
                for (engine in listOf("polars", "erp_pg")) {
                    val next = few(engine, "in accounts, out rows", "rows = filter(accounts, region = \"north\")")
                    written("${prep}${next}prep -> few.accounts\n$sink\nfew.rows -> display(north)", sink)
                }
            }
        }

        // Where the schema is known, nothing of the script's own can be taken for the table.
        test("erp_pg, a table with a schema is named with it, also beside an input or a file of its name") {
            /** What the script of [program] reads from. */
            fun read(
                program: String,
                project: Path,
            ): List<String> {
                val bundle = HandOverPrograms.build(program, project)
                val script = HandOverPrograms.Staged(bundle.dir).scripts.getValue("few.py")
                return Regex("\\nFROM (\\S+)").findAll(script).map { it.groupValues[1] }.toList()
            }

            val table = "rows = load(erp.accounts)"
            val before = "load(erp.accounts) -> few.accounts\n$shown"
            val step = few("erp_pg", "in accounts, out rows", "rows = filter(accounts, region is not null)") + before
            val through = few("erp_pg", "in accounts, out rows", "rows = accounts") + before
            val inside = few("erp_pg", "out rows", table) + shown
            val limited = few("erp_pg", "out rows", "a = load(erp.accounts)", "rows = limit(a, 10)") + shown
            val typed = "a = load(erp.accounts, schema: accounts)"
            val filtered = few("erp_pg", "out rows", typed, "rows = filter(a, region is not null)") + shown
            for (program in listOf(step, through, inside, limited, filtered)) {
                withClue(program) {
                    read(program, HandOverPrograms.inErp) shouldBe listOf("\"erp\".\"accounts\"")
                    read(program, MetadataFixtures.erpProjectRoot()) shouldBe listOf("\"accounts\"")
                }
            }
            val mine = "few.mine -> display(mine)"
            val input = few("erp_pg", "in accounts, out rows, out mine", table, "mine = accounts")
            val sales = "s = load(files.accounts, schema: sales_csv)"
            val loaded = few("erp_pg", "out rows, out mine", sales, table, "mine = s")
            for (program in listOf("${prep}${input}prep -> few.accounts\n$shown\n$mine", "$loaded$shown\n$mine")) {
                withClue(program) {
                    read(program, HandOverPrograms.inErp) shouldContainExactlyInAnyOrder
                        listOf("\"erp\".\"accounts\"", "\"accounts\"")
                }
            }
        }

        test("erp_pg, a quote in the name of a schema is doubled, also where the rows are counted") {
            val project = HandOverPrograms.bound("Od\\\"d")
            val cast = arrayOf("k = a -> calc { n = cast(account_id as int) }", "rows = k", "odd = k.rejects")
            val load = "a = load(erp.accounts, schema: accounts)"
            val results = "$shown\nfew.odd -> display(odd)"
            val inside = few("erp_pg", "out rows, out odd", load, *cast) + results
            val before = few("erp_pg", "in accounts, out rows, out odd", "a = accounts", *cast)
            for (program in listOf(inside, "${before}load(erp.accounts) -> few.accounts\n$results")) {
                withClue(program) {
                    val bundle = HandOverPrograms.build(program, project)
                    val script = HandOverPrograms.Staged(bundle.dir).scripts.getValue("few.py")
                    val tables = Regex("FROM (\\S*accounts\\S*)").findAll(script).map { it.groupValues[1] }.toSet()
                    tables shouldBe setOf("\"Od\"\"d\".\"accounts\"")
                }
            }
        }

        // No step gives a column its name in the model, and the entity's own name is none of the database.
        test("erp_pg, an entity that a step cannot read is refused at its load") {
            val load = "a = load(er.entity.customer)"
            val program = few("erp_pg", "out rows", load, "rows = limit(a, 10)") + shown
            val refused =
                shouldThrow<TtrpEmitException> {
                    HandOverPrograms.build("import erp.*\n$program", HandOverPrograms.inErp)
                }
            refused.location?.line shouldBe 5
            refused.message.orEmpty() shouldContain
                "`er.entity.customer` calls columns otherwise than the table `customers`"
        }

        test("a display and a store inside a container are written") {
            val program =
                few("polars", "out rows", "s = $file", "rows = filter(s, amount > 0)", "rows -> display(inner)") + shown
            written(HandOverPrograms.build(program).dir) shouldContainAll listOf("out/inner.arrow", "out/shown.arrow")
        }

        // ---- the look at the scripts by itself ----

        /** What the look finds in [program], if [scripts] are those of its bundle. */
        fun lookedAt(
            program: String,
            scripts: List<String>,
        ): List<String> {
            val manifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = MetadataFixtures.erpProjectRoot())
            val plan =
                TtrpPipeline(manifest, MetadataFixtures.erpModelsRoot())
                    .plan("uses world \"acme.worlds.dev\"\n\n$program\n", "hand-over.ttrp")
            return PromisedFiles.missing(plan.graph!!, scripts).map {
                "${it.location.line} ${it.id.id} ${it.message}"
            }
        }

        /** What it finds if the scripts of [program] have lost the lines that write [files]. */
        fun found(
            program: String,
            vararg files: String,
        ): List<String> {
            fun isLost(line: String) = "write_ipc" in line && files.any { "\"$it\"" in line }
            val scripts = HandOverPrograms.Staged(HandOverPrograms.build(program).dir).scripts.values
            return lookedAt(program, scripts.map { it.lines().filterNot(::isLost).joinToString("\n") })
        }

        test("a file that no script writes is named with its display or its store, and the others are not") {
            val steps = arrayOf("s = $file", "rows = filter(s, amount > 0)", "odd = filter(s, amount < 0)")
            val two = few("polars", "out rows, out odd", *steps)
            val program = "$two$shown\n$kept\nfew.odd -> display(odd)"
            found(program).shouldBeEmpty()
            found(program, "out/shown.arrow") shouldBe
                listOf(
                    "8 TTRP-MOV-006 `display(shown)` would get no rows: no script of the bundle writes " +
                        "`out/shown.arrow`",
                )
            found(program, "staging/few.out.rows.arrow") shouldBe
                listOf(
                    "9 TTRP-MOV-006 `store(files.kept)` would get no rows: no script of the bundle writes " +
                        "`staging/few.out.rows.arrow`",
                )
            found(program, "out/shown.arrow", "out/odd.arrow") shouldHaveSize 2
        }

        test("a file that a script only reads or names is not written") {
            val program = few("polars", "out rows", "s = $file", "rows = filter(s, amount > 0)") + shown
            val scripts = listOf("x = pl.read_ipc(\"out/shown.arrow\")", "print(f\"display shown: out/shown.arrow\")")
            lookedAt(program, scripts) shouldHaveSize 1
        }

        test("a display and a store that take nothing from a container are found too, if the check lets them pass") {
            for (before in listOf("$file -> ", "")) {
                lookedAt("${before}display(shown)\n${before}store(files.kept)", emptyList()) shouldBe
                    listOf(
                        "3 TTRP-MOV-006 `display(shown)` would get no rows: no script of the bundle writes " +
                            "`out/shown.arrow`",
                        "4 TTRP-MOV-006 `store(files.kept)` would get no rows: no script of the bundle has them",
                    )
            }
        }
    })
