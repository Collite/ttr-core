// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.security.MessageDigest

/** The golden cases of recipes, workflows and LLM calls: what a build takes into a bundle, and what it refuses. */
class PieceCasesSpec :
    StringSpec({
        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        fun ModelProject.manifest(piece: String): JsonObject =
            Json.parseToJsonElement(Files.readString(bundles.resolve("$piece.bundle/manifest.json"))).jsonObject

        fun JsonObject.tests() = getValue("tests").jsonArray.map { it.jsonPrimitive.content }

        fun JsonObject.sums(): Map<String, String> =
            getValue("files").jsonArray.map { it.jsonObject }.associate {
                it.getValue("path").jsonPrimitive.content to it.getValue("sha256").jsonPrimitive.content
            }

        fun sum(text: String) =
            MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray())
                .joinToString("", "sha256:") { "%02x".format(it) }

        /** The name and the columns of each read of a recipe. */
        fun ModelProject.reads(recipe: String): Map<String, List<String>> =
            manifest(recipe)
                .getValue("recipe")
                .jsonObject
                .getValue("parts")
                .jsonArray
                .map { it.jsonObject }
                .associate { p ->
                    p.getValue("name").jsonPrimitive.content to
                        p.getValue("columns").jsonArray.map {
                            it.jsonObject
                                .getValue("name")
                                .jsonPrimitive.content
                        }
                }

        "a case stands in its piece's bundle as it was written, under a checksum, and no fingerprint moves" {
            ModelProject.with {
                build().ends(0)
                val before = listOf(WORKFLOW, "still_blocked", COMMENT, "release_order").associateWith { manifest(it) }
                val read = reads("still_blocked").keys.single()
                val texts =
                    mapOf(
                        "$WORKFLOWS/released.yaml" to blocked(),
                        "$RECIPES/state.yml" to state(read),
                        "$CALLS/remarks.yaml" to REMARKS,
                    )
                texts.forEach { (file, text) -> write(file, text) }
                build().ends(0)
                manifest(WORKFLOW).tests() shouldContainExactly listOf("tests/released.yaml")
                manifest("still_blocked").tests() shouldContainExactly listOf("tests/state.yml")
                // The recipe asks the LLM; the workflow that uses the recipe has the recipe's bundle for it.
                manifest(COMMENT).tests() shouldContainExactly listOf("tests/remarks.yaml")
                manifest("release_order").tests() shouldBe emptyList()
                for ((piece, file) in listOf(
                    WORKFLOW to "$WORKFLOWS/released.yaml",
                    "still_blocked" to "$RECIPES/state.yml",
                    COMMENT to "$CALLS/remarks.yaml",
                )) {
                    val name = "tests/${file.substringAfterLast('/')}"
                    Files.readString(bundles.resolve("$piece.bundle/$name")) shouldBe texts.getValue(file)
                    manifest(piece).sums()[name] shouldBe sum(texts.getValue(file))
                }
                for ((piece, old) in before) {
                    fun JsonObject.whatIsApproved(): Map<String, JsonElement?> =
                        listOf("fingerprints", "uses", "workflow", "islands").associateWith { this[it] }
                    withClue(piece) { manifest(piece).whatIsApproved() shouldBe old.whatIsApproved() }
                }
            }
        }

        "the cases of one piece do not travel with another one of its folder" {
            ModelProject.with {
                build().ends(0)
                write("$WORKFLOWS/released.yaml", blocked())
                write("$RECIPES/state.yaml", state(reads("still_blocked").keys.single()))
                build().ends(0)
                manifest("format_release").tests() shouldBe emptyList()
                manifest("release_payment_block").tests() shouldBe emptyList()
            }
        }

        "a case that a run gave as JSON is taken unchanged, in a loop and in a workflow that another one runs" {
            ModelProject.with {
                write(
                    "$WORKFLOWS/order.yaml",
                    "piece: {kind: workflow, name: release_order}\ncases:\n  - " +
                        """{"name":"one block",""" +
                        """"piece":{"kind":"workflow","name":"release_order","fingerprint":"sha256:0"},""" +
                        """"request":{"requestId":"one","workflow":"release_order","key":{"order":3},""" +
                        """"dryRun":true},""" +
                        """"asOf":"2026-12-30T08:00:00.123456Z","responses":{""" +
                        """"blocks":{"rows":[{"block_id":1,"block_type":"stock"}]},""" +
                        """"per_block[0]/released/block":{"rows":[{"block_type":"other","remark":null}]},""" +
                        """"left":{"rows":[],"afterSkippedWrite":true}},""" +
                        """"result":{"status":"partial","returned":null,"decisions":[],"refused":[],"effects":[],""" +
                        """"failure":null,"rounds":[{"step":"per_block","round":0,"item":{"block_id":1},""" +
                        """"outcome":"failed","failedAt":"per_block[0]/released/ttr_fail_1"}]}}""" + "\n",
                )
                val r = build()
                r.ends(0)
                r.output shouldContain "TTRP-CASE-007"
                r.output shouldContain "sha256:0"
                manifest("release_order").tests() shouldContainExactly listOf("tests/order.yaml")
            }
        }

        "a case that the service wrote is taken unchanged, with a name in front of it" {
            ModelProject.with {
                write("hartland/automation/change_each.ttrm", served("change_each.ttrm"))
                write("hartland/workflows/change_each.ttrp", served("change_each.ttrp"))
                val state = servedCases("recipe", "still_blocked", "by_key", "all")
                val changes = servedCases("workflow", "change_each", "in_a_loop")
                write("$RECIPES/state.yaml", state)
                write("$WORKFLOWS/changes.yaml", changes)
                val r = build()
                r.ends(0)
                // The service's bundles are of an earlier compiler, so a fingerprint may differ.
                // The names of the reads do not.
                r.output shouldNotContain "has no read"
                for ((piece, file, text) in listOf(
                    Triple("still_blocked", "tests/state.yaml", state),
                    Triple("change_each", "tests/changes.yaml", changes),
                )) {
                    manifest(piece).tests() shouldContainExactly listOf(file)
                    manifest(piece).sums()[file] shouldBe sum(text)
                    Files.readString(bundles.resolve("$piece.bundle/$file")) shouldBe text
                }
                // Each of them was looked through: a slip in it is found.
                for ((file, text, before, after, id) in listOf(
                    listOf("$RECIPES/state.yaml", state, "order_number", "order_nr", "005"),
                    listOf("$WORKFLOWS/changes.yaml", changes, "for_each_1[1]/typed", "for_each_1[1]/type", "003"),
                )) {
                    write(file, text.replace("\"$before\":", "\"$after\":").also { it shouldNotBeSame text })
                    val wrong = build()
                    withClue("$after\n${wrong.output}") {
                        wrong.statusCode shouldBe 1
                        wrong.output shouldContain "TTRP-CASE-$id"
                        wrong.output shouldContain "`$after`"
                    }
                    write(file, text)
                }
            }
        }

        "what a case cannot be, by its file and its line" {
            fun CharSequence.line(part: String) = lineSequence().indexOfFirst { part in it } + 1
            ModelProject.with {
                build().ends(0)
                val reads = reads("release_payment_block")
                val read = reads.entries.first { "block_id" in it.value && "state" in it.value }.key
                val payment = """payment: { reads: { $read: [ { block_id: 7, state: active } ] } }"""
                write("$WORKFLOWS/released.yaml", blocked(payment))
                build().ends(0)
                for ((before, after, id, why) in listOf(
                    // A step that the piece does not have, at each place that names one.
                    listOf("block: { rows", "blokc: { rows", "003", "no step `blokc`"),
                    listOf("block: { rows", "block[0]: { rows", "003", "no step `block[0]`"),
                    listOf("block: { rows", "block/type: { rows", "003", "no step `block/type`"),
                    listOf("block: { rows", "answer: { rows", "003", "`answer`"),
                    listOf("block: { rows", "by_type: { rows", "003", "`by_type`"),
                    listOf("{ step: release,", "{ step: released,", "003", "no step `released`"),
                    listOf("written: [ release ]", "written: [ released ]", "003", "no step `released`"),
                    listOf("written: [ release ]", "written: [ block ]", "003", "`block`"),
                    // How a write ended.
                    listOf(RETURNED, "outcome: null", "004", "nobody has said how"),
                    listOf(RETURNED, "outcome: Done", "004", "`Done`"),
                    listOf(RETURNED, "outcome: returned, code: 0", "004", "`returned`"),
                    listOf(RETURNED, "outcome: Returned, outs: {}", "004", "`code:`"),
                    listOf(RETURNED, "outcome: Returned, code: 0", "004", "`outs:`"),
                    listOf(RETURNED, "outcome: Returned, code: ok, outs: {}", "004", "`code:`"),
                    listOf(RETURNED, "outcome: NoAnswer, code: 0, reason: lost", "004", "`code:`"),
                    listOf(RETURNED, "outcome: Refused, reason: no", "004", "`by:`"),
                    listOf(RETURNED, "outcome: NotSent, reason: no, again: maybe", "004", "`again:`"),
                    listOf(RETURNED, "outcome: TargetError, code: SP001", "004", "`message:`"),
                    listOf(RETURNED, "rows: []", "004", "`release`"),
                    // What was asked, and what is expected.
                    listOf(ASKS, "request: { workflow: release_order", "002", "`release_order`"),
                    listOf(ASKS, "request: { recipe: $WORKFLOW", "002", "the recipe `"),
                    listOf("effects: [ { step: release,", "effects: [ { stp: release,", "001", "`step:`"),
                    listOf("status: done\n", "status: done\n      failure: { why: no }\n", "001", "`why:`"),
                    listOf("status: done\n", "status: done\n      rounds: {}\n", "001", "`rounds:`"),
                    // What a step was answered.
                    listOf("remark: null", "remarks: null", "005", "`remarks`"),
                    listOf("block_id: 7, state: active", "block_id: 7, status: active", "005", "`status`"),
                    listOf("payment: { reads:", "payment: { read:", "001", "`read:`"),
                    listOf("block: { rows:", "block: { row:", "001", "`row:`"),
                    listOf("rows: [ { block_type: payment, remark: null } ]", "rows: payment", "001", "list"),
                    listOf(READS, "$READS\n      nothing: ", "003", "`nothing`"),
                )) {
                    val text = blocked(payment)
                    withClue("$before -> $after") { text.split(before).size shouldBe 2 }
                    val wrong = text.replace(before, after)
                    write("$WORKFLOWS/released.yaml", wrong)
                    val r = build()
                    withClue("$before -> $after\n${r.output}") {
                        r.statusCode shouldBe 1
                        r.output shouldContain "released.yaml:${wrong.line(after.substringAfter('\n').trim())}:"
                        r.output shouldContain "TTRP-CASE-$id"
                        r.output shouldContain why
                    }
                    // The document alone says the same, also when nothing is to be written.
                    val alone = "$root/hartland/workflows/$WORKFLOW.ttrp"
                    for (args in listOf(
                        listOf("build", alone, "--out", "$bundles"),
                        listOf("build", alone, "--check"),
                        listOf("check", alone),
                    )) {
                        val one = run(*args.toTypedArray())
                        withClue("$args: ${one.output}") {
                            one.statusCode shouldBe 1
                            one.output shouldContain "TTRP-CASE-$id"
                        }
                    }
                }
            }
        }

        "each way a write can end is taken" {
            ModelProject.with {
                for (outcome in listOf(
                    "outcome: Returned, code: 0, outs: { result_code: 0 }",
                    "outcome: Returned, code: null, outs: {}",
                    "outcome: Refused, by: policy, reason: no right",
                    "outcome: Refused, by: policy, reason: no right, code: PERMISSION_DENIED",
                    "outcome: NotSent, reason: busy, again: true",
                    "outcome: NoAnswer, reason: the connection was lost",
                    "outcome: TargetError, code: SP001, message: locked",
                    "outcome: TargetError, message: locked",
                )) {
                    write("$WORKFLOWS/released.yaml", blocked().replace(RETURNED, outcome))
                    withClue(outcome) { build().ends(0) }
                }
            }
        }

        "a result that still says `skipped` of a write with an outcome is a warning" {
            ModelProject.with {
                val text = blocked().replace("effect: done_confirmed, code: 0", "effect: skipped, code: null")
                write("$WORKFLOWS/released.yaml", text.also { it shouldNotBeSame blocked() })
                val r = build()
                r.ends(0)
                r.output shouldContain "released.yaml:13:"
                r.output shouldContain "TTRP-CASE-007"
                r.output shouldContain "`skipped`"
                write("$WORKFLOWS/released.yaml", blocked())
                build().output shouldNotContain "TTRP-CASE-007"
            }
        }

        "a read that the recipe names otherwise now is a warning with the name to write" {
            ModelProject.with {
                build().ends(0)
                val read = reads("still_blocked").keys.single()
                write("$RECIPES/state.yaml", state("p_00000000"))
                val r = build()
                r.ends(0)
                r.output shouldContain "TTRP-CASE-007"
                r.output shouldContain "`p_00000000`"
                r.output shouldContain "write `$read`"
                write("$RECIPES/state.yaml", state("p_00000000").replace("state: active", "status: active"))
                build().let {
                    it.ends(0)
                    it.output shouldContain read
                    it.output shouldNotContain "write `$read`"
                }
                // Two reads of the case have its columns, and nobody can say which of them it is.
                val twin = "p_00000001: [ { block_id: 7, order_number: 10, state: active } ], p_00000000"
                write("$RECIPES/state.yaml", state(twin))
                build().let {
                    it.ends(0)
                    it.output shouldContain "`p_00000001`"
                    it.output shouldContain read
                    it.output shouldNotContain "write `$read`"
                }
            }
        }

        "the answers of an LLM stand under the name of the recipe's context" {
            ModelProject.with {
                fun case(answers: String) =
                    "piece: { kind: recipe, name: $COMMENT }\ncases:\n" +
                        "  - { name: a, request: {}, asOf: 2026-12-30T08:00:00Z, result: { status: done }, " +
                        "responses: { decide: { reads: {}, answers: $answers } } }\n"
                write("$RECIPES/a.yaml", case("{ typing: { rows: [ { block_id: 7, remark_type: hold } ] } }"))
                build().ends(0)
                write("$RECIPES/a.yaml", case("{ typing: { rows: [ { block_id: 7, kind: hold } ] } }"))
                build().let {
                    it.ends(1)
                    it.output shouldContain "TTRP-CASE-005"
                }
                write("$RECIPES/a.yaml", case("{ typed: { rows: [] } }"))
                build().let {
                    it.ends(1)
                    it.output shouldContain "`typed`"
                }
            }
        }

        "a golden set is held against its call" {
            ModelProject.with {
                for ((before, after, id, why) in listOf(
                    listOf("remark_type: hold", "remark_type: wait", "005", "`wait`"),
                    listOf("remark_type: hold", "kind: hold", "005", "`kind`"),
                    listOf("remark_type: hold", "", "005", "`remark_type`"),
                    listOf("[ { remark_type: hold } ]", "[]", "005", "one row"),
                    listOf(ASKED, "$ASKED\n    parameters: { language: cs }", "005", "`language`"),
                    listOf(ASKED, "$ASKED\n    parameters: { remark: wait }", "005", "`remark`"),
                )) {
                    write("$CALLS/remarks.yaml", REMARKS.replace(before, after).also { it shouldNotBeSame REMARKS })
                    val r = build()
                    withClue("$after\n${r.output}") {
                        r.statusCode shouldBe 1
                        r.output shouldContain "remarks.yaml:"
                        r.output shouldContain "TTRP-CASE-$id"
                        r.output shouldContain why
                    }
                }
                // `unknown` is an item of every list.
                write("$CALLS/remarks.yaml", REMARKS.replace("remark_type: hold", "remark_type: unknown"))
                build().ends(0)
            }
        }

        "a templated field of a golden set is held against its templates, as an object and as a step's text" {
            ModelProject.with {
                write("hartland/automation/change_each.ttrm", served("change_each.ttrm"))
                write("hartland/workflows/change_each.ttrp", served("change_each.ttrp"))
                for (right in listOf(
                    "{ template: change_quantity, params: { quantity: 5 } }",
                    "{ template: change_quantity, params: { quantity: null } }",
                    "{ template: cancel, params: {} }",
                    """'{"template":"change_day","params":{"day":"2026-12-30","before_noon":null}}'""",
                    "unknown",
                )) {
                    write("$CALLS/changes.yaml", change(right))
                    withClue(right) { build().ends(0) }
                }
                for ((wrong, why) in listOf(
                    "{ template: change_quantit, params: { quantity: 5 } }" to "`change_quantit` is no template",
                    "{ template: change_quantity, params: { quantit: 5 } }" to "no parameter `quantit`",
                    "{ template: change_quantity, params: {} }" to "write `quantity: null`",
                    "{ template: cancel, params: { quantity: 5 } }" to "no parameter `quantity`",
                    "{ template: cancel, params: null }" to "`params:` of `change` is a mapping",
                    "{ template: cancel }" to "`change` is `{ template: …, params: { … } }`",
                    "{ template: unknown, params: {} }" to "`change` is `unknown` alone",
                    """'{"template":"cancle","params":{}}'""" to "`cancle` is no template",
                    "'{template: cancel, params: {}}'" to "`change` is `{ template: …, params: { … } }`",
                    "cancel" to "`change` is `{ template: …, params: { … } }`",
                    "null" to "`change` is `{ template: …, params: { … } }`",
                )) {
                    write("$CALLS/changes.yaml", change(wrong))
                    val r = build()
                    withClue("$wrong\n${r.output}") {
                        r.statusCode shouldBe 1
                        r.output shouldContain "changes.yaml:7:"
                        r.output shouldContain "TTRP-CASE-005"
                        r.output shouldContain why
                    }
                }
            }
        }

        /** The model of `change_each` with a template for each type that a parameter may have. */
        fun ModelProject.typedTemplates() {
            val hour = "change_hour: { params: { at: timestamp }, description: \"asks for another hour\" },\n        "
            val cancel = "cancel: { description:"
            val model = served("change_each.ttrm")
            model.split(cancel).size shouldBe 2
            write("hartland/automation/change_each.ttrm", model.replace(cancel, hour + cancel))
            write("hartland/workflows/change_each.ttrp", served("change_each.ttrp"))
        }

        "the value of a template's parameter has the parameter's type, as the service reads an answer" {
            ModelProject.with {
                typedTemplates()
                for (right in listOf(
                    "{ template: change_quantity, params: { quantity: -5 } }",
                    // The service reads it as 5.
                    "{ template: change_quantity, params: { quantity: 5.0 } }",
                    "{ template: change_price, params: { price: 12.50 } }",
                    "{ template: change_price, params: { price: 12 } }",
                    "{ template: change_price, params: { price: null } }",
                    "{ template: change_day, params: { day: 2026-12-30, before_noon: true } }",
                    "{ template: change_day, params: { day: \"2028-02-29\", before_noon: false } }",
                    "{ template: change_day, params: { day: null, before_noon: null } }",
                    "{ template: change_hour, params: { at: \"2026-12-30T08:00:00Z\" } }",
                    "{ template: change_hour, params: { at: \"2026-12-30T08:00Z\" } }",
                    "{ template: change_hour, params: { at: 2026-12-30T08:00:00Z } }",
                    "{ template: change_hour, params: { at: \"2026-12-30T08:00:00.123+01:00\" } }",
                    """'{"template":"change_quantity","params":{"quantity":5}}'""",
                    """'{"template":"change_day","params":{"day":"2026-12-30","before_noon":true}}'""",
                    """'{"template":"change_hour","params":{"at":"2026-12-30T08:00:00Z"}}'""",
                )) {
                    write("$CALLS/changes.yaml", change(right))
                    withClue(right) { build().ends(0) }
                }
            }
        }

        "a value of another type is refused with the type, and the value is not repeated" {
            fun params(
                template: String,
                params: String,
            ) = "{ template: $template, params: { $params } }"

            fun text(
                template: String,
                params: String,
            ) = """'{"template":"$template","params":{$params}}'"""
            ModelProject.with {
                typedTemplates()
                // A number, a flag or a time that a model writes in another form is none for the service either.
                for ((wrong, parameter, type, value) in listOf(
                    listOf(params("change_quantity", "quantity: zq"), "quantity", "int", "zq"),
                    listOf(params("change_quantity", "quantity: \"771\""), "quantity", "int", "771"),
                    listOf(params("change_quantity", "quantity: 77.1"), "quantity", "int", "77.1"),
                    // No number that an answer in JSON can have.
                    listOf(params("change_quantity", "quantity: 0771"), "quantity", "int", "771"),
                    listOf(params("change_price", "price: +77.10"), "price", "decimal", "77.10"),
                    listOf(params("change_quantity", "quantity: 77100000000000000000"), "quantity", "int", "771000"),
                    listOf(params("change_quantity", "quantity: true"), "quantity", "int", "true"),
                    listOf(params("change_quantity", "quantity: [ 771 ]"), "quantity", "int", "771"),
                    listOf(params("change_price", "price: \"77.10\""), "price", "decimal", "77.10"),
                    listOf(params("change_price", "price: \"77,10\""), "price", "decimal", "77,10"),
                    listOf(params("change_price", "price: NaN"), "price", "decimal", "NaN"),
                    listOf(params("change_day", "day: null, before_noon: zq"), "before_noon", "bool", "zq"),
                    listOf(params("change_day", "day: null, before_noon: 1977"), "before_noon", "bool", "1977"),
                    listOf(params("change_day", "day: 2027-02-29, before_noon: null"), "day", "date", "2027-02-29"),
                    listOf(params("change_day", "day: \"30.12.2026\", before_noon: null"), "day", "date", "30.12.2026"),
                    listOf(params("change_day", "day: tomorrow, before_noon: null"), "day", "date", "tomorrow"),
                    listOf(params("change_hour", "at: \"2027-12-30T08:00:00\""), "at", "timestamp", "2027-12-30"),
                    listOf(params("change_hour", "at: \"2027-12-30\""), "at", "timestamp", "2027-12-30"),
                    listOf(text("change_quantity", "\"quantity\":\"771\""), "quantity", "int", "771"),
                    listOf(text("change_price", "\"price\":\"77.10\""), "price", "decimal", "77.10"),
                    listOf(text("change_day", "\"day\":20270229,\"before_noon\":null"), "day", "date", "20270229"),
                    // A day, but no text of JSON.
                    listOf(text("change_day", "\"day\":2027-12-30,\"before_noon\":null"), "day", "date", "2027-12-30"),
                    listOf(text("change_hour", "\"at\":\"2027-12-30T08:00\""), "at", "timestamp", "2027-12-30"),
                )) {
                    write("$CALLS/changes.yaml", change(wrong))
                    val r = build()
                    withClue("$wrong\n${r.output}") {
                        r.statusCode shouldBe 1
                        r.output shouldContain "changes.yaml:7:"
                        val message = r.output.substringAfter("TTRP-CASE-005", "")
                        message shouldContain "`$parameter`"
                        message shouldContain "`$type`"
                        message shouldNotContain value
                    }
                }
            }
        }

        "a flag in quotes is none, and a wrong value is told at its own line" {
            ModelProject.with {
                typedTemplates()
                val answer =
                    """
                    |{
                    |        template: change_day,
                    |        params: {
                    |          day: 2026-12-30,
                    |          before_noon: "true"
                    |        }
                    |      }
                    """.trimMargin()
                write("$CALLS/changes.yaml", change(answer))
                val r = build()
                r.ends(1)
                r.output shouldContain "changes.yaml:11:"
                r.output shouldContain "`before_noon`"
                r.output shouldContain "`bool`"
            }
        }

        "a golden set that expects no row is refused, also of a call that answers several" {
            ModelProject.with {
                write(
                    "hartland/words/calls.ttrm",
                    "package hartland.words\nmodel automation\n\n" +
                        "def closed_list wishes { items: { wait: { description: \"asks to wait\" } } }\n" +
                        "def llm_call wishes_of { model: \"typing-small\", prompt: \"What is asked for? {text}\", " +
                        "params: { text: text }, returns: rows { wish: closed_list.wishes } }\n",
                )
                val file = "hartland/words/tests/wishes.yaml"

                fun set(rows: String) =
                    "piece: { kind: llm_call, name: wishes_of }\ncases:\n" +
                        "  - { name: a, text: wait, result: { rows: [ { wish: wait }, { wish: unknown } ] } }\n" +
                        "  - { name: b, text: thanks, result: { rows: $rows } }\n"
                write(file, set("[ { wish: unknown } ]"))
                build().ends(0)
                write(file, set("[]"))
                val r = build()
                r.ends(1)
                r.output shouldContain "$file:4:"
                r.output shouldContain "TTRP-CASE-005"
                r.output shouldContain "expect a row of `unknown`"
            }
        }

        "a workflow whose call names a list that is not there is refused with the reason, not with a stack trace" {
            ModelProject.with {
                val right = served("change_each.ttrm")
                val wrong = right.replace("template_list.order_changes", "template_list.order_chang")
                write("hartland/automation/change_each.ttrm", wrong.also { it shouldNotBeSame right })
                write("hartland/workflows/change_each.ttrp", served("change_each.ttrp"))
                val alone = "$root/hartland/workflows/change_each.ttrp"
                // One document's check does not read what is wrong with the model.
                run("check", alone).output shouldNotContain "Exception"
                run("build", alone, "--out", "$bundles").let {
                    it.ends(1)
                    it.output shouldContain "names the template_list `order_chang`, which the model does not have"
                }
                // The project's build has the model's own error, with its place.
                build().let {
                    it.ends(1)
                    it.output shouldContain "change_each.ttrm:"
                    it.output shouldContain "names no template_list 'order_chang'"
                }
            }
        }

        "two files of one name from two folders are refused, and both are named" {
            ModelProject.with {
                write("$CALLS/a.yaml", REMARKS)
                write(
                    "$RECIPES/a.yaml",
                    "piece: { kind: recipe, name: $COMMENT }\ncases:\n" +
                        "  - { name: a, request: {}, asOf: 2026-12-30T08:00:00Z, responses: {}, " +
                        "result: { status: done } }\n",
                )
                val r = build()
                r.ends(1)
                r.output shouldContain "TTRP-CASE-006"
                r.output shouldContain "$RECIPES/a.yaml"
                r.output shouldContain "$CALLS/a.yaml"
            }
        }

        "a case of nothing that the project has, or in another folder than its piece, is an error of the project" {
            for ((file, text, why) in listOf(
                Triple("$WORKFLOWS/a.yaml", blocked().replace("name: $WORKFLOW", "name: release_it"), "no workflow"),
                Triple("$RECIPES/a.yaml", blocked(), "hartland/workflows/tests"),
                Triple("$WORKFLOWS/a.yaml", REMARKS, "hartland/automation/tests"),
                Triple("$CALLS/a.yaml", REMARKS.replace("order_remark_type", "remark"), "no llm_call"),
                Triple("tests/a.yaml", blocked(), "hartland/workflows/tests"),
                Triple("$WORKFLOWS/a.yaml", blocked().replace("kind: workflow", "kind: program"), "`program`"),
                Triple("$RECIPES/a.yaml", "piece: { kind: recipe\n", "YAML"),
            )) {
                ModelProject.with {
                    write(file, text)
                    val r = build()
                    withClue("$file\n${r.output}") {
                        r.statusCode shouldBe 1
                        r.output shouldContain "$file:"
                        r.output shouldContain why
                    }
                    run("build", "$root", "--check").ends(1)
                }
            }
        }

        "what a build left in the project holds no cases of the project" {
            ModelProject.with {
                write("$WORKFLOWS/released.yaml", blocked())
                write("bundles/$WORKFLOW.bundle/tests/released.yaml", blocked())
                build().ends(1)
                write("bundles/$WORKFLOW.bundle/manifest.json", "{}")
                build().ends(0)
            }
        }

        "a project that is reached by a link is looked through as well" {
            ModelProject.with {
                write("$WORKFLOWS/a.yaml", blocked().replace("name: $WORKFLOW", "name: release_it"))
                val link = Files.createSymbolicLink(root.resolveSibling("link"), root)
                val r = run("build", "$link", "--check")
                r.ends(1)
                r.output shouldContain "link/$WORKFLOWS/a.yaml:1"
                r.output shouldContain "no workflow"
            }
        }

        "of two texts that derive one recipe, the cases stand beside the one that gives the bundle" {
            ModelProject.with {
                build().ends(0)
                val case = state(reads("still_blocked").keys.single())
                val text = Files.readString(root.resolve("hartland/recipes/still_blocked.ttrp"))
                Files.delete(root.resolve("hartland/recipes/still_blocked.ttrp"))
                for (language in listOf("en", "cs")) {
                    write("text/$language/still_blocked.ttrp", text)
                    write("text/$language/still_blocked.ttrd", "{}")
                }
                val kept =
                    listOf("en", "cs").filter { language ->
                        write("text/$language/tests/state.yaml", case)
                        val r = build()
                        Files.delete(root.resolve("text/$language/tests/state.yaml"))
                        if (r.statusCode == 0) {
                            manifest("still_blocked").tests() shouldContainExactly listOf("tests/state.yaml")
                        } else {
                            r.output shouldContain "text/$language/tests/state.yaml:1"
                            r.output shouldContain "TTRP-CASE-002"
                        }
                        r.statusCode == 0
                    }
                kept.size shouldBe 1
            }
        }

        "a golden set that cannot be read at all is told of by a build of one recipe that asks the call" {
            ModelProject.with {
                write("$CALLS/remarks.yaml", "piece: { kind: llm_call\n")
                val r = run("build", "$root/hartland/recipes/$COMMENT.ttrp", "--out", "$bundles")
                r.ends(1)
                r.output shouldContain "remarks.yaml:"
                r.output shouldContain "TTRP-CASE-001"
            }
        }

        "a golden set whose call no piece uses is in no bundle, and the build says so" {
            ModelProject.with {
                write(
                    "hartland/words/calls.ttrm",
                    "package hartland.words\nmodel automation\n\n" +
                        "def llm_call spoken { model: \"typing-small\", prompt: \"Which language is it? {text}\", " +
                        "params: { text: text }, returns: { tongue: free_text } }\n",
                )
                write(
                    "hartland/words/tests/spoken.yaml",
                    "piece: { kind: llm_call, name: spoken }\ncases:\n" +
                        "  - { name: a, text: ahoj, result: { rows: [ { tongue: cs } ] } }\n",
                )
                val r = build()
                r.ends(0)
                r.output shouldContain "spoken.yaml:1"
                r.output shouldContain "no recipe and no workflow uses"
            }
        }

        "a file of a rule set, and one of another kind, are what they were" {
            ModelProject.with {
                write("$RECIPES/old.yaml", "case: one\nrecipe: still_blocked\n")
                write("$WORKFLOWS/old.yaml", "case: one\n")
                build().ends(0)
                manifest("still_blocked").tests() shouldContainExactly listOf("tests/old.yaml")
                manifest(WORKFLOW).tests() shouldBe emptyList()
            }
        }

        "`ttrp test` runs the cases of rule sets, and says of the others who runs them" {
            ModelProject.with {
                write("$WORKFLOWS/released.yaml", blocked())
                val all = run("test", "$root")
                all.ends(0)
                all.output shouldContain "released.yaml: the cases of the workflow `$WORKFLOW` are run by the service"
                val alone = run("test", "$root/$WORKFLOWS/released.yaml")
                alone.ends(2)
                alone.output shouldContain "are run by the service"
            }
        }
    })

