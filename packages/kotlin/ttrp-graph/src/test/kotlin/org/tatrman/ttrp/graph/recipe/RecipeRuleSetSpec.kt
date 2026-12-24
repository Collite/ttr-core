// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import java.nio.file.Files

/** A decision that names a rule set of the project, and how the recipe connects the rule set's inputs. */
class RecipeRuleSetSpec :
    StringSpec({
        val base = Files.readString(RecipeFixtures.root.resolve("ruled-order.ttrp"))
        val call = "rules overdue_invoice(overdue: overdue, tolerance: :tolerance)"

        fun plan(
            decision: String,
            change: (String) -> String = { it },
        ) = change(base).let {
            it.contains(call) shouldBe true
            RecipeFixtures.plan(it.replace(call, decision), "ruled-order.ttrp")
        }

        fun refused(
            id: TtrpDiagnosticId,
            decision: String,
            vararg says: String,
            change: (String) -> String = { it },
        ) {
            val found = RecipeFixtures.findings(plan(decision, change))
            found.map { it.id } shouldContainExactly listOf(id)
            says.forEach { found.single().message shouldContain it }
        }

        "a set input takes a context, a value input a parameter" {
            val r = plan(call)
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            r.ok shouldBe true
            val rules = r.recipe!!.rules!!
            rules.ruleSet.name shouldBe "overdue_invoice"
            rules.inputs shouldBe
                mapOf(
                    "overdue" to RecipeRuleInput.Rows("overdue", mapOf("open_amount" to "open_amount")),
                    "tolerance" to RecipeRuleInput.Parameter("tolerance"),
                )
        }

        "an input that is not written connects to what has its name" {
            plan("rules overdue_invoice()").recipe!!.rules shouldBe plan(call).recipe!!.rules
            // `channel` is a column of the candidates, which have one row per candidate
            plan("rules by_channel()").recipe!!.rules!!.inputs shouldBe
                mapOf("channel" to RecipeRuleInput.Rows(null, mapOf("channel" to "channel")))
        }

        "a value input takes a column" {
            plan("rules by_channel(channel: orders.state)").recipe!!.rules!!.inputs shouldBe
                mapOf("channel" to RecipeRuleInput.Rows(null, mapOf("channel" to "state")))
        }

        "every rule set that takes part is known, the named one first" {
            val rules = plan("rules both()").recipe!!.rules!!
            rules.all.map { it.name } shouldContainExactly listOf("both", "by_channel", "overdue_invoice")
            rules.all.map { it.mode.spelling } shouldContainExactly listOf("exclusive", "first", "first")
        }

        "a rule set nobody wrote" {
            refused(TtrpDiagnosticId.REC_100, "rules nobody(a: :tolerance)", "`nobody`")
        }

        "a rule set with an error of its own" {
            refused(TtrpDiagnosticId.REC_100, "rules broken()", "`broken`", "error")
        }

        "an input that nothing is connected to" {
            refused(TtrpDiagnosticId.REC_101, "rules whole_number()", "`lines`")
        }

        "an input that two things of its name could feed" {
            refused(TtrpDiagnosticId.REC_101, "rules by_channel()", "`orders.channel`", "`overdue.channel`") {
                it.replace("i.invoice_id,", "i.invoice_id, o.channel,")
            }
        }

        "an input connected twice" {
            refused(TtrpDiagnosticId.REC_102, "rules overdue_invoice(overdue: overdue, overdue: overdue)", "twice")
        }

        "an argument for an input the rule set does not have" {
            refused(TtrpDiagnosticId.REC_102, "rules by_channel(chanel: orders.channel)", "`chanel`")
        }

        "a value of another type" {
            refused(TtrpDiagnosticId.REC_103, "rules by_channel(channel: orders.value)", "`channel`", "text")
        }

        "a parameter of another type" {
            refused(TtrpDiagnosticId.REC_103, "rules by_channel(channel: :tolerance)", "`channel`", "text")
        }

        "a set where a value is declared" {
            refused(TtrpDiagnosticId.REC_103, "rules by_channel(channel: overdue)", "one value", "`overdue`")
        }

        "a value where a set is declared" {
            refused(TtrpDiagnosticId.REC_103, "rules overdue_invoice(overdue: orders.value)", "set")
        }

        "a context without a column of the set's schema" {
            refused(TtrpDiagnosticId.REC_103, call, "`open_amount`") { it.replace("AS open_amount", "AS owed") }
        }

        "a context's column of another type" {
            refused(TtrpDiagnosticId.REC_103, call, "`open_amount`") {
                it.replace("i.amount - i.paid AS open_amount", "i.status AS open_amount")
            }
        }

        "a column no row carries" {
            refused(TtrpDiagnosticId.REC_103, "rules by_channel(channel: orders.way)", "`way`")
        }

        "a port the decision does not have" {
            refused(TtrpDiagnosticId.REC_103, "rules by_channel(channel: elsewhere.channel)", "`elsewhere`")
        }

        "an expression is computed in a context or in the rule set, not on the way" {
            refused(TtrpDiagnosticId.REC_103, "rules by_channel(channel: upper(orders.channel))", "column")
        }

        "a parameter the recipe does not list" {
            refused(TtrpDiagnosticId.REC_020, "rules by_channel(channel: :nobody)", "nobody")
        }

        "a value named as the recipe's key" {
            refused(TtrpDiagnosticId.REC_104, "rules names_the_key()", "`order_number`")
        }
    })
