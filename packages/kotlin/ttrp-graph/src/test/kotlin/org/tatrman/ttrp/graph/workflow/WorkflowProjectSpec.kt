// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Files
import java.nio.file.Path

/** Workflows that run one another, each in a document of its own, as a project has them. */
class WorkflowProjectSpec :
    StringSpec({
        val f = WorkflowFixtures
        val done = "return { outcome: request.note }"

        fun at(name: String) = "hartland/workflows/$name.ttrp"

        fun doc(
            name: String,
            steps: String,
            llm: String? = null,
        ) = at(name) to f.text(steps, llm).replace("case_under_test", name)

        fun runs(name: String) = "$name := do $name(order: request.order, block: request.block, note: request.note)"

        fun project(vararg docs: Pair<String, String>): Path = f.project(*docs)

        fun found(
            dir: Path,
            name: String,
        ): List<String> {
            val p = f.plan(dir, at(name))
            p.ok shouldBe p.diagnostics.none { it.severity == org.tatrman.ttrp.diagnostics.Severity.ERROR }
            return p.diagnostics.map { "${it.id.id} ${it.message}".replace("$dir/", "") }
        }

        val mayFail =
            """
            s := call sum_up(remark: request.note)
            if length(s.summary) > 10 { fail "too long" }
            $done
            """
        val writes = "w := call release_order_block(block_id: request.block)"

        "a fail is felt by the writes of every workflow above it, however deep it stands" {
            val dir =
                project(
                    doc("a", "${runs("b")}\n$writes\n$done"),
                    doc("b", "${runs("c")}\n$done"),
                    doc("c", "${runs("d")}\n$done"),
                    doc("d", mayFail),
                    doc(
                        "in_loop",
                        "blocks := call read_blocks_of_order(order_number: request.order)\n" +
                            "for each block in blocks { ${runs("c")} }\n$writes\n$done",
                    ),
                    doc("in_branch", "if request.block = 1 { ${runs("c")} }\n$writes\n$done"),
                    doc("before", "$writes\n${runs("b")}\n$done"),
                )
            // three, two and one between the write and the fail
            for (name in listOf("a", "in_loop", "in_branch")) {
                withClue(name) {
                    found(dir, name).single() shouldStartWith "TTRP-WF-021 the write `w` is reached on free text"
                }
            }
            for (name in listOf("b", "c", "d", "before")) withClue(name) { found(dir, name).shouldBeEmpty() }
        }

        "a write is followed through every workflow between it and the one that is checked" {
            val dir =
                project(
                    doc(
                        "a",
                        "s := call sum_up(remark: request.note)\n" +
                            "b := do b(order: request.order, block: request.block, note: s.summary)\n$done",
                    ),
                    doc(
                        "under",
                        "s := call sum_up(remark: request.note)\n" +
                            "if length(s.summary) > 10 { ${runs("b")} }\n$done",
                    ),
                    doc("b", "${runs("c")}\n$done"),
                    doc("c", "${runs("d")}\n$done"),
                    doc("d", "w := call change_order(block_id: request.block, change: request.note)\n$done"),
                )
            found(dir, "a").single() shouldStartWith "TTRP-WF-021 the write `w` of the workflow `d` is given free text"
            found(dir, "under").single() shouldStartWith "TTRP-WF-021 the write `w` of the workflow `d` is reached on"
            found(dir, "b").shouldBeEmpty()
        }

        "a set with free text that a workflow below hands to a rule set is refused where that workflow is run" {
            val hands =
                """
                notes := call find_notes(remark: request.note)
                d := decide shop_says(block_id: request.block, notes: notes)
                $done
                """
            val dir =
                project(
                    doc(
                        "a",
                        "s := call sum_up(remark: request.note)\n" +
                            "b := do b(order: request.order, block: request.block, note: s.summary)\n$done",
                    ),
                    doc("b", hands),
                    doc(
                        "over",
                        "s := call sum_up(remark: request.note)\n" +
                            "x := do through(order: request.order, block: request.block, note: s.summary)\n$done",
                    ),
                    doc("through", "${runs("b")}\n$done"),
                    *f.shop.toTypedArray(),
                )
            for (name in listOf("a", "over")) {
                withClue(name) {
                    found(dir, name).single() shouldBe
                        "TTRP-WF-021 `d` of the workflow `b` hands `notes` to a rule set, which reads free text " +
                        "of it that an LLM wrote"
                    f
                        .plan(dir, at(name))
                        .diagnostics
                        .single()
                        .location.file shouldBe dir.resolve(at(name)).toString()
                }
            }
            for (name in listOf("b", "through")) withClue(name) { found(dir, name).shouldBeEmpty() }
        }

        "a document of workflows holds nothing else" {
            val (path, text) = doc("a", done)
            val dir = project(path to "$text\nrules r(x: int) { if x = 1 then a else b }\n")
            found(dir, "a").single() shouldStartWith "TTRP-WF-001 a document of workflows holds its world, its imports"
        }

        "a workflow of a document with an error is not run" {
            val broken =
                mapOf(
                    "= for :=" to doc("b", "w = call release_order_block(block_id: request.block)\n$done"),
                    "cal for call" to doc("b", "w := cal release_order_block(block_id: request.block)\n$done"),
                    "no name" to doc("b", "call release_order_block(block_id: request.block)\n$done"),
                    "no colon" to doc("b", "w := call release_order_block(block_id request.block)\n$done"),
                    "an unknown world" to
                        doc("b", done).let { (p, t) ->
                            p to t.replace("hartland.worlds.hero", "hartland.worlds.nowhere")
                        },
                    "something else beside it" to
                        doc("b", done).let { (p, t) -> p to t + "\nrules r(x: int) { if x = 1 then a else b }\n" },
                )
            for ((why, b) in broken) {
                withClue(why) {
                    val dir = project(doc("a", "${runs("b")}\n$done"), doc("over", "${runs("a")}\n$done"), b)
                    found(dir, "a").single() shouldBe
                        "TTRP-WF-007 the workflow `b` has an error of its own, in ${at("b")}"
                    found(dir, "over").single() shouldStartWith "TTRP-WF-007 the workflow `a` has an error of its own"
                    f.plan(dir, at("b")).ok shouldBe false
                    // What nobody runs is nobody's trouble.
                    found(project(doc("alone", done), b), "alone").shouldBeEmpty()
                }
            }
        }

        "a workflow that did not pass never goes without an error in its own document" {
            val file = "/p/a.ttrp"
            val decl =
                org.tatrman.ttrp.parser.TtrpParser
                    .parseString(f.text(done), file)
                    .document.statements
                    .filterIsInstance<org.tatrman.ttrp.ast.WorkflowDecl>()
            val elsewhere =
                org.tatrman.ttrp.diagnostics.TtrpDiagnostic(
                    org.tatrman.ttrp.diagnostics.TtrpDiagnosticId.WF_021,
                    org.tatrman.ttrp.diagnostics.Severity.ERROR,
                    "free text",
                    decl.single().nameLocation.copy(file = "/p/b.ttrp", line = 9),
                )
            val left = WorkflowLibrary(emptyMap(), listOf(elsewhere)).ownOf(file, decl).diagnostics.single()
            left.message shouldBe "the workflow `case_under_test` does not pass its checks: /p/b.ttrp:9 free text"
            left.location shouldBe decl.single().nameLocation
            WorkflowLibrary(emptyMap(), emptyList()).ownOf(file, decl).diagnostics shouldHaveSize 1
        }

        "a workflow that two documents write is not run" {
            val dir =
                project(
                    doc("a", "${runs("b")}\n$done"),
                    doc("b", done),
                    at("other") to f.text("$writes\n$done").replace("case_under_test", "b"),
                )
            found(dir, "a").single() shouldBe
                "TTRP-WF-007 the workflow `b` is written twice, in ${at("b")} and in ${at("other")}"
            found(dir, "b").single() shouldStartWith "TTRP-WF-001 the workflow `b` is also written in ${at("other")}"
            found(dir, "other").single() shouldStartWith "TTRP-WF-001 the workflow `b` is also written in ${at("b")}"
        }

        "a circle across documents is named in each of them" {
            fun circle(vararg names: String) =
                project(
                    *names
                        .mapIndexed { i, n -> doc(n, "${runs(names[(i + 1) % names.size])}\n$done") }
                        .toTypedArray(),
                    doc("above", "${runs("a")}\n$done"),
                )
            val two = circle("a", "b")
            found(two, "a").single() shouldBe "TTRP-WF-020 `a` runs `b` runs `a`"
            found(two, "b").single() shouldBe "TTRP-WF-020 `b` runs `a` runs `b`"
            val three = circle("a", "b", "c")
            found(three, "a").single() shouldBe "TTRP-WF-020 `a` runs `b` runs `c` runs `a`"
            found(three, "b").single() shouldBe "TTRP-WF-020 `b` runs `c` runs `a` runs `b`"
            found(three, "c").single() shouldBe "TTRP-WF-020 `c` runs `a` runs `b` runs `c`"
            found(three, "above").single() shouldBe
                "TTRP-WF-007 the workflow `a` has an error of its own, in ${at("a")}"
        }

        "a document is the one an editor has open, however its address is written" {
            val dir = project(doc("a", done))
            val text = Files.readString(dir.resolve(at("a")))
            for (folder in listOf("my flows", "příkazy", "a%20b", "a+b")) {
                val file = dir.resolve("hartland").resolve(folder).resolve("a.ttrp")
                Files.createDirectories(file.parent)
                Files.deleteIfExists(dir.resolve(at("a")))
                Files.writeString(file, text)
                for (address in listOf(file.toString(), file.toUri().toString(), "file://$file")) {
                    withClue(address) {
                        val p =
                            org.tatrman.ttrp.graph
                                .TtrpPipeline(
                                    org.tatrman.ttrp.project
                                        .TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                                    dir,
                                ).plan(text, address)
                        p.diagnostics.map { it.message }.shouldBeEmpty()
                        p.workflows.shouldHaveSize(1)
                    }
                }
                Files.delete(file)
            }
        }
    })