private infix fun String.shouldNotBeSame(other: String) = check(this != other) { "nothing was changed" }

private const val WORKFLOW = "release_blocked_order"
private const val COMMENT = "release_comment_block"
private const val WORKFLOWS = "hartland/workflows/tests"
private const val RECIPES = "hartland/recipes/tests"
private const val CALLS = "hartland/automation/tests"
private const val ASKS = "request: { workflow: $WORKFLOW"
private const val ASKED = "text: please wait"
private const val RETURNED = "outcome: Returned, code: 0, outs: {}"
private const val READS = "    responses:"

private fun blocked(decision: String = "payment: { reads: {} }") =
    """
    |piece: { kind: workflow, name: release_blocked_order }
    |cases:
    |  - name: a paid order goes out
    |    request: { workflow: release_blocked_order, key: { order: 3, block: 7 }, dryRun: true }
    |    asOf: "2026-12-30T08:00:00Z"
    |    responses:
    |      block: { rows: [ { block_type: payment, remark: null } ] }
    |      $decision
    |      release: { $RETURNED }
    |    written: [ release ]
    |    result:
    |      status: done
    |      effects: [ { step: release, operation: release_order_block, effect: done_confirmed, code: 0 } ]
    |
    """.trimMargin()

/** A model text or a document that only some of the cases need. */
private fun served(name: String): String =
    checkNotNull(PieceCasesSpec::class.java.getResource("/fixtures/service-cases/$name")) { name }.readText()

