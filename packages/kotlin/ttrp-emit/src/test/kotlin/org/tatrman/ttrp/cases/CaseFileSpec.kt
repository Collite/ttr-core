// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cases

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf

/** A golden case in a file: what is written there is what is read, whichever of the two forms it has. */
class CaseFileSpec :
    StringSpec({
        fun runs(text: String): List<RunCase> = CaseFile.parse(text).shouldBeInstanceOf<CaseFile.Runs>().cases

        fun one(response: String): Map<String, CaseValue> {
            val case =
                runs(
                    """
                    |piece: { kind: workflow, name: release }
                    |cases:
                    |  - name: one
                    |    request: {}
                    |    asOf: 2026-12-30T08:00:00Z
                    |    responses: { block: { rows: [ $response ] } }
                    |    result: { status: done }
                    """.trimMargin(),
                ).single()
            val block = case.responses.fields.getValue("block") as CaseValue.Fields
            return ((block.fields.getValue("rows") as CaseValue.Items).items.single() as CaseValue.Fields).fields
        }

        fun CaseValue.said() = (this as? CaseValue.Text)?.text

        fun refused(text: String): CaseFileException = shouldThrow<CaseFileException> { CaseFile.parse(text) }

        "JSON and YAML are one text" {
            val json =
                """{"name":"one","request":{"key":{"block":7},"dryRun":true},"asOf":"2026-12-30T08:00:00Z",""" +
                    """"responses":{"block":{"rows":[{"type":"a \"stock\" ž","amount":40.10,"note":null}]}},""" +
                    """"result":{"status":"done","effects":[]}}"""
            val yaml =
                """
                |  - name: one
                |    request: { key: { block: 7 }, dryRun: true }
                |    asOf: "2026-12-30T08:00:00Z"
                |    responses:
                |      block:
                |        rows:
                |          - type: 'a "stock" ž'
                |            amount: 40.10
                |            note: null
                |    result: { status: done, effects: [] }
                """.trimMargin()
            val head = "piece: { kind: recipe, name: release }\ncases:\n"
            val (a, b) = listOf(runs("$head  - $json\n"), runs("$head$yaml\n")).map { it.single() }
            listOf(Said(a), Said(b)).distinct().size shouldBe 1
            Said(a).responses shouldBe "{block={rows=[{type=a \"stock\" ž, amount=40.10, note=null}]}}"
        }

        "a decimal stays the text it was" {
            val numbers = one("{ a: 40.10, b: 1e3, c: 12345678901234567890.123456789, d: -0.0 }")
            numbers.mapValues { it.value.said() } shouldBe
                mapOf("a" to "40.10", "b" to "1e3", "c" to "12345678901234567890.123456789", "d" to "-0.0")
        }

        "a date without quotes is no time" {
            one("{ a: 2026-12-30, b: 2026-12-30T08:00:00+01:00 }").mapValues { it.value.said() } shouldBe
                mapOf("a" to "2026-12-30", "b" to "2026-12-30T08:00:00+01:00")
        }

        "a country and a flag are no truth values" {
            one("{ a: no, b: on, c: Y, d: off, e: true }").mapValues { it.value.said() } shouldBe
                mapOf("a" to "no", "b" to "on", "c" to "Y", "d" to "off", "e" to "true")
        }

        "a number that begins with zero stays a text, and so do other ways to write one" {
            one("{ a: 007, b: 0x1F, c: 1_000, d: 12:30:45, e: .inf, f: +5 }").mapValues { it.value.said() } shouldBe
                mapOf("a" to "007", "b" to "0x1F", "c" to "1_000", "d" to "12:30:45", "e" to ".inf", "f" to "+5")
        }

        "whether a value stood in quotes is kept, for a text may look like a number or like nothing" {
            val row = one("""{ a: 7, b: "7", c: null, d: "null", e: "", f: ~ }""")
            row.filterValues { it is CaseValue.Null }.keys shouldBe setOf("c", "f")
            row.filterValues { it is CaseValue.Text && it.quoted }.keys shouldBe setOf("b", "d", "e")
        }

        "a value that is left empty is null, and two quotes are the empty text" {
            one("{ a: , b: ~, c: null, d: '' }").mapValues { it.value is CaseValue.Null } shouldBe
                mapOf("a" to true, "b" to true, "c" to true, "d" to false)
        }

        "no character of a text changes, also one that YAML 1.1 takes for the end of a line" {
            val odd = "a\u0085b\u2028c\u2029d\u00a0e\ud83d\ude9a"
            one("""{ "a": "$odd", "b": "x\u007fy\n\tz\/" }""").mapValues { it.value.said() } shouldBe
                mapOf("a" to odd, "b" to "x\u007fy\n\tz/")
        }

        "a character that no text file may hold is refused by its line, with the way to write it" {
            val e =
                refused(
                    "piece: { kind: workflow, name: release }\ncases:\n  - name: \"a\u0081b\"\n",
                )
            e.line shouldBe 3
            e.detail shouldContain "write it as `\\u0081` in double quotes"
        }

        "a file of rule sets, and any other YAML, is no case file" {
            CaseFile.parse("rules: block_state\ncases: []\n").shouldBeNull()
            CaseFile.parse("world: us\n").shouldBeNull()
            CaseFile.isCase("rules: a\ncases:\n  - name: b\n    inputs: { piece: 1 }\n") shouldBe false
            CaseFile.isCase("# what it is for\npiece:\n  kind: workflow\n") shouldBe true
            CaseFile.isCase("""{"piece": {"kind": "workflow", "name": "a"}, "cases": []}""") shouldBe true
            CaseFile.isCase("cases: []\npiece: { kind: recipe, name: a }\n") shouldBe true
        }

        "a file that is no case file but tries to be one is refused by its line" {
            val head = "piece: { kind: workflow, name: release }\n"
            val whole = "name: one, request: {}, asOf: 2026-12-30T08:00:00Z, responses: {}, result: { status: done }"
            for ((text, line, why) in listOf(
                Triple("$head\n", 1, "no `cases:`"),
                Triple("${head}cases: []\n", 2, "no case"),
                Triple("${head}cases: {}\n", 2, "`cases:` is a list"),
                Triple("${head}case: []\n", 2, "`case:`"),
                Triple("piece: release\ncases: []\n", 1, "`piece:`"),
                Triple("piece: { kind: rule_set, name: a }\ncases: []\n", 1, "`rules:`"),
                Triple("piece: { kind: program, name: a }\ncases: []\n", 1, "`program`"),
                Triple("${head}cases:\n  - { ${whole.replace("name: one, ", "")} }\n", 3, "`name:`"),
                Triple("${head}cases:\n  - { ${whole.replace(", result: { status: done }", "")} }\n", 3, "`result:`"),
                Triple("${head}cases:\n  - { ${whole.replace("T08:00:00Z", "")} }\n", 3, "`asOf:`"),
                Triple("${head}cases:\n  - { $whole, respones: {} }\n", 3, "`respones:`"),
                Triple("${head}cases:\n  - { ${whole.replace("status: done", "")} }\n", 3, "`status:`"),
                Triple("${head}cases:\n  - { ${whole.replace("status: done", "status: ok")} }\n", 3, "`done`"),
                Triple("${head}cases:\n  - { ${whole.replace("done }", "done, decisons: [] }")} }\n", 3, "`decisons:`"),
                Triple("${head}cases:\n  - { $whole }\n  - { $whole }\n", 4, "two cases are named `one`"),
                Triple("${head}cases:\n  - { $whole, name: two }\n", 3, "`name:` is written twice"),
                Triple("${head}cases:\n  - &a { $whole }\n", 3, "anchor"),
                Triple("${head}cases:\n  - { $whole, written: !!set {} }\n", 3, "tag"),
                Triple("${head}cases:\n  - { $whole }\n---\na: 1\n", 4, "document"),
                Triple("${head}cases:\n  - { ${whole.replace("request: {}", "request: { a: [ }")} }\n", 3, ""),
                Triple("${head}cases: ${"[".repeat(5_000)}\n", 2, "deep"),
            )) {
                withClue(text.take(300)) {
                    val e = refused(text)
                    e.line shouldBe line
                    e.detail shouldContain why
                }
            }
        }

        "a case that a run gave may name its piece again, but not another one" {
            fun text(piece: String) =
                """
                |piece: { kind: workflow, name: release }
                |cases:
                |  - name: one
                |    piece: $piece
                |    request: {}
                |    asOf: "2026-12-30T08:00:00Z"
                |    responses: {}
                |    result: { status: done }
                """.trimMargin()
            runs(text("""{"kind": "workflow", "name": "release", "fingerprint": "sha256:ab"}""")).single().let {
                it.fingerprint?.text shouldBe "sha256:ab"
                it.line shouldBe 3
            }
            refused(text("{ kind: workflow, name: other }")).line shouldBe 4
            refused(text("{ kind: recipe, name: release }")).detail shouldContain "recipe `release`"
        }

        "a person says which outcomes they wrote" {
            val text =
                "piece: { kind: workflow, name: release }\ncases:\n  - { name: one, request: {}, " +
                    "asOf: 2026-12-30T08:00:00Z, responses: {}, result: { status: done }, " +
                    "written: [ release, 'a[0]/b' ] }\n"
            runs(text).single().written.map { it.text } shouldContainExactly listOf("release", "a[0]/b")
        }

        "a case over 1 MiB is refused, and the file may have more than one that is smaller" {
            fun case(
                name: String,
                bytes: Int,
            ) = "  - {name: $name, request: {}, asOf: 2026-12-30T08:00:00Z, " +
                "responses: {a: \"${"ž".repeat(bytes / 2)}\"}," +
                " result: { status: done }}\n"
            val head = "piece: { kind: workflow, name: release }\ncases:\n"
            runs(head + case("a", 1_000_000) + case("b", 1_000_000)).size shouldBe 2
            val e = refused(head + case("a", 10) + case("b", 1_100_000))
            e.line shouldBe 4
            e.detail shouldContain "1048576"
        }

        "the questions of an LLM call: a text, the other parameters and the answer that is expected" {
            val set =
                CaseFile
                    .parse(
                        """
                        |piece: { kind: llm_call, name: remark_type }
                        |cases:
                        |  - name: asks to wait
                        |    text: "please wait"
                        |    parameters: { language: no }
                        |    result: { rows: [ { remark_type: hold } ] }
                        |  - name: nothing
                        |    text: thanks
                        |    result: { rows: [] }
                        """.trimMargin(),
                    ).shouldBeInstanceOf<CaseFile.GoldenSet>()
            set.cases.map { it.name } shouldContainExactly listOf("asks to wait", "nothing")
            set.cases.first().let {
                it.text.text shouldBe "please wait"
                it.parameters.mapValues { p -> p.value.said() } shouldBe mapOf("language" to "no")
                it.rows
                    .single()
                    .fields
                    .getValue("remark_type")
                    .said() shouldBe "hold"
            }
            set.cases
                .last()
                .rows.size shouldBe 0
            refused(
                "piece: { kind: llm_call, name: a }\ncases:\n  - { name: b, text: c, result: { remark_type: hold } }\n",
            ).detail shouldContain "`rows:`"
        }
    })

/** What two texts of one case are compared by: everything but the lines and the quotes. */
private data class Said(
    val name: String,
    val request: String,
    val asOf: String,
    val responses: String,
    val result: String,
) {
    constructor(c: RunCase) : this(c.name, said(c.request), "${c.asOf}", said(c.responses), said(c.result))
}

private fun said(v: CaseValue): String =
    when (v) {
        is CaseValue.Text -> v.text
        is CaseValue.Null -> "null"
        is CaseValue.Items -> v.items.joinToString(", ", "[", "]") { said(it) }
        is CaseValue.Fields -> v.fields.entries.joinToString(", ", "{", "}") { (k, f) -> "$k=${said(f)}" }
    }
