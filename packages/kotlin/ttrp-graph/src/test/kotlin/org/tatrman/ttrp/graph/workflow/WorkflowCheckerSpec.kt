// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.ttrp.rules.RuleType

private const val DONE = """return { outcome: request.note }"""

/** What a workflow may say: one case for each rule, each with the text that breaks it. */
class WorkflowCheckerSpec :
    StringSpec({
        val f = WorkflowFixtures

        for (name in listOf("format_release", "release_blocked_order", "release_order")) {
            "$name compiles" {
                val p = f.plan(f.project(), "hartland/workflows/$name.ttrp")
                p.diagnostics.map { "${it.id.id} ${it.location.line}: ${it.message}" }.shouldBeEmpty()
                p.workflows.map { it.name } shouldContainExactly listOf(name)
            }
        }

        class Case(
            val rule: String,
            val steps: String,
            val expected: String,
            val llm: String? = null,
            val more: String = "",
        )

        val cases =
            listOf(
                Case(
                    "a call names an operation",
                    "x := call erp_release(block_id: request.block)\n$DONE",
                    "TTRP-WF-005 no `def operation` of the imports is named `erp_release`",
                ),
                Case(
                    "a query is no operation",
                    "x := call order_block_type(block_id: request.block)\n$DONE",
                    "TTRP-WF-005 no `def operation`",
                ),
                Case(
                    "a decide names a recipe",
                    "x := decide release_everything(block_id: request.block)\n$DONE",
                    "TTRP-WF-006 no recipe of this project is named `release_everything`",
                ),
                Case(
                    "a do names a workflow",
                    "x := do release_everything(block: request.block)\n$DONE",
                    "TTRP-WF-007 no workflow of this project is named `release_everything`",
                ),
                Case(
                    "every argument is given",
                    "x := call read_order_block()\n$DONE",
                    "TTRP-WF-008 `read_order_block` is given no `block_id`",
                ),
                Case(
                    "no other argument is given",
                    "x := call read_order_block(block_id: request.block, order: request.order)\n$DONE",
                    "TTRP-WF-008 `read_order_block` takes no `order`",
                ),
                Case(
                    "the key of a write is the service's",
                    "x := call release_order_block(block_id: request.block, action_id: request.note)\n$DONE",
                    "TTRP-WF-008 the service itself writes `action_id`",
                ),
                Case(
                    "an argument is a reference",
                    "x := call read_order_block(block_id: 7)\n$DONE",
                    "TTRP-WF-009 `block_id: 7` is no reference",
                ),
                Case(
                    "an argument has the type the operation declares",
                    "x := call read_order_block(block_id: request.note)\n$DONE",
                    "TTRP-WF-010 `block_id` of `read_order_block` is int, and `request.note` is text",
                ),
                Case(
                    "a recipe's key has the type of its entity",
                    "x := decide release_stock_block(block_id: request.note)\n$DONE",
                    "TTRP-WF-010 `block_id` of the recipe `release_stock_block` is int",
                ),
                Case(
                    "the result has the type its schema declares",
                    "return { outcome: request.block }",
                    "TTRP-WF-010 `outcome` of the result `answer` is text, and `request.block` is int",
                ),
                Case(
                    "a reference names something",
                    "x := call read_order_block(block_id: block.block_id)\n$DONE",
                    "TTRP-WF-011 nothing is named `block` here",
                ),
                Case(
                    "a reference names a field of the request",
                    "x := call read_order_block(block_id: request.id)\n$DONE",
                    "TTRP-WF-011 the request has no field `id`",
                ),
                Case(
                    "a reference names an output the step has",
                    "x := call read_order_block(block_id: request.block)\nreturn { outcome: x.effect }",
                    "TTRP-WF-011 `x` has no output `effect`",
                ),
                Case(
                    "a branch does not read its sibling",
                    """
                    if request.block = 1 { x := call read_order_block(block_id: request.block) }
                    else { let y := x.block_type }
                    $DONE
                    """,
                    "TTRP-WF-012 `x.block_type` is read in another branch",
                ),
                Case(
                    "a case does not read another, however deep it stands",
                    """
                    switch request.block {
                        case 1: { if request.order = 1 { x := call read_order_block(block_id: request.block) } }
                        case 2: { for each b in blocks { let y := x.block_type } }
                    }
                    $DONE
                    """,
                    "TTRP-WF-012 `x.block_type` is read in another branch",
                ),
                Case(
                    "references make no circle",
                    """
                    let a := b
                    let b := a
                    $DONE
                    """,
                    "TTRP-WF-013 `b` is read before the step in line",
                ),
                Case("a step does not read itself", "let a := a\n$DONE", "TTRP-WF-013 `a` is read before"),
                Case(
                    "a condition does not read what stands under it",
                    "if x.effect = \"refused\" { x := call release_order_block(block_id: request.block) }\n$DONE",
                    "TTRP-WF-013 `x.effect` is read before",
                ),
                Case(
                    "no step reads a loop",
                    """
                    blocks := call read_blocks_of_order(order_number: request.order)
                    each_one := for each b in blocks { let t := b.block_type }
                    let y := each_one
                    $DONE
                    """,
                    "TTRP-WF-014 `each_one` is of a `for each`",
                ),
                Case(
                    "no step reads a step inside a loop from outside",
                    """
                    blocks := call read_blocks_of_order(order_number: request.order)
                    for each b in blocks { let t := b.block_type }
                    return { outcome: t }
                    """,
                    "TTRP-WF-014 `t` is of a `for each`",
                ),
                Case(
                    "no step reads the item outside its loop",
                    """
                    blocks := call read_blocks_of_order(order_number: request.order)
                    for each b in blocks { let t := b.block_type }
                    return { outcome: b.block_type }
                    """,
                    "TTRP-WF-014 `b.block_type` is of a `for each`",
                ),
                Case(
                    "there is no while",
                    "while request.block = 1 { let t := 1 }\n$DONE",
                    "TTRP-WF-015 a workflow has no `while`",
                ),
                Case(
                    "a loop runs over a set",
                    "for each b in request.block { let t := 1 }\n$DONE",
                    "TTRP-WF-016 `request.block` is no set",
                ),
                Case(
                    "a loop does not run over one row",
                    "x := call type_order_remark(remark: request.note)\nfor each b in x.remark_type { let t := 1 }\n$DONE",
                    "TTRP-WF-016 `x.remark_type` is no set",
                ),
                Case(
                    "a set is no argument",
                    """
                    blocks := call read_blocks_of_order(order_number: request.order)
                    x := call read_order_block(block_id: blocks)
                    $DONE
                    """,
                    "TTRP-WF-017 `blocks` is a set, and `block_id` of `read_order_block` is one value",
                ),
                Case(
                    "a row is no value",
                    "x := call release_order_block(block_id: request.block)\nreturn { outcome: x }",
                    "TTRP-WF-017 `x` is a row",
                ),
                Case(
                    "a set is no value of an expression",
                    "blocks := call read_blocks_of_order(order_number: request.order)\nlet x := blocks\n$DONE",
                    "TTRP-RUL-011 `blocks` is a set, not a value",
                ),
                Case(
                    "the ways through end",
                    "if request.block = 1 { $DONE }",
                    "TTRP-WF-018 the workflow `case_under_test` can come to its end without",
                ),
                Case("nothing runs after the end", "$DONE\nlet x := 1", "TTRP-WF-018 nothing runs after the end"),
                Case(
                    "no round returns",
                    """
                    blocks := call read_blocks_of_order(order_number: request.order)
                    for each b in blocks { $DONE }
                    $DONE
                    """,
                    "TTRP-WF-018 a `return` inside a `for each`",
                ),
                Case(
                    "a case is written once",
                    "switch request.block { case 1: { } case 1: { } }\n$DONE",
                    "TTRP-WF-019 `1` is written twice",
                ),
                Case(
                    "a case has the type of its switch",
                    "switch request.block { case \"one\": { } }\n$DONE",
                    "TTRP-WF-019 `\"one\"` is text, and the `switch` is int",
                ),
                Case(
                    "a case is a constant",
                    "switch request.block { case request.order: { } }\n$DONE",
                    "TTRP-WF-019 `request.order` is no constant",
                ),
                Case(
                    "a case has no blank at its end",
                    "switch request.note { case \"open \": { } }\n$DONE",
                    "TTRP-EXP-007 \"open \" has a blank at its end, and a text that is compared has none",
                ),
                Case(
                    "a condition compares with no text that has a blank at its end",
                    "if request.note = \"open \" { }\n$DONE",
                    "TTRP-EXP-007 \"open \" has a blank at its end, and a text that is compared has none",
                ),
                Case(
                    "a condition is one",
                    "if request.block { }\n$DONE",
                    "TTRP-RUL-009 `request.block` is int, not a condition",
                ),
                Case(
                    "a step's name does not begin with ttr",
                    "let ttr_block := request.block\n$DONE",
                    "TTRP-WF-004 `ttr_block` cannot name a step",
                ),
                Case("a step is not named request", "let request := 1\n$DONE", "TTRP-WF-004 `request` cannot name"),
                Case(
                    "an output is written once",
                    "let x := 1\nlet x := 2\n$DONE",
                    "TTRP-WF-003 `x` is already written in line",
                ),
                Case(
                    "an output is written once, in two branches as well",
                    "if request.block = 1 { let x := 1 } else { let x := 2 }\n$DONE",
                    "TTRP-WF-003 `x` is already written in line",
                ),
                Case(
                    "a made name meets no written one",
                    "let if_1 := 1\nif request.block = 1 { }\n$DONE",
                    "TTRP-WF-003 `if_1` is also the name the compiler gives to the `if` in line",
                ),
                Case(
                    "a workflow does not run itself",
                    "x := do case_under_test(order: request.order, block: request.block, note: request.note)\n$DONE",
                    "TTRP-WF-020 `case_under_test` runs `case_under_test`",
                ),
                Case("the choice of llm is one of two", DONE, "TTRP-WF-002 `llm: anything` is no choice", "anything"),
                Case(
                    "free text is no argument of a write",
                    """
                    s := call sum_up(remark: request.note)
                    w := call change_order(block_id: request.block, change: s.summary)
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is given free text that an LLM wrote",
                    "closed_list_with_params",
                ),
                Case(
                    "free text that went through an expression is free text",
                    """
                    s := call sum_up(remark: request.note)
                    let t := concat("changed: ", s.summary)
                    w := call change_order(block_id: request.block, change: t)
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is given free text",
                ),
                Case(
                    "no write is reached on free text",
                    """
                    s := call sum_up(remark: request.note)
                    if length(s.summary) > 10 { w := call release_order_block(block_id: request.block) }
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is reached on free text",
                ),
                Case(
                    "a template is not a closed list",
                    """
                    c := call type_change(remark: request.note)
                    w := call change_order(block_id: request.block, change: c.change)
                    $DONE
                    """,
                    "TTRP-WF-022 the write `w` depends on a template",
                ),
                Case(
                    "a write depends on an earlier branch that ends the run",
                    """
                    c := call type_change(remark: request.note)
                    if c.change is null { fail "no change" }
                    w := call release_order_block(block_id: request.block)
                    $DONE
                    """,
                    "TTRP-WF-022 the write `w` depends on a template",
                ),
                Case(
                    "a write depends on the set of its loop",
                    """
                    more := call ask_shop(block_id: request.block)
                    for each b in more { w := call release_order_block(block_id: request.block) }
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is reached on free text",
                ),
                Case(
                    "the address of a later answer is the service's",
                    """
                    x := call start_change(block_id: request.block, report_to: request.note)
                    $DONE
                    """,
                    "TTRP-WF-008 the service itself writes `report_to`",
                ),
                Case(
                    "an answer has no column with the name of a write's output",
                    """
                    x := call odd_change(block_id: request.block, change: request.note)
                    $DONE
                    """,
                    "TTRP-WF-005 the response of `odd_change` has a column `effect`",
                ),
                Case(
                    "no case is the text else",
                    """
                    switch request.note { case "else": { } }
                    $DONE
                    """,
                    "TTRP-WF-019 the text `else` cannot be a case",
                ),
                Case(
                    "what an agent says is free text",
                    """
                    n := call ask_shop(block_id: request.block)
                    w := call change_order(block_id: request.block, change: n.note)
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is given free text",
                    llm = "closed_list_with_params",
                ),
                Case(
                    "a write depends on what lets a workflow before it fail",
                    """
                    x := do inner_one(order: request.order, block: request.block, note: request.note)
                    w := call release_order_block(block_id: request.block)
                    $DONE
                    """,
                    "TTRP-WF-022 the write `w` depends on a template",
                    more =
                        """
                        workflow inner_one {
                            request: ask
                            result: answer
                            c := call type_change(remark: request.note)
                            if c.change is null { fail "no change" }
                            $DONE
                        }
                        """,
                ),
                Case(
                    "a value is what the condition around it is",
                    """
                    s := call sum_up(remark: request.note)
                    if length(s.summary) > 10 { let t := "long" }
                    w := call change_order(block_id: request.block, change: t)
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is given free text",
                ),
                Case(
                    "a result is what the condition around its return is",
                    """
                    x := do inner_one(order: request.order, block: request.block, note: request.note)
                    w := call change_order(block_id: request.block, change: x.outcome)
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is given free text",
                    more =
                        """
                        workflow inner_one {
                            request: ask
                            result: answer
                            s := call sum_up(remark: request.note)
                            if length(s.summary) > 10 { $DONE }
                            return { outcome: request.note }
                        }
                        """,
                ),
                Case(
                    "a write depends on an earlier branch that returns",
                    """
                    c := call type_change(remark: request.note)
                    if c.change is null { $DONE }
                    w := call release_order_block(block_id: request.block)
                    $DONE
                    """,
                    "TTRP-WF-022 the write `w` depends on a template",
                ),
                Case(
                    "a write depends on a fail inside a loop before it",
                    """
                    s := call sum_up(remark: request.note)
                    blocks := call read_blocks_of_order(order_number: request.order)
                    for each b in blocks { if length(s.summary) > 10 { fail "too long" } }
                    w := call release_order_block(block_id: request.block)
                    $DONE
                    """,
                    "TTRP-WF-021 the write `w` is reached on free text",
                ),
            )
        for (c in cases) {
            c.rule {
                val found = f.findings(c.steps, c.llm, c.more)
                withClue(found.joinToString("\n")) {
                    found.any { it.startsWith(c.expected) } shouldBe true
                }
            }
        }

        "one problem is said once: what reads a broken step says nothing more" {
            f.findings(
                """
                x := call erp_release(block_id: request.block)
                let y := x.result_code
                if y = 1 { z := call read_order_block(block_id: y) }
                return { outcome: z.block_type }
                """,
            ) shouldHaveSize 1
        }

        "an agent and a call that returns rows answer a set, a call that returns one answer does not" {
            val w =
                f.checked(
                    """
                    notes := call ask_shop(block_id: request.block)
                    parts := call type_parts(remark: request.note)
                    one   := call type_order_remark(remark: request.note)
                    for each n in notes { let a := n.note }
                    for each p in parts { let b := p.remark_type }
                    $DONE
                    """,
                )
            w.steps.filterIsInstance<CheckedStep.Call>().associate { it.name to it.set } shouldBe
                mapOf("notes" to true, "parts" to true, "one" to false)
        }

        "a recipe is handed a set, and none with free text that its rule set reads" {
            fun handed(operation: String) =
                """
                notes := call $operation(block_id: request.block)
                d := decide shop_says(block_id: request.block, notes: notes)
                for each v in d { let r := v.route }
                $DONE
                """
            // The rows of a query are nobody's free text; a table of `mode: all` answers a set, so a loop runs over it.
            f.findings(handed("read_notes"), files = f.shop).shouldBeEmpty()
            f.findings(handed("ask_shop"), files = f.shop).single() shouldStartWith
                "TTRP-WF-021 `d` hands `notes` to a rule set, which reads free text of it that an LLM wrote"
        }

        "what a recipe decides is of the class of the set it is handed" {
            val steps =
                """
                notes := call type_notes(remark: request.note)
                d := decide shop_says(block_id: request.block, notes: notes)
                w := call change_order(block_id: request.block, change: d.because)
                $DONE
                """
            f.errors(steps, files = f.shop).single() shouldStartWith "TTRP-WF-022 the write `w` depends on a template"
            f.errors(steps, "closed_list_with_params", files = f.shop).shouldBeEmpty()
            f.errors(steps.replace("type_notes", "find_notes"), files = f.shop).shouldBeEmpty()
        }

        "a step that may not have run can be read" {
            val w =
                f.checked(
                    """
                    if request.block = 1 { x := call release_order_block(block_id: request.block) }
                    return { outcome: x.effect }
                    """,
                )
            (w.steps.last() as CheckedStep.Return).value.getValue("outcome").text shouldBe "x.effect"
        }

        "a write may follow a typing only when the recipe says so" {
            val steps =
                """
                d := decide release_comment_block(block_id: request.block)
                if d.route = "release" { w := call release_order_block(block_id: request.block) }
                $DONE
                """
            f.findings(steps).shouldBeEmpty()
            val recipe = "hartland/recipes/release_comment_block.ttrp"
            val silent =
                java.nio.file.Files
                    .readString(f.hero.resolve(recipe))
                    .replace("write_may_follow_typing: true", "")
            f.findings(steps, files = listOf(recipe to silent)).single() shouldStartWith
                "TTRP-WF-023 the write `w` follows the typing of `release_comment_block`"
        }

        "an llm step between a silent recipe and a write does not speak for the recipe" {
            val recipe = "hartland/recipes/release_comment_block.ttrp"
            val silent =
                java.nio.file.Files
                    .readString(f.hero.resolve(recipe))
                    .replace("write_may_follow_typing: true", "")
            f
                .errors(
                    """
                    d := decide release_comment_block(block_id: request.block)
                    t := call type_order_remark(remark: d.route)
                    if t.remark_type = "release_now" { w := call release_order_block(block_id: request.block) }
                    $DONE
                    """,
                    files = listOf(recipe to silent),
                ).single() shouldStartWith
                "TTRP-WF-023 the write `w` follows the typing of `release_comment_block`"
        }

        "the class each step depends on, and the one write that waits for an approval" {
            val w =
                f.checked(
                    """
                    t := call type_order_remark(remark: request.note)
                    a := call release_order_block(block_id: request.block)
                    if t.remark_type = "hold" { b := call release_order_block(block_id: request.block) }
                    c := call type_change(remark: request.note)
                    d := call change_order(block_id: request.block, change: c.change)
                    $DONE
                    """,
                    llm = "closed_list_with_params",
                )
            w.taints.mapValues { it.value.spelling } shouldBe
                mapOf("t" to "none", "a" to "none", "b" to "closed", "c" to "none", "d" to "templated")
            w.allSteps
                .filterIsInstance<CheckedStep.Call>()
                .filter { w.needsApproval(it) }
                .map { it.name } shouldBe
                listOf("d")
        }

        "an agent without a response answers one row, its words" {
            val w =
                f.checked(
                    """
                    words := call ask_words(block_id: request.block)
                    return { outcome: words.text }
                    """,
                )
            val call = w.steps.first() as CheckedStep.Call
            call.set shouldBe false
            call.out.columns shouldBe listOf(WorkflowColumn("text", RuleType.TEXT))
        }

        "a write does not take an agent's words" {
            f
                .findings(
                    """
                    words := call ask_words(block_id: request.block)
                    w := call change_order(block_id: request.block, change: words.text)
                    $DONE
                    """,
                ).single() shouldStartWith "TTRP-WF-021 the write `w` is given free text"
        }

        "what an llm step answers is of the class its call declares, whatever it was asked with" {
            val w =
                f.checked(
                    """
                    words := call ask_words(block_id: request.block)
                    t := call type_order_remark(remark: words.text)
                    if t.remark_type = "release_now" { a := call release_order_block(block_id: request.block) }
                    c := call type_change(remark: words.text)
                    d := call change_order(block_id: request.block, change: c.change)
                    $DONE
                    """,
                    llm = "closed_list_with_params",
                )
            w.taints.mapValues { it.value.spelling } shouldBe
                mapOf("words" to "none", "t" to "free", "a" to "closed", "c" to "free", "d" to "templated")
            w.allSteps
                .filterIsInstance<CheckedStep.Call>()
                .filter { w.needsApproval(it) }
                .map { it.name } shouldBe listOf("d")
        }

        "a write that follows a closed item picked out of a template asks for no approval" {
            val w =
                f.checked(
                    """
                    typed := call type_change(remark: request.note)
                    kind := call type_order_remark(remark: typed.change)
                    if kind.remark_type = "hold" { w := call release_order_block(block_id: request.block) }
                    $DONE
                    """,
                    llm = "closed_list_with_params",
                )
            w.taints.getValue("w").spelling shouldBe "closed"
            w.allSteps
                .filterIsInstance<CheckedStep.Call>()
                .filter { w.needsApproval(it) }
                .shouldBeEmpty()
        }

        "a template handed through a do to a write that asks for no approval is refused" {
            fun inner(change: String) =
                """
                workflow change_on_hold {
                    request: ask
                    result: answer
                    llm: closed_list_with_params
                    typed := call type_change(remark: request.note)
                    kind := call type_order_remark(remark: typed.change)
                    if kind.remark_type = "hold" {
                        w := call change_order(block_id: request.block, change: $change)
                    }
                    $DONE
                }
                """
            val hand =
                """
                wanted := call type_change(remark: request.note)
                x := do change_on_hold(order: request.order, block: request.block, note: wanted.change)
                return { outcome: x.outcome }
                """
            val both = "closed_list_with_params"
            f.findings(hand, both, inner("request.note")).single() shouldStartWith
                "TTRP-WF-025 the write `w` of the workflow `change_on_hold` depends here on a template"
            // The template itself is an argument of this write, so it asks for an approval by its own text.
            f.findings(hand, both, inner("typed.change")).shouldBeEmpty()
        }

        "an llm step has the class of the conditions and the loops it stands in" {
            f
                .findings(
                    """
                    words := call ask_words(block_id: request.block)
                    if length(words.text) > 10 { t := call type_order_remark(remark: request.note) }
                    if t.remark_type = "release_now" { w := call release_order_block(block_id: request.block) }
                    $DONE
                    """,
                ).single() shouldStartWith "TTRP-WF-021 the write `w` is reached on free text"
            f
                .findings(
                    """
                    notes := call ask_shop(block_id: request.block)
                    for each n in notes {
                        t := call type_order_remark(remark: n.note)
                        if t.remark_type = "release_now" { w := call release_order_block(block_id: request.block) }
                    }
                    $DONE
                    """,
                ).single() shouldStartWith "TTRP-WF-021 the write `w` is reached on free text"
        }

        "a field that an llm call declares free stays free" {
            f
                .findings(
                    """
                    words := call ask_words(block_id: request.block)
                    s := call sum_up(remark: words.text)
                    w := call change_order(block_id: request.block, change: s.summary)
                    $DONE
                    """,
                ).single() shouldStartWith "TTRP-WF-021 the write `w` is given free text"
        }

        "through a do, a write is held to the workflow that holds it and to the one that runs it" {
            fun inner(
                llm: String,
                steps: String,
            ) = """
                workflow inner_one {
                    request: ask
                    result: answer
                    llm: $llm
                    $steps
                    $DONE
                }
                """
            val hand =
                """
                c := call type_change(remark: request.note)
                x := do inner_one(order: request.order, block: request.block, note: c.change)
                return { outcome: x.outcome }
                """
            val change = "w := call change_order(block_id: request.block, change: request.note)"
            val both = "closed_list_with_params"
            f.findings(hand, both, inner("closed_static_list", change)).single() shouldStartWith
                "TTRP-WF-024 the write `w` of the workflow `inner_one` depends on a template that an LLM filled, and `inner_one`"
            f.findings(hand, null, inner(both, change)).single() shouldContain
                "and `case_under_test` allows closed lists only"
            f.findings(hand, both, inner(both, change)).single() shouldStartWith "TTRP-WF-025 the write `w`"
            val typed =
                """
                c := call type_change(remark: request.note)
                w := call change_order(block_id: request.block, change: c.change)
                """
            f.findings(hand, both, inner(both, typed)).shouldBeEmpty()
        }

        "what a do returns keeps its class" {
            f
                .findings(
                    """
                    x := do inner_one(order: request.order, block: request.block, note: request.note)
                    w := call change_order(block_id: request.block, change: x.outcome)
                    $DONE
                    """,
                    more =
                        """
                        workflow inner_one {
                            request: ask
                            result: answer
                            s := call sum_up(remark: request.note)
                            return { outcome: s.summary }
                        }
                        """,
                ).single() shouldStartWith "TTRP-WF-021 the write `w` is given free text"
        }

        "two workflows that run each other make a circle" {
            f
                .findings(
                    "x := do inner_one(order: request.order, block: request.block, note: request.note)\n$DONE",
                    more =
                        """
                        workflow inner_one {
                            request: ask
                            result: answer
                            x := do case_under_test(order: request.order, block: request.block, note: request.note)
                            $DONE
                        }
                        """,
                ).any {
                    it.startsWith(
                        "TTRP-WF-020 `case_under_test` runs `inner_one` runs `case_under_test`",
                    )
                } shouldBe
                true
        }

        "a deployment on behalf of the user warns when its workflow writes" {
            val world = "hartland/worlds/hero.ttrm"
            val text =
                java.nio.file.Files
                    .readString(f.hero.resolve(world))
                    .replace("run_as: identity.automation_decider,\n        user: gates_writes", "run_as: on_behalf_of")
            val dir = f.project(world to text)
            java.nio.file.Files
                .delete(dir.resolve("hartland/worlds/hero.yaml"))
            val p = f.plan(dir, "hartland/workflows/release_blocked_order.ttrp")
            p.ok shouldBe true
            p.diagnostics.single().message shouldStartWith
                "`release_blocked_order` writes, and the deployment `release_blocked_order` runs it on behalf of the user"
        }
    })
