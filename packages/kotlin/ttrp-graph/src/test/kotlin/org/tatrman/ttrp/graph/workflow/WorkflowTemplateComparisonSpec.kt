// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PiecePrinter
import java.nio.file.Files

/**
 * A step that asks an LLM for a template holds the whole answer as one text, so a comparison with a template's name is
 * never true. Beside each such text stands the nearest one that is right.
 */
class WorkflowTemplateComparisonSpec :
    StringSpec({
        val f = WorkflowFixtures
        val both = "closed_list_with_params"
        val typed = "typed := call type_change(remark: request.note)"
        val done = "return { outcome: request.note }"

        val read = "x := call read_order_block(block_id: request.block)"

        fun said(
            steps: String,
            more: String = "",
            files: List<Pair<String, String>> = emptyList(),
        ) = f.findings(steps, both, more, files)

        fun refused(
            steps: String,
            text: String = "change_quantity",
            more: String = "",
            files: List<Pair<String, String>> = emptyList(),
        ) = withClue(steps) {
            val found = said(steps, more, files)
            found shouldHaveSize 1
            found.single().substringBefore(' ') shouldBe "TTRP-WF-032"
            found.single() shouldContain "compares `$text` with an answer of the template list `order_changes`"
            found.single() shouldContain "or `unknown`, so the two are never equal"
        }

        fun right(
            steps: String,
            more: String = "",
            files: List<Pair<String, String>> = emptyList(),
        ) = withClue(steps) { said(steps, more, files).shouldBeEmpty() }

        "a condition" {
            fun asks(condition: String) = "$typed\nif $condition { $read }\n$done"
            for (wrong in listOf(
                "typed.change = \"change_quantity\"",
                "\"change_quantity\" = typed.change",
                "typed.change <> \"change_quantity\"",
                "typed.change in (\"unknown\", \"change_quantity\")",
                "request.order > 1 and not (typed.change = \"change_quantity\")",
                "coalesce(typed.change, \"none\") = \"change_quantity\"",
            )) {
                refused(asks(wrong))
            }
            for (right in listOf(
                "typed.change = \"unknown\"",
                "typed.change <> \"unknown\"",
                // the whole answer begins so
                "typed.change = \"{}\"",
                "typed.change is null",
                "typed.change = request.note",
                "request.note = \"change_quantity\"",
                "coalesce(typed.change, \"none\") = \"none\"",
                "substring(typed.change, 1, 3) = \"abc\"",
            )) {
                right(asks(right))
            }
        }

        "a name that no template has is refused as well" {
            refused("$typed\nif typed.change = \"other\" { fail \"no\" }\n$done", text = "other")
        }

        "a case of a switch" {
            fun on(case: String) =
                "$typed\nswitch typed.change {\n    case \"$case\": { $read }\n" +
                    "    else: { }\n}\n$done"
            refused(on("change_quantity"))
            right(on("unknown"))
        }

        "through a let, and in one" {
            refused("$typed\nlet c := typed.change\nif c = \"change_quantity\" { fail \"no\" }\n$done")
            right("$typed\nlet c := typed.change\nif c = \"unknown\" { fail \"no\" }\n$done")
            refused("$typed\nlet yes := typed.change = \"change_quantity\"\n$done")
            // one branch gives a text of which nothing is known
            right(
                "$typed\nlet c := case when request.order > 1 then typed.change else request.note end\n" +
                    "if c = \"change_quantity\" { fail \"no\" }\n$done",
            )
        }

        "out of a do" {
            fun inner(outcome: String) =
                """
                workflow inner_one {
                    request: ask
                    result: answer
                    llm: closed_list_with_params
                    typed := call type_change(remark: request.note)
                    return { outcome: $outcome }
                }
                """

            fun asks(text: String) =
                "x := do inner_one(order: request.order, block: request.block, note: request.note)\n" +
                    "if x.outcome = \"$text\" { fail \"no\" }\n$done"
            refused(asks("change_quantity"), more = inner("typed.change"))
            right(asks("unknown"), more = inner("typed.change"))
            right(asks("change_quantity"), more = inner("request.note"))

            // two ways back: one text of which nothing is known is enough
            fun twice(
                first: String,
                second: String = "typed.change",
            ) = inner(second).replace(
                "return {",
                "if request.order > 1 { return { outcome: $first } }\n                    return {",
            )
            right(asks("change_quantity"), more = twice("request.note"))
            right(asks("change_quantity"), more = twice("typed.change", second = "request.note"))
            refused(asks("change_quantity"), more = twice("typed.change"))
        }

        "the item of a loop, and a set" {
            val notes = "notes := call type_notes(remark: request.note)"

            fun each(text: String) = "$notes\nfor each n in notes { if n.note = \"$text\" { fail \"no\" } }\n$done"
            refused(each("change_quantity"), files = f.shop)
            right(each("unknown"), files = f.shop)

            fun any(text: String) = "$notes\nif exists(notes, note = \"$text\") { fail \"no\" }\n$done"
            refused(any("change_quantity"), files = f.shop)
            right(any("unknown"), files = f.shop)
            // the members are the set's, also behind another value
            refused(
                "$notes\nif request.order > 1 and exists(notes, note = \"change_quantity\") { fail \"no\" }\n$done",
                files = f.shop,
            )
        }

        "what a recipe answers holds the name of the template, so its columns are not looked at" {
            right(
                "d := decide release_stock_block(block_id: request.block)\n" +
                    "let why := d.because\nif why = \"change_quantity\" { fail \"no\" }\n$done",
            )
        }

        "an item of a closed list is compared by its name" {
            right(
                "kind := call type_order_remark(remark: request.note)\n" +
                    "if kind.remark_type = \"hold\" { fail \"no\" }\n$done",
            )
        }

        "in YAML the same is said, at the line of the condition" {
            val steps = "$typed\nif typed.change = \"change_quantity\" { fail \"no\" }\n$done"
            val dir = f.project(f.CASE to f.text(steps, both))
            val ttr = dir.resolve(f.CASE)
            val yaml = PieceFiles.other(ttr)
            val inTtr = f.plan(dir, f.CASE).diagnostics.single()
            Files.readAllLines(ttr)[inTtr.location.line - 1] shouldContain "if typed.change"
            Files.writeString(
                yaml,
                PiecePrinter.yaml(
                    org.tatrman.ttrp.parser.TtrpParser
                        .parseFile(ttr)
                        .document,
                ),
            )
            Files.delete(ttr)
            val inYaml = f.plan(dir, "${dir.relativize(yaml)}").diagnostics.single()
            inYaml.message shouldBe inTtr.message
            inYaml.id shouldBe inTtr.id
            Files.readAllLines(yaml)[inYaml.location.line - 1] shouldContain "change_quantity"
        }

        "a template with a parameter that no template takes cannot be asked for" {
            val typings = "hartland/automation/typings.ttrm"

            fun with(params: String): List<String> {
                val model = Files.readString(f.project().resolve(typings))
                val changed = model.replace("params: { quantity: int }", "params: { $params }")
                check(changed != model)
                return said("$typed\n$done", files = listOf(typings to changed))
            }
            for (type in listOf("text", "closed_list.moods", "5", "integer")) {
                withClue(type) {
                    with("quantity: int, why: $type").single() shouldBe
                        "TTRP-WF-005 `type_change` cannot be called — `change_quantity.why` of the template list " +
                        "`order_changes` is `$type`, and the parameter of a template is one of `int`, `decimal`, " +
                        "`date`, `timestamp`, `bool`"
                }
            }
            with("quantity: int, day: date, at: timestamp, price: decimal, sure: bool").shouldBeEmpty()
        }
    })
