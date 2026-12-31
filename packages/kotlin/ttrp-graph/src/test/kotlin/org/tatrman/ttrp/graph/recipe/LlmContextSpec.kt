// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import java.nio.file.Files

/** A context whose rows are the answers of a `def llm_call`, and what of an answer a decision may read. */
class LlmContextSpec :
    StringSpec({
        val base = Files.readString(RecipeFixtures.root.resolve("typed-order.ttrp"))
        val typing =
            "context typing(in orders, out rows) llm remark_type per candidate " +
                "(remark: orders.state, value: orders.value)"
        val parts = "context typing(in orders, out rows) llm remark_parts per candidate (remark: orders.state)"

        fun plan(
            context: String = typing,
            rules: String = "by_kind(kind: typing.kind)",
            change: (String) -> String = { it },
        ) = base.let {
            it.contains(typing) shouldBe true
            it.contains("by_kind(kind: typing.kind)") shouldBe true
            RecipeFixtures.planShared(
                change(it.replace(typing, context).replace("by_kind(kind: typing.kind)", rules)),
                "typed-order.ttrp",
            )
        }

        fun refused(
            id: TtrpDiagnosticId,
            context: String = typing,
            rules: String = "by_kind(kind: typing.kind)",
            vararg says: String,
            change: (String) -> String = { it },
        ) {
            val found = RecipeFixtures.findings(plan(context, rules, change))
            found.map { it.id } shouldContainExactly listOf(id)
            says.forEach { found.single().message shouldContain it }
        }

        "one call per row, its answer beside the key" {
            val r = plan()
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            val c = r.recipe!!.contexts.single()
            c.kind shouldBe "llm"
            c.contextClass shouldBe ContextClass.PER_CANDIDATE
            c.row!!.keys.toList() shouldContainExactly listOf("order_number", "kind")
            val call = r.recipe!!.llmCalls.single()
            call.call.qname.name shouldBe "remark_type"
            call.source shouldBe null
            call.params shouldBe mapOf("remark" to "state", "value" to "value")
            r.recipe!!.writeMayFollowTyping shouldBe false
        }

        "the header that lets a write follow the typing" {
            val r = plan { it.replace("recipe {", "recipe {\n    write_may_follow_typing: true") }
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            r.recipe!!.writeMayFollowTyping shouldBe true
        }

        "it types the rows of a given context" {
            val given =
                "context remarks given schema given_remarks\n    " +
                    "context typing(in remarks) llm remark_parts per candidate (remark: remarks.remark)"
            val r = plan(given)
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            r.recipe!!
                .llmCalls
                .single()
                .source shouldBe "remarks"
        }

        "rows that do not say whose they are" {
            val asks = "context typing(in remarks) llm remark_parts per candidate (remark: remarks.remark)"
            val every =
                "context remarks(out rows) target erp \"\"\"sql\n" +
                    "SELECT o.order_number, o.state AS remark FROM er.entity.order o\n\"\"\""
            for (
            (source, why) in listOf(
                "context remarks given schema bare_remarks" to "`order_number`",
                every to "not per candidate",
                every.replace("o.order_number, ", "") to "`order_number`",
            )
            ) {
                refused(TtrpDiagnosticId.REC_107, "$source\n    $asks", says = arrayOf("`remarks`", why))
            }
        }

        "an answer with a field of the key's name" {
            refused(
                TtrpDiagnosticId.REC_107,
                parts.replace("remark_parts", "remark_with_key"),
                says = arrayOf("`order_number`"),
            )
        }

        "a call nobody wrote" {
            refused(TtrpDiagnosticId.REC_107, typing.replace("remark_type", "nothing"), says = arrayOf("`nothing`"))
        }

        "a template with a parameter that no template takes" {
            val source = base.replace(typing, parts)
            for (type in listOf("text", "closed_list.moods")) {
                val changed = RecipeFixtures.sharedPipeline { it.replace("before: timestamp", "before: $type") }
                val found = RecipeFixtures.findings(changed.plan(source, "typed-order.ttrp"))
                found.first().id shouldBe TtrpDiagnosticId.REC_107
                found.first().message shouldContain "`call_back.before` of the template list `replies` is `$type`"
            }
        }

        "a parameter that is not bound" {
            refused(
                TtrpDiagnosticId.REC_107,
                typing.replace(", value: orders.value", ""),
                says = arrayOf("`value`"),
            )
        }

        "a parameter bound twice" {
            refused(
                TtrpDiagnosticId.REC_107,
                parts.replace("orders.state)", "orders.state, remark: orders.channel)"),
                says = arrayOf("twice"),
            )
        }

        "a parameter the call does not have" {
            refused(
                TtrpDiagnosticId.REC_107,
                parts.replace("orders.state)", "orders.state, note: orders.channel)"),
                says = arrayOf("`note`"),
            )
        }

        "a parameter bound to a column of another type" {
            refused(TtrpDiagnosticId.REC_107, parts.replace("orders.state", "orders.value"), says = arrayOf("`remark`"))
        }

        "a parameter that is a whole number takes one of any width, and no number with a point" {
            val given =
                "context remarks given schema given_remarks\n    " +
                    typing
                        .replace("in orders, out rows", "in remarks")
                        .replace("orders.state", "remarks.remark")
                        .replace("orders.value", "remarks.value")

            fun found(
                column: String,
                parameter: String,
            ) = RecipeFixtures
                .sharedPipeline {
                    it
                        .replace(
                            "def schema given_remarks { columns: [",
                            "def schema given_remarks { columns: [def column value { type: $column }, ",
                        ).replace("value: decimal }", "value: $parameter }")
                }.plan(base.replace(typing, given), "typed-order.ttrp")
                .let { RecipeFixtures.findings(it) }
            val taken = listOf("bigint" to "int", "smallint" to "int", "bigint" to "decimal", "money" to "decimal")
            for ((column, parameter) in taken) {
                withClue("$column, $parameter") { found(column, parameter).map { it.message }.shouldBeEmpty() }
            }
            found("numeric", "decimal").map { it.message }.shouldBeEmpty()
            val cast = "; round and cast it in the recipe, `cast(round(…) as int)`"
            val others =
                mapOf(
                    "money" to "money$cast",
                    "real" to "real$cast",
                    "decimal" to "decimal$cast",
                    "numeric" to "decimal$cast",
                    "{ type: decimal, length: 12, precision: 0 }" to "decimal(12,0)$cast",
                    "float" to "float$cast",
                    "nvarchar" to "nvarchar",
                )
            for ((column, says) in others) {
                withClue(column) {
                    val refused = found(column, "int").single()
                    refused.id shouldBe TtrpDiagnosticId.REC_107
                    refused.message shouldBe "`value` is `int`, and `remarks.value` is $says"
                }
            }
        }

        "a number with a point that the recipe casts goes into a parameter that is a whole number" {
            val whole = RecipeFixtures.sharedPipeline { it.replace("value: decimal }", "value: int }") }

            fun found(value: String) =
                RecipeFixtures.findings(
                    whole.plan(base.replace("o.value,", "$value AS value,"), "typed-order.ttrp"),
                )
            base shouldContain "o.value,"
            found("o.value").single().id shouldBe TtrpDiagnosticId.REC_107
            found("round(o.value)").single().id shouldBe TtrpDiagnosticId.REC_107
            found("CAST(round(o.value) AS int)").map { it.message }.shouldBeEmpty()
        }

        "a parameter bound to a column that is not there, and to something that is no column" {
            refused(
                TtrpDiagnosticId.REC_107,
                parts.replace("orders.state", "orders.nothing"),
                says = arrayOf("orders.nothing"),
            )
            refused(
                TtrpDiagnosticId.REC_107,
                parts.replace("orders.state", "upper(orders.state)"),
                says = arrayOf("column"),
            )
        }

        "it reads one set of rows" {
            refused(TtrpDiagnosticId.REC_107, parts.replace("in orders, ", ""), says = arrayOf("one `in` port"))
        }

        "it is asked per candidate, and has no text of its own" {
            refused(TtrpDiagnosticId.REC_107, parts.replace("per candidate", "set"), says = arrayOf("per candidate"))
            refused(TtrpDiagnosticId.REC_107, "$parts { orders -> rows }", says = arrayOf("text"))
        }

        "only a decision that names a rule set reads it" {
            refused(TtrpDiagnosticId.REC_107, says = arrayOf("rule set")) {
                it.replace(
                    "rules by_kind(kind: typing.kind)",
                    "v = orders -> join(right: typing, kind: left, on: left.order_number = right.order_number)\n" +
                        "v -> switch { go: kind = \"hold\" because: \"x\" }",
                )
            }
        }

        "free text is an input of no rule set" {
            refused(TtrpDiagnosticId.REC_108, parts, "by_text(note: typing.summary)", "`summary`")
        }

        "free text is an input of no rule set as a column of a set" {
            refused(TtrpDiagnosticId.REC_108, parts, "by_notes(notes: typing)", "`summary`")
        }

        "an item of a list is no item of another list" {
            refused(TtrpDiagnosticId.REC_103, parts, "by_kind(kind: typing.mood)", "`kind`")
        }

        "a rule set may read which template was chosen" {
            RecipeFixtures.findings(plan(parts, "by_text(note: typing.reply)")).map { it.message }.shouldBeEmpty()
        }

        "a write may not follow a template" {
            refused(TtrpDiagnosticId.REC_109, parts, "by_text(note: typing.reply)", "`reply`") {
                it.replace("recipe {", "recipe {\n    write_may_follow_typing: true")
            }
        }
    })
