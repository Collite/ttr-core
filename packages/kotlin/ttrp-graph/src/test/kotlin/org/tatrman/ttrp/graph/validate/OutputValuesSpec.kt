// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.validate

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.project.TtrpManifest

/**
 * Whoever reads an output of a container gets the rows that it was given, or the plan refuses the program. The last
 * step is the value of a container's only output, and never of its rejected rows.
 */
class OutputValuesSpec :
    FunSpec({
        val models = MetadataFixtures.erpModelsRoot()

        fun plan(
            program: String,
            fileName: String = "outputs.ttrp",
        ): TtrpPipeline.PlanResult {
            val manifest =
                TtrpManifest(
                    world = "acme.worlds.dev",
                    bareTarget = "erp_pg",
                    defaultImports = listOf("erp.*"),
                    manifestDir = MetadataFixtures.erpProjectRoot(),
                )
            val text = if (fileName.endsWith(".ttrp")) "uses world \"acme.worlds.dev\"\n\n$program\n" else program
            return TtrpPipeline(manifest, models).plan(text, fileName)
        }

        fun errors(
            program: String,
            fileName: String = "outputs.ttrp",
        ): List<TtrpDiagnostic> = plan(program, fileName).diagnostics.filter { it.severity == Severity.ERROR }

        /** [program] is refused once, as [id], at the line that is [at], with [words] in the message. */
        fun refused(
            program: String,
            id: String,
            at: String,
            vararg words: String,
        ) {
            val found = errors(program)
            withClue("$program\n---\n" + found.joinToString("\n") { it.render() }) {
                found.map { it.id.id } shouldBe listOf(id)
                // Two lines stand above the program.
                found.single().location.line shouldBe program.lines().indexOf(at) + 3
                for (word in words) found.single().message shouldContain word
            }
        }

        fun passes(
            program: String,
            fileName: String = "outputs.ttrp",
        ) {
            val found = errors(program, fileName)
            withClue("$program\n---\n" + found.joinToString("\n") { it.render() }) { found.shouldBeEmpty() }
        }

        /** Whose rows each output of `few` has: the kind of the step, and which of its rows. */
        fun values(program: String): Map<String, String> {
            val graph = plan(program).graph!!
            return graph.containers.values
                .single { it.label == "few" }
                .portMapping
                .mapValues { (_, ref) -> "${graph.nodes.getValue(ref.nodeId)::class.simpleName}.${ref.port}" }
        }

        val q = "\"\"\""
        val file = "load(files.sales_2026, schema: sales_csv)"

        /** A container with [outputs] and [body], whose first line loads the sales as `s`. */
        fun few(
            outputs: String,
            vararg body: String,
            engine: String = "polars",
        ) = "container few($outputs) target $engine {\n    s = $file\n" + body.joinToString("") { "    $it\n" } + "}\n"

        // ---- an output without a value ----

        for (engine in listOf("polars", "erp_pg")) {
            test("on $engine an output without a value is refused at its container, where somebody reads it") {
                val head = "container few(out rows, out other) target $engine {"
                val program =
                    few("out rows, out other", "rows = filter(s, amount > 0)", engine = engine) +
                        "few.rows -> display(shown)\nfew.other -> display(other)"
                refused(program, "TTRP-CTL-008", head, "`few.other`")
            }

            test("on $engine the first of several outputs without a value never gets the rows of another one") {
                val head = "container few(out forgotten, out big, out small) target $engine {"
                val program =
                    few(
                        "out forgotten, out big, out small",
                        "big = filter(s, amount > 60000)",
                        "small = filter(s, amount <= 60000)",
                        engine = engine,
                    ) + "few.forgotten -> display(forgotten)\nfew.big -> display(big)\nfew.small -> display(small)"
                refused(program, "TTRP-CTL-008", head, "`few.forgotten`")
            }
        }

        test("in a TTR-B text the first of several outputs never gets the rows of another one") {
            val program =
                "container few(in accounts, out forgotten, out north) target polars ${q}ttrb\n" +
                    "Load accounts.\nKeep the rows where region is \"north\".\nSend that to output north.\n$q\n" +
                    "container own target erp_pg ${q}sql\n    select account_id, region from erp.accounts\n$q\n" +
                    "own -> few.accounts\nfew.forgotten -> display(forgotten)\nfew.north -> display(north)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.forgotten`")
            passes(program.replace("out forgotten, ", "").replace("few.forgotten -> display(forgotten)\n", ""))
        }

        test("a text that only hands its input on gives the one output that it names") {
            val own = "container own target erp_pg ${q}sql\n    select account_id, region from erp.accounts\n$q\n"
            val reads = "own -> few.accounts\nfew.a -> display(a)"
            val program =
                "container few(in accounts, out a, out b) target polars ${q}ttrb\n" +
                    "Load accounts.\nSend that to output a.\n$q\n$own$reads\nfew.b -> display(b)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.b`")
            passes(program.replace("\nfew.b -> display(b)", ""))
            passes("container few(in accounts, out a) target polars ${q}pandas\naccounts\n$q\n$own$reads")
        }

        test("a container that declares no output is said to have none") {
            val program =
                "container few(in accounts) target polars {\n    filter(accounts, account_id > 0)\n}\n" +
                    "container own target erp_pg ${q}sql\n    select account_id from erp.accounts\n$q\n" +
                    "own -> few.accounts\nfew -> display(shown)"
            // The step is named first, for it is lost whoever reads the container.
            refused(program, "TTRP-CTL-009", "    filter(accounts, account_id > 0)")
            refused(
                program.replace("    filter", "    k = filter"),
                "TTRP-CTL-008",
                program.lines().first(),
                "`few` is read and has no output",
            )
        }

        test("a name that the head does not have is said to be none of its outputs") {
            val program =
                few("out rows", "rows = filter(s, amount > 0)") +
                    "few.rows -> display(a)\nfew.row -> display(b)"
            refused(
                program,
                "TTRP-CTL-008",
                program.lines().first(),
                "`few.row` is read and `few` has no output of this name",
            )
        }

        test("an output without a value that two arrows read is named once") {
            val program =
                few("out rows, out other", "rows = filter(s, amount > 0)") +
                    "few.rows -> display(shown)\nfew.other -> display(a)\nfew.other -> store(files.b)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.other`")
        }

        test("an output without a value that another container reads is refused") {
            val program =
                few("out rows, out other", "rows = filter(s, amount > 0)", engine = "erp_pg") +
                    "container b(in t, out found) target polars {\n    found = filter(t, amount > 0)\n}\n" +
                    "few.other -> b.t\nfew.rows -> display(rows)\nb.found -> display(found)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.other`")
        }

        test("declared rejected rows without a value are refused") {
            val program =
                few("out rows, err rejects", "k = s -> calc { n = cast(customer as int) }", "rows = filter(k, n > 0)") +
                    "few.rows -> display(shown)\nfew.rejects -> display(bad)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.rejects`")
        }

        // ---- rejected rows are no output that somebody gets without naming it ----

        val cast = "k = s -> calc { n = cast(customer as int) }"

        test("rejected rows that are declared first never get the last step, which is the output's") {
            val program =
                few("err rejects, out rows", cast, "k -> filter(n > 0)") +
                    "few.rows -> display(shown)\nfew.rejects -> display(bad)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.rejects`")
            passes(
                few("err rejects, out rows", cast, "rejects = k.rejects", "k -> filter(n > 0)") +
                    "few.rows -> display(shown)\nfew.rejects -> display(bad)",
            )
        }

        test("a last step that fills the rejected rows is not the value of the output") {
            for (ports in listOf("err rejects, out rows", "out rows, err rejects")) {
                for (last in listOf("rejects = k.rejects", "k.rejects -> rejects")) {
                    val program =
                        few(ports, cast, "k -> filter(n > 0)", last) +
                            "few.rows -> display(shown)\nfew.rejects -> display(bad)"
                    withClue("$ports · $last") {
                        // One cause, one message: at the step, and not at the output that has no value for it.
                        refused(program, "TTRP-CTL-009", "    k -> filter(n > 0)")
                        refused(
                            program.replace("few.rows -> display(shown)\n", ""),
                            "TTRP-CTL-009",
                            "    k -> filter(n > 0)",
                        )
                        passes(program.replace("    k -> filter", "    rows = k -> filter"))
                    }
                }
            }
        }

        test("who reads a container without naming an output never gets its rejected rows") {
            for (ports in listOf("err rejects, out rows", "out rows, err rejects")) {
                val body = few(ports, cast, "rejects = k.rejects", "rows = filter(k, n > 0)")
                withClue(ports) {
                    val graph = plan("${body}few -> display(shown)").graph!!
                    val shown = graph.nodes.values.single { it is Display }
                    val read = graph.edges.single { it.to.nodeId == shown.id }.from
                    read.port shouldBe "rows"
                }
            }
        }

        test("a container without a statement gives nothing") {
            val program = "container few(out rows) target polars {\n}\nfew.rows -> display(shown)"
            refused(program, "TTRP-CTL-008", program.lines().first(), "`few.rows`")
        }

        test("an output without a value that nobody reads passes") {
            passes(few("out rows, out other", "rows = filter(s, amount > 0)") + "few.rows -> display(shown)")
            passes(few("out other, out rows", "rows = filter(s, amount > 0)") + "few.rows -> display(shown)")
        }

        test("the only output has the rows of the last step, and the rejected rows have their own") {
            val rows = "k -> filter(n > 0)"
            for (ports in listOf("err rejects, out rows", "out rows, err rejects")) {
                for (rejects in listOf("rejects = k.rejects", "k.rejects -> rejects")) {
                    val orders =
                        listOf(
                            listOf(cast, rejects, rows),
                            listOf(cast, rejects, "rows = $rows"),
                            listOf(cast, "rows = $rows", rejects),
                            listOf(cast, "$rows -> rows", rejects),
                        )
                    for (body in orders) {
                        val few = few(ports, *body.toTypedArray())
                        withClue(few) {
                            values(few + "few.rows -> display(shown)\nfew.rejects -> display(bad)") shouldBe
                                mapOf("rows" to "Filter.out", "rejects" to "Project.out")
                        }
                    }
                }
            }
        }

        test("the only output gets the last step without being named") {
            passes(few("out rows", "s -> filter(amount > 0)") + "few.rows -> display(shown)")
            passes(
                few("out rows, err rejects", cast, "rejects = k.rejects", "k -> filter(n > 0)") +
                    "few.rows -> display(shown)\nfew.rejects -> display(bad)",
            )
        }

        test("an output that an arrow in the container writes has a value") {
            passes(
                few("out big, out small", "s -> filter(amount > 60000) -> big", "small = filter(s, amount <= 60000)") +
                    "few.big -> display(big)\nfew.small -> display(small)",
            )
        }

        // ---- a step without a name ----

        val big = "s -> filter(amount > 60000)"

        for (engine in listOf("polars", "erp_pg")) {
            test("on $engine a step without a name is refused at its place, where no output takes its rows") {
                for ((outputs, body) in listOf(
                    "out rows" to listOf(big, "other = filter(s, amount <= 60000)"),
                    "out rows" to listOf(big, "rows = filter(s, amount <= 60000)"),
                    "out rows" to listOf(big, "s -> filter(amount <= 60000)"),
                    // The last step, where the output has its value by name, or an arrow gives it one.
                    "out rows" to listOf("rows = filter(s, amount <= 60000)", big),
                    "out rows" to listOf("s -> filter(amount <= 60000) -> rows", big),
                    // Nothing says which of two outputs it is.
                    "out rows, out more" to listOf("rows = filter(s, amount <= 60000)", big),
                )) {
                    val program = few(outputs, *body.toTypedArray(), engine = engine) + "few.rows -> display(shown)"
                    refused(program, "TTRP-CTL-009", "    $big")
                }
            }
        }

        test("the output gets the rows of a display or of a store behind the step, so the step is refused") {
            for (effect in listOf("s -> display(seen)", "s -> store(files.b)")) {
                refused(few("out rows", big, effect) + "few.rows -> display(shown)", "TTRP-CTL-009", "    $big")
            }
        }

        test("a name alone is refused too, where no output takes its rows") {
            val k = "k = filter(s, amount > 1)"
            val program = few("out rows", k, "k", "rows = filter(s, amount > 0)") + "few.rows -> display(shown)"
            refused(program, "TTRP-CTL-009", "    k")
            passes(few("out rows", k, "k") + "few.rows -> display(shown)")
        }

        test("the name of an output that has its value, alone on its line, loses nothing") {
            val read = "few.rows -> display(shown)"
            for (body in listOf(
                listOf("rows = $big", "rows"),
                listOf("$big -> rows", "rows"),
                listOf("rows = $big", "rows", "s -> display(seen)"),
            )) {
                passes(few("out rows", *body.toTypedArray()) + read)
            }
            passes(few("out rows, out more", "rows = $big", "more = s -> sort(amount)", "rows") + read)
            // The output's own name saves no other step, and no name of a step.
            val behind = "rows -> filter(amount > 0)"
            refused(few("out rows", "rows = $big", behind) + read, "TTRP-CTL-009", "    $behind")
            refused(few("out rows", "k = $big", "rows = k -> sort(amount)", "k") + read, "TTRP-CTL-009", "    k")
        }

        test("each step that is lost is named, and an output without a value beside them is not") {
            val program =
                few("out rows, out more", big, "s -> sort(amount)") +
                    "few.rows -> display(shown)\nfew.more -> display(more)"
            errors(program).map { it.id.id to it.location.line } shouldBe
                listOf("TTRP-CTL-009" to 5, "TTRP-CTL-009" to 6)
        }

        test("a display and a store have no name and lose nothing, wherever they stand") {
            for (effect in listOf("s -> display(seen)", "$big -> store(files.b)")) {
                val rows = "rows = filter(s, amount > 0)"
                passes(few("out rows", effect, rows) + "few.rows -> display(shown)")
                passes(few("out rows", rows, effect) + "few.rows -> display(shown)")
            }
        }

        test("a step with a name that nobody reads passes") {
            passes(few("out rows", "k = $big", "rows = filter(s, amount > 0)") + "few.rows -> display(shown)")
        }

        test("the output of an SQL text and of a bare file has a value") {
            val text = "container own target erp_pg ${q}sql\n    select account_id, region from erp.accounts\n$q\n"
            passes(
                text +
                    "container next(in t, out found) target polars {\n    found = filter(t, region = \"north\")\n}\n" +
                    "own -> next.t\nnext.found -> display(found)",
            )
            passes("select account_id, region from erp.accounts where region = 'north'\n", "bare.ttr.sql")
        }
    })