/** Cases as the service answered them, `<piece>_<case>.json`, in one file; a person adds the head and the names. */
private fun servedCases(
    kind: String,
    piece: String,
    vararg cases: String,
) = "piece: { kind: $kind, name: $piece }\ncases:\n" +
    cases.joinToString("") { "  - {\"name\":\"$it\"," + served("${piece}_$it.json").trim().removePrefix("{") + "\n" }

private fun state(read: String) =
    """
    |piece: { kind: recipe, name: still_blocked }
    |cases:
    |  - name: it is there
    |    request: { recipe: still_blocked, key: { block_id: 7 }, dryRun: true }
    |    asOf: "2026-12-30T08:00:00Z"
    |    responses: { decide: { reads: { $read: [ { block_id: 7, order_number: 10, state: active } ] } } }
    |    result: { status: done, decisions: [ { step: decide, route: active } ] }
    |
    """.trimMargin()

private val REMARKS =
    """
    |piece: { kind: llm_call, name: order_remark_type }
    |cases:
    |  - name: asks to wait
    |    text: please wait
    |    result: { rows: [ { remark_type: hold } ] }
    |
    """.trimMargin()

private fun change(expected: String) =
    """
    |piece: { kind: llm_call, name: order_change }
    |cases:
    |  - name: five pieces
    |    text: make it five
    |    parameters: { block: 7 }
    |    result:
    |      rows: [ { change: $expected } ]
    |
    """.trimMargin()
