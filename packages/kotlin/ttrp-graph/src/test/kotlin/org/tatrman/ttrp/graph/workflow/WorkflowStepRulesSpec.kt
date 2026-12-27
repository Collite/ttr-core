// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.ttrp.diagnostics.Severity
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory

/**
 * What a step may set for itself, which steps have certainly run, how long a name is and what may be missing. Each rule
 * is asked with the texts that come closest to getting around it.
 */
class WorkflowStepRulesSpec :
    StringSpec({
        val f = WorkflowFixtures
        val done = "return { outcome: request.note }"
        val blocks = "blocks := call read_blocks_of_order(order_number: request.order)"

        fun at(name: String) = "hartland/workflows/$name.ttrp"

        /** What is said in the document of a workflow that runs [steps] three workflows below. */
        fun deep(steps: String): Map<String, List<String>> {
            fun doc(
                name: String,
                text: String,
            ) = at(name) to f.text(text).replace("case_under_test", name)

            fun runs(name: String) =
                "$name := do $name(order: request.order, block: request.block, note: request.note)\n$done"
            val dir = f.project(doc("a", runs("b")), doc("b", runs("c")), doc("c", runs("d")), doc("d", steps))
            return listOf("a", "d").associateWith { n ->
                val p = f.plan(dir, at(n))
                p.ok shouldBe p.diagnostics.none { it.severity == Severity.ERROR }
                p.diagnostics.map { "${it.id.id} ${it.message}".replace("$dir/", "") }
            }
        }

        // ---- a step's own values ----

        "a call may have a time-out and a retry of its own" {
            for (own in listOf(
                "{ timeout: 5 seconds }",
                "{ retry: 2 }",
                "{ retry: none }",
                "{ timeout: 2 working_days, retry: 3 }",
                "{ retry: 1, timeout: 1 minutes, }",
            )) {
                withClue(
                    own,
                ) { f.findings("w := call release_order_block(block_id: request.block) $own\n$done").shouldBeEmpty() }
            }
            f
                .findings(
                    "timeout := call read_order_block(block_id: request.block) { timeout: 5 seconds }\n" +
                        "let retry := timeout.block_type\nreturn { outcome: retry }",
                ).shouldBeEmpty()
        }

        "a value that is none is refused" {
            for ((own, why) in listOf(
                "timeout: 0 seconds" to "`timeout: 0 seconds` is no time",
                "timeout: 30" to "`timeout: 30` is no time",
                "timeout: none" to "`timeout: none` is no time",
                "timeout: 3 fortnights" to "`timeout: 3 fortnights` is no time",
                "retry: 0" to "`retry: 0` is neither `none` nor a number of sends",
                "retry: twice" to "`retry: twice` is neither `none` nor a number of sends",
                "retry: 2 days" to "`retry: 2 days` is neither `none` nor a number of sends",
                "timeout: 99999999999999999999 seconds" to "`timeout: 99999999999999999999 seconds` is no time",
                "retry: 99999999999999999999" to "`retry: 99999999999999999999` is neither `none` nor",
                "retry: 2, retry: 3" to "`retry` is written twice",
                "timeouts: 5 seconds" to "a `call` has no `timeouts`",
            )) {
                withClue(own) {
                    f
                        .findings("r := call read_order_block(block_id: request.block) { $own }\n$done")
                        .single() shouldStartWith "TTRP-WF-028 $why"
                }
            }
        }

        "only a call has them" {
            f
                .findings("d := decide release_stock_block(block_id: request.block) { timeout: 5 seconds }\n$done")
                .single() shouldStartWith "TTRP-WF-028 a `decide` has no `timeout`"
            f
                .findings("d := do format_release() { retry: 2 }\n$done")
                .single() shouldStartWith "TTRP-WF-028 a `do` has no `retry`"
        }

        "a write without a key is not sent again, wherever it stands" {
            val write = "w := call note_order(remark: request.note)"
            val said = "TTRP-WF-028 `w` cannot have a `retry`: `note_order` writes and has no key"
            for (text in listOf(
                "$write { retry: 2 }",
                "$write { timeout: 5 seconds, retry: 1 }",
                "if request.block = 1 { $write { retry: 2 } }",
                "$blocks\nfor each b in blocks { $write { retry: 2 } }",
            )) {
                withClue(text) { f.findings("$text\n$done").single() shouldStartWith said }
            }
            val found = deep("$write { retry: 2 }\n$done")
            found.getValue("d").single() shouldStartWith said
            found.getValue("a").single() shouldStartWith "TTRP-WF-007"
            f.findings("$write { timeout: 5 seconds, retry: none }\n$done").shouldBeEmpty()
        }

        // ---- a set as a whole ----

        val maybe = "if request.block = 1 { $blocks }"

        "a set that may not have been read is not read as a whole" {
            val said = "TTRP-WF-029 `blocks` is a set, and the step that returns it (line"
            for ((what, text) in mapOf(
                "count" to "$maybe\nlet n := count(blocks)",
                "exists" to "$maybe\nlet n := exists(blocks)",
                "exists with a condition" to "$maybe\nlet n := exists(blocks, block_type = \"stock\")",
                "every" to "$maybe\nlet n := every(blocks, block_type = \"stock\")",
                "sum" to "$maybe\nlet n := sum(blocks.block_id)",
                "min" to "$maybe\nlet n := min(blocks.block_id)",
                "the" to "$maybe\nlet n := the(blocks.block_id)",
                "inside an expression" to
                    "$maybe\nlet n := coalesce(1 + count(blocks), 0)",
                "the same condition again" to "$maybe\nif request.block = 1 { let n := count(blocks) }",
                "a condition" to "$maybe\nif exists(blocks) { let n := 1 }",
                "a switch" to "$maybe\nswitch count(blocks) { case 1: { } }",
                "a loop" to "$maybe\nfor each b in blocks { let n := b.block_id }",
                "a branch of a branch" to
                    "if request.block = 1 { if request.order = 1 { $blocks }\nlet n := count(blocks) }",
                "a case" to "switch request.block { case 1: { $blocks } }\nlet n := count(blocks)",
                "an else" to "if request.block = 1 { } else { $blocks }\nlet n := count(blocks)",
                "both in a loop" to
                    "all := call read_blocks_of_order(order_number: request.order)\n" +
                    "for each a in all { if a.block_id = 1 { $blocks }\nfor each b in blocks { let n := 1 } }",
            )) {
                withClue(what) { f.errors("$text\n$done").single() shouldStartWith said }
            }
            // What is wrong is said once, and the other branch has a message of its own.
            for (n in listOf("count(blocks)", "sum(blocks.block_id)", "the(blocks.block_id)")) {
                withClue(n) {
                    f.errors("if request.block = 1 { $blocks } else { let n := $n }\n$done").single() shouldStartWith
                        "TTRP-WF-012 `blocks"
                }
            }
            val found = deep("$maybe\nlet n := count(blocks)\n$done")
            found.getValue("d").single() shouldStartWith said
            found.getValue("a").single() shouldStartWith "TTRP-WF-007"
        }

        "`the` over a set that may not have been read says what is allowed, and a set as a value is one mistake" {
            f.errors("$maybe\nlet n := the(blocks.block_id)\n$done").single() shouldContain
                "`blocks.block_id` alone is allowed"
            f.errors("$maybe\nlet n := count(blocks)\n$done").single() shouldNotContain "alone is allowed"
            f.errors("$maybe\nlet n := blocks\n$done").size shouldBe 1
            f.errors("$blocks\nlet n := blocks\n$done").size shouldBe 1
        }

        "every kind of step that answers a set is meant" {
            for (step in listOf(
                "s := call ask_shop(block_id: request.block)",
                "s := call type_notes(remark: request.note)",
                "s := decide release_stock_block()",
                "s := decide shop_says(block_id: request.block, notes: notes)",
            )) {
                withClue(step) {
                    val text =
                        "notes := call read_notes(block_id: request.block)\n" +
                            "if request.block = 1 { $step }\nlet n := count(s)\n$done"
                    f.errors(text, files = f.shop).single() shouldStartWith "TTRP-WF-029 `s` is a set"
                }
            }
        }

        "a set handed to a recipe has been read" {
            val decide = "d := decide shop_says(block_id: request.block, notes: notes)"
            val read = "notes := call read_notes(block_id: request.block)"
            f.errors("if request.order = 1 { $read }\n$decide\n$done", files = f.shop).single() shouldStartWith
                "TTRP-WF-029 `notes` is a set"
            f.errors("$read\nif request.order = 1 { $decide }\n$done", files = f.shop).shouldBeEmpty()
        }

        "a set that has certainly been read is read anywhere after it" {
            for ((what, text) in mapOf(
                "the same list" to "$blocks\nlet n := count(blocks)",
                "a list inside" to "$blocks\nif request.block = 1 { for each b in blocks { let n := count(blocks) } }",
                "the same branch" to "if request.block = 1 { $blocks\nlet n := count(blocks) }",
                "deeper in the same branch" to
                    "if request.block = 1 { $blocks\nif request.order = 1 { for each b in blocks { let n := 1 } } }",
                "after a branch that may end the run" to
                    "if request.block = 1 { fail \"no\" }\n$blocks\nlet n := count(blocks)",
                "an else if" to
                    "$blocks\nif request.block = 1 { } else if count(blocks) > 1 { let n := exists(blocks) }",
                "one value of a set that may not have been read" to "$maybe\nlet n := blocks.block_id",
            )) {
                withClue(what) { f.errors("$text\n$done").shouldBeEmpty() }
            }
        }

        // ---- names ----

        "a name with two underscores in a row names no step" {
            val said = "TTRP-WF-004 `a__b` cannot name a step, for it holds `__`"
            for (text in listOf(
                "a__b := call read_order_block(block_id: request.block)",
                "a__b := decide release_stock_block(block_id: request.block)",
                "a__b := do format_release()",
                "let a__b := 1",
                "a__b := if request.block = 1 { }",
                "a__b := switch request.block { case 1: { } }",
                "$blocks\na__b := for each b in blocks { }",
                "if request.block = 1 { let a__b := 1 }",
                "$blocks\nfor each b in blocks { let a__b := 1 }",
            )) {
                withClue(text) { f.errors("$text\n$done").single() shouldStartWith said }
            }
            f.errors("let __a := 1\n$done").single() shouldStartWith "TTRP-WF-004"
            f.errors("let a__ := 1\n$done").single() shouldStartWith "TTRP-WF-004"
            f.errors("let a_b_c := 1\n$done").shouldBeEmpty()
            deep("let a__b := 1\n$done").getValue("a").single() shouldStartWith "TTRP-WF-007"
        }

        "a name has at most 64 characters" {
            val longest = "a".repeat(64)
            f.errors("let $longest := 1\n$done").shouldBeEmpty()
            f.errors("let a$longest := 1\n$done").single() shouldStartWith
                "TTRP-WF-004 `a$longest` has 65 characters, and a step's name has at most 64"
            f.errors("$blocks\nfor each b in blocks { let a$longest := 1 }\n$done").single() shouldStartWith
                "TTRP-WF-004"

            fun named(name: String): List<String> {
                val dir = f.project(at("long") to f.text(done).replace("case_under_test", name))
                return f.plan(dir, at("long")).diagnostics.map { "${it.id.id} ${it.message}" }
            }
            named(longest).shouldBeEmpty()
            named("a$longest").single() shouldStartWith
                "TTRP-WF-004 `a$longest` has 65 characters, and a workflow's name has at most 64"
        }

        "a name can be the id of an element in XML" {
            // Every character that a name may hold in a text, asked of the validator an engine reads its files with.
            val validator =
                SchemaFactory
                    .newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
                    .newSchema(
                        StreamSource(
                            StringReader(
                                "<s:schema xmlns:s='http://www.w3.org/2001/XMLSchema'>" +
                                    "<s:element name='e'><s:complexType>" +
                                    "<s:attribute name='id' type='s:ID'/></s:complexType></s:element></s:schema>",
                            ),
                        ),
                    ).newValidator()
            validator.errorHandler =
                object : DefaultHandler() {
                    override fun error(e: SAXParseException) = throw e
                }

            fun isId(name: String) =
                runCatching { validator.validate(StreamSource(StringReader("<e id='$name'/>"))) }.isSuccess
            val letters = ('a'..'z') + ('A'..'Z') + '_' + (Char(0xC0)..Char(0x24F))
            val (first, notFirst) = letters.partition { isId("$it") }
            val (later, notLater) = (letters + ('0'..'9')).partition { isId("a$it") }
            notFirst shouldBe notLater
            listOf('×', '÷', 'ș', 'ŉ').all { it in notLater } shouldBe true

            // All that are, in names of 64 characters, and each that is not by itself, at both places.
            val good = later.chunked(63).mapIndexed { i, c -> "let ${first[i]}${c.joinToString("")} := 1" }
            f.errors(good.joinToString("\n") + "\n$done").shouldBeEmpty()
            val bad = notLater.flatMapIndexed { i, c -> listOf("a$i$c", "${c}b$i") }
            val found = f.errors(bad.joinToString("\n") { "let $it := 1" } + "\n$done")
            found.size shouldBe bad.size
            for ((name, said) in bad.zip(found)) {
                said shouldStartWith "TTRP-WF-004 `$name` cannot name a step, for no id in XML holds"
            }
            f
                .errors(
                    "$blocks\nfor each b in blocks { a×b := if request.block = 1 { } }\n$done",
                ).single() shouldStartWith
                "TTRP-WF-004 `a×b` cannot name a step, for no id in XML holds `×`"
            val dir = f.project(at("signs") to f.text(done).replace("case_under_test", "a÷b"))
            f
                .plan(dir, at("signs"))
                .diagnostics
                .map { it.message }
                .single() shouldStartWith
                "`a÷b` cannot name a workflow, for no id in XML holds `÷`"
        }

        "who runs a workflow with such a name is told which one it is" {
            val inner = "let x := 1\nlet x__gate := 2\n$done"
            val tooLong = "let ${"a".repeat(65)} := 1\n$done"

            fun runs(name: String) =
                "x := do $name(order: request.order, block: request.block, note: request.note)\n$done"

            fun workflow(
                name: String,
                steps: String,
            ) = "workflow $name {\nrequest: ask\nresult: answer\n$steps\n}"

            fun said(
                dir: Path,
                file: String,
            ) = f.plan(dir, at(file)).diagnostics.map { "${it.id.id} ${it.message}" }

            for (wrong in listOf(inner, tooLong, "let a×b := 1\n$done")) {
                withClue(wrong) {
                    // In one document, one and two levels below.
                    val beside =
                        f.project(
                            at("outer") to
                                f.text(
                                    runs("middle"),
                                    more =
                                        workflow("middle", runs("inner")) + "\n" + workflow("inner", wrong),
                                ),
                        )
                    val all = said(beside, "outer")
                    all.count { it.startsWith("TTRP-WF-004") } shouldBe 1
                    all.count { it.startsWith("TTRP-WF-007 the workflow `inner` has an error of its own") } shouldBe 1
                    all.count { it.startsWith("TTRP-WF-007 the workflow `middle` has an error of its own") } shouldBe 1
                    all.size shouldBe 3
                    // Each in its own document.
                    val apart =
                        f.project(
                            at("outer") to f.text(runs("middle")).replace("case_under_test", "outer"),
                            at("middle") to f.text(runs("inner")).replace("case_under_test", "middle"),
                            at("inner") to f.text(wrong).replace("case_under_test", "inner"),
                        )
                    said(apart, "outer").single() shouldStartWith "TTRP-WF-007 the workflow `middle` has an error"
                    said(apart, "middle").single() shouldStartWith "TTRP-WF-007 the workflow `inner` has an error"
                    said(apart, "inner").single() shouldStartWith "TTRP-WF-004"
                }
            }
            val name = "a".repeat(65)
            val long =
                f.project(
                    at("outer") to f.text(runs(name)),
                    at("inner") to f.text(done).replace("case_under_test", name),
                )
            said(long, "outer").single() shouldStartWith "TTRP-WF-007 the workflow `$name` has an error of its own"
        }

        // ---- the constants of a switch ----

        "a case is written once, however its value is spelled" {
            fun cases(
                on: String,
                first: String,
                second: String,
            ) = f.errors("switch $on { case $first: { } case $second: { } }\n$done")
            for ((on, first, second) in listOf(
                Triple("request.block", "1", "1.0"),
                Triple("request.block", "1.0", "1.00"),
                Triple("request.block", "-1", "-1.0"),
                Triple("request.block", "0", "-0"),
                Triple("request.note", "\"a\"", "\"a\""),
                Triple("request.block = 1", "true", "true"),
            )) {
                withClue("$first and $second") {
                    cases(on, first, second).single() shouldContain "is written twice"
                }
            }
            cases("request.block", "1", "1.5").shouldBeEmpty()
            cases("request.note", "\"1\"", "\"1.0\"").shouldBeEmpty()
            cases("request.note", "\"a\"", "\"A\"").shouldBeEmpty()
        }

        // ---- what may be missing ----

        /** The warnings of [steps]; it has no error. */
        fun warned(
            steps: String,
            files: List<Pair<String, String>> = emptyList(),
        ): List<String> {
            f.errors("$steps\n$done", files = files).shouldBeEmpty()
            return f.findings("$steps\n$done", files = files)
        }

        /** A workflow `flagged` that requires a boolean and answers with columns that may be missing. */
        val flagged =
            at("flagged") to
                """
                uses world "hartland.worlds.hero"
                import hartland.*
                import hartland.automation.*
                def schema flag { flag: bool }
                workflow flagged {
                    request: flag
                    result: release_outcome
                    let route := "keep"
                    return { route: route }
                }
                """.trimIndent()

        val read = "block := call read_order_block(block_id: request.block)"
        val note = "w := call note_order(remark:"

        "a value that may be missing, given where one is required, is a warning" {
            for ((ref, text) in listOf(
                "s.remark_type" to
                    "if request.block = 1 { s := call type_parts(remark: request.note) }\n$note s.remark_type)",
                "block.remark" to "$read\n$note block.remark)",
                "block.block_type" to "$read\n$note block.block_type)",
                "r.refusedBy" to "r := call release_order_block(block_id: request.block)\n$note r.refusedBy)",
                "d.because" to "d := decide release_stock_block(block_id: request.block)\n$note d.because)",
                "r" to "$read\nlet r := block.remark\n$note r)",
                "r" to "$read\nlet r := upper(concat(\"a\", block.remark))\n$note r)",
                "r" to "if request.block = 1 { let r := \"a\" }\n$note r)",
                "r" to "let r := case when request.block = 1 then \"a\" end\n$note r)",
                "q" to "$read\nlet r := block.remark\nlet q := r\n$note q)",
                "block.remark" to "$read\nif block.block_type is not null { $note block.remark) }",
                "block.remark" to "$read\nif block.remark is not null { }\n$note block.remark)",
                "block.remark" to "$read\nif block.remark is not null { $done }\n$note block.remark)",
                "block.remark" to "$read\nif block.remark = \"a\" { } else { $note block.remark) }",
                "block.remark" to "$read\nif block.remark in (\"a\", \"b\") { } else { $note block.remark) }",
                "b.remark" to "$read\nfor each b in block { $note b.remark) }",
                "r" to "$read\nlet r := case when block.remark is not null then \"a\" else block.remark end\n$note r)",
                "r" to "$read\nlet r := case when block.remark = \"a\" then \"a\" else block.remark end\n$note r)",
                "block.remark" to "$read\nif block.remark is not null or request.block = 1 { $note block.remark) }",
                "block.remark" to "$read\nswitch block.remark { case \"a\": { } else: { $note block.remark) } }",
                "block.remark" to "$read\nswitch block.block_type { case \"a\": { $note block.remark) } }",
                "block.remark" to "$read\nswitch block.remark { case \"a\": { } }\n$note block.remark)",
                "block.remark" to
                    "$read\nswitch block.remark { case \"a\": { } else: { let n := 1 } }\n$note block.remark)",
                "block.remark" to
                    "$read\nswitch coalesce(block.remark, \"a\") { case \"a\": { $note block.remark) } }",
            )) {
                withClue(text) {
                    warned(text).single() shouldStartWith
                        "TTRP-WF-030 `$ref` may be missing, and `note_order` requires `remark`"
                }
            }
        }

        "it is said for what a workflow answers and is asked, and for the caller's own words" {
            val route = "let yes := request.block = 1\nx := do flagged(flag: yes)\n$note x.route)"
            warned(route, listOf(flagged)).single() shouldStartWith "TTRP-WF-030 `x.route` may be missing"
            val some = "$blocks\nlet some := exists(blocks, block_type = \"stock\")\nx := do flagged(flag: some)"
            warned(some, listOf(flagged)).single() shouldStartWith
                "TTRP-WF-030 `some` may be missing, and the workflow `flagged` requires `flag`"
            warned("$blocks\nlet some := exists(blocks)\nx := do flagged(flag: some)", listOf(flagged)).shouldBeEmpty()

            fun asked(steps: String) =
                f
                    .text("$steps\nlet o := \"done\"\nreturn { outcome: o }")
                    .replace("request: ask", "request: release_outcome")
                    .let { f.plan(f.project(f.CASE to it), f.CASE).diagnostics.map { d -> "${d.id.id} ${d.message}" } }
            asked("$note request.reason)").single() shouldStartWith "TTRP-WF-030 `request.reason` may be missing"
            asked("if request.reason is not null { $note request.reason) }").shouldBeEmpty()
        }

        "it is said for a recipe's key and for a workflow that is run" {
            val key = "$blocks\nd := decide release_stock_block(block_id: blocks.block_id)"
            warned(key).single() shouldStartWith
                "TTRP-WF-030 `blocks.block_id` may be missing, and the recipe `release_stock_block` requires `block_id`"
            val run = "$blocks\nx := do release_order(order: blocks.block_id)"
            warned(run).single() shouldStartWith
                "TTRP-WF-030 `blocks.block_id` may be missing, and the workflow `release_order` requires `order`"
        }

        "a value that is there, or that nobody requires, is none" {
            for (text in listOf(
                "$note request.note)",
                "$blocks\nfor each b in blocks { $note b.block_type) }",
                "$read\nlet r := coalesce(block.remark, \"none\")\n$note r)",
                "$read\nlet r := case when block.remark is null then \"a\" else \"b\" end\n$note r)",
                "$blocks\nlet n := count(blocks)\nx := do release_order(order: n)",
                "r := call release_order_block(block_id: request.block)\n$note r.effect)",
                "$read\nx := do format_release(route: block.remark)",
                "$read\nif block.remark is not null { $note block.remark) }",
                "$read\nif request.block = 1 and block.remark is not null { if request.order = 1 { $note block.remark) } }",
                "$read\nif block.remark is null { } else { $note block.remark) }",
                "$read\nif block.remark is null { fail \"no remark\" }\n$note block.remark)",
                "$read\nif block.remark is not null { } else { fail \"no remark\" }\n$note block.remark)",
                "$read\nif block.remark = \"a\" { $note block.remark) }",
                "$read\nif block.remark in (\"a\", \"b\") { $note block.remark) }",
                "$read\nswitch block.remark { case \"a\": { $note block.remark) } }",
                "$read\nswitch block.remark { case \"a\": { } case \"b\": { if request.block = 1 { $note block.remark) } } }",
                "$read\nswitch block.remark { case \"a\": { } else: { fail \"no\" } }\n$note block.remark)",
                "$read\nif not (block.remark is null) { $note block.remark) }",
                "$read\nlet r := case when block.remark is not null then block.remark else \"a\" end\n$note r)",
                "$read\nlet r := case when block.remark is null then \"a\" else block.remark end\n$note r)",
                "$read\nif block.remark is null or request.block = 1 { $done }\nif request.order = 1 { $note block.remark) }",
            )) {
                withClue(text) { warned(text).shouldBeEmpty() }
            }
        }

        // ---- what a write answers ----

        /** What the checks say of a workflow with [steps] whose one result, `outcome`, is [type]. */
        fun answering(
            type: String,
            steps: String,
        ): List<String> {
            val text = f.text(steps).replace("schema answer { outcome: text }", "schema answer { outcome: $type }")
            return f
                .plan(f.project(f.CASE to text), f.CASE)
                .diagnostics
                .map { "${it.id.id} ${it.message}" }
        }

        val write = "w := call release_order_block(block_id: request.block)"

        "a result that requires what a write answers is a warning, for the write may not have been done" {
            for ((ref, type, text) in listOf(
                Triple("w.result_code", "int", "$write\nreturn { outcome: w.result_code }"),
                Triple("w.reason", "text", "$write\nreturn { outcome: w.reason }"),
                Triple("w.refusedBy", "text", "$write\nreturn { outcome: w.refusedBy }"),
                Triple("c", "int", "$write\nlet c := w.result_code\nreturn { outcome: c }"),
                Triple("e", "int", "$write\nlet c := w.result_code + 1\nlet e := c * 2\nreturn { outcome: e }"),
                Triple("w.result_code", "int", "if request.block = 1 { $write }\nreturn { outcome: w.result_code }"),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nif w.effect = \"refused\" { return { outcome: w.result_code } } else { fail \"no\" }",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nif w.effect <> \"done_confirmed\" { return { outcome: w.result_code } } " +
                        "else { fail \"no\" }",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nif w.effect = \"done_confirmed\" or request.block = 1 { return { " +
                        "outcome: w.result_code } }\n" +
                        "fail \"no\"",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nif w.effect = \"done_confirmed\" { }\nreturn { outcome: w.result_code }",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nswitch w.effect { case \"refused\": { return { outcome: w.result_code } } }\nfail \"no\"",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nif w.effect = \"done_confirmed\" { fail \"done\" } else { return { " +
                        "outcome: w.result_code } }",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nv := call release_order_block(block_id: request.block)\n" +
                        "if v.effect = \"done_confirmed\" { return { outcome: w.result_code } }\nfail \"no\"",
                ),
                Triple(
                    "w.result_code",
                    "int",
                    "$write\nif w.reason = \"done_confirmed\" { return { outcome: w.result_code } }\nfail \"no\"",
                ),
                // Either of the two may be the one that is missing.
                Triple(
                    "c",
                    "text",
                    "$read\n$write\nlet c := coalesce(block.remark, w.reason)\nreturn { outcome: c }",
                ),
                // Who refused and why is never there after a write that was done.
                Triple(
                    "w.reason",
                    "text",
                    "$write\nif w.effect = \"done_confirmed\" { return { outcome: w.reason } }\nfail \"no\"",
                ),
            )) {
                withClue(text) {
                    answering(type, text) shouldBe
                        listOf("TTRP-WF-030 `$ref` may be missing, and the result `answer` requires `outcome`")
                }
            }
        }

        "a result that takes a write's answer with care, or something else that may be missing, is none" {
            for ((type, text) in listOf(
                "int" to "$write\nlet c := coalesce(w.result_code, 9)\nreturn { outcome: c }",
                "text" to "$write\nreturn { outcome: w.effect }",
                "text" to "if request.block = 1 { $write }\nreturn { outcome: w.effect }",
                "int" to "$write\nif w.result_code is null { fail \"no\" }\nreturn { outcome: w.result_code }",
                "int" to "$write\nif w.effect = \"done_confirmed\" { return { outcome: w.result_code } }\nfail \"no\"",
                "int" to
                    "$write\nif request.block = 1 and \"done_confirmed\" = w.effect { return { " +
                    "outcome: w.result_code } }\n" +
                    "fail \"no\"",
                "int" to
                    "$write\nif w.effect = \"done_confirmed\" { let n := 1 } else { fail \"no\" }\n" +
                    "return { outcome: w.result_code }",
                "int" to
                    "$write\nswitch w.effect { case \"done_confirmed\": { return { outcome: " +
                    "w.result_code } } }\nfail \"no\"",
                "text" to "$read\nreturn { outcome: block.remark }",
                "text" to "if request.block = 1 { let r := \"a\" }\nreturn { outcome: r }",
            )) {
                withClue(text) { answering(type, text).shouldBeEmpty() }
            }
        }

        "a column that the response itself says is optional may be missing after a write that was done" {
            val operations = "hartland/automation/operations.ttrm"
            val code = "def column result_code { type: int }"
            val written =
                java.nio.file.Files
                    .readString(f.hero.resolve(operations))
                    .replace(code, "$code, def column hint { type: text, optional: true }")
            for ((type, column, says) in listOf(
                Triple(
                    "text",
                    "hint",
                    listOf("TTRP-WF-030 `w.hint` may be missing, and the result `answer` requires `outcome`"),
                ),
                Triple("int", "result_code", emptyList()),
            )) {
                val steps = "$write\nif w.effect = \"done_confirmed\" { return { outcome: w.$column } }\nfail \"no\""
                val text = f.text(steps).replace("schema answer { outcome: text }", "schema answer { outcome: $type }")
                val dir = f.project(operations to written, f.CASE to text)
                java.nio.file.Files
                    .delete(dir.resolve("hartland/automation/operations.yaml"))
                withClue(column) {
                    f.plan(dir, f.CASE).diagnostics.map { "${it.id.id} ${it.message}" } shouldBe says
                }
            }
        }

        "what a write answers is also missing where another step requires it" {
            val next = "x := do release_order(order: w.result_code)"
            warned("$write\n$next").single() shouldStartWith
                "TTRP-WF-030 `w.result_code` may be missing, and the workflow `release_order` requires `order`"
            warned("$write\nif w.effect = \"done_confirmed\" { $next }").shouldBeEmpty()
        }

        "a deployment as the caller or on behalf of the user warns of an agent its workflow asks" {
            val world = "hartland/worlds/hero.ttrm"

            fun deployed(
                runAs: String,
                steps: String,
                more: String = "",
            ): List<String> {
                val hero =
                    java.nio.file.Files
                        .readString(f.hero.resolve(world))
                        .replace(
                            "    def deployment release_blocked_order {",
                            "    def deployment asked { workflow: case_under_test, run_as: $runAs }\n" +
                                "    def deployment release_blocked_order {",
                        )
                val dir = f.project(world to hero, f.CASE to f.text(steps, more = more))
                java.nio.file.Files
                    .delete(dir.resolve("hartland/worlds/hero.yaml"))
                val p = f.plan(dir, f.CASE)
                p.ok shouldBe true
                return p.diagnostics.map { "${it.id.id} ${it.severity} ${it.location.line} ${it.message}" }
            }
            val ask = "words := call ask_words(block_id: request.block)\n$done"
            deployed("caller", ask) shouldBe
                listOf(
                    "TTRP-WF-031 WARNING 8 the deployment `asked` runs `case_under_test` as the " +
                        "caller, and the service " +
                        "asks no agent then: the step `words` cannot run",
                )
            deployed("on_behalf_of", ask).single() shouldContain "runs `case_under_test` on behalf of the user, and"
            deployed("author", ask).shouldBeEmpty()
            deployed("identity.automation_decider", ask).shouldBeEmpty()
            deployed("caller", done).shouldBeEmpty()
            val inner =
                """
                workflow inner_one {
                    request: ask
                    result: answer
                    if request.block = 1 { notes := call ask_shop(block_id: request.block) }
                    $done
                }
                """
            deployed(
                "caller",
                "x := do inner_one(order: request.order, block: request.block, note: request.note)\n$done",
                inner,
            ).single() shouldEndWith "the step `notes` of the workflow `inner_one` cannot run"
        }
    })
