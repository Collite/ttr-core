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

/** A context that is a query of the model, and one that is handed to the recipe. */
class SharedContextSpec :
    StringSpec({
        val base = Files.readString(RecipeFixtures.root.resolve("shared-order.ttrp"))
        val shared = "context overdue(in orders, out rows) query overdue_invoices per customer"

        fun plan(
            context: String,
            change: (String) -> String = { it },
        ) = change(base).let {
            it.contains(shared) shouldBe true
            RecipeFixtures.planShared(it.replace(shared, context), "shared-order.ttrp")
        }

        fun refused(
            id: TtrpDiagnosticId,
            context: String,
            vararg says: String,
            change: (String) -> String = { it },
        ) {
            val found = RecipeFixtures.findings(plan(context, change))
            found.map { it.id } shouldContainExactly listOf(id)
            says.forEach { found.single().message shouldContain it }
        }

        "a shared context is per the key of the entity that describes its query" {
            val r = plan(shared)
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            val c = r.recipe!!.contexts.single()
            c.contextClass shouldBe ContextClass.PER_CANDIDATE
            c.shared!!.query shouldBe "overdue_invoices"
            c.shared!!.entity shouldBe "overdue_invoice"
            c.shared!!.per shouldBe listOf("customer" to "customer")
            c.row!!.keys.toList() shouldContainExactly listOf("order_number", "customer", "invoice_id", "open_amount")
        }

        "an attribute bound to an expression has no column: it is absent, and an error where the decision reads it" {
            fun plan(
                attribute: String,
                recipe: String = base,
            ) = RecipeFixtures
                .sharedPipeline {
                    it.contains(attribute) || !it.contains("def entity overdue_invoice {") || error(attribute)
                    it.replace(attribute, attribute.dropLast(1) + ", binding: { target: { expression: \"1\" } } }")
                }.plan(recipe, "shared-order.ttrp")
            val spare = "def attribute invoice_id  { type: int }"
            val r = plan(spare)
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            val row =
                r.recipe!!
                    .contexts
                    .single()
                    .row!!
            row.keys.toList() shouldContainExactly listOf("order_number", "customer", "open_amount")

            val key = "def attribute customer    { type: int, isKey: true }"
            val found = RecipeFixtures.findings(plan(key))
            found.map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.REC_105)
            found.single().message shouldBe
                "the key `customer` of `overdue_invoice` is bound to an expression, which is not carried out yet; " +
                "bind it to a column, or leave the binding out where the query has a column of that name"

            // a rule set that reads it, and a text in SQL
            val read = "def attribute open_amount { type: { type: decimal, length: 12, precision: 2 } }"
            RecipeFixtures.findings(plan(read)).map { it.message } shouldContainExactly
                listOf("the rows of `overdue` have no `open_amount`, which the set `overdue` needs")
            val sql =
                "context overdue(in orders, out rows) target erp \"\"\"sql\n" +
                    "        SELECT o.order_number, i.open_amount\n" +
                    "        FROM orders o JOIN er.entity.overdue_invoice i ON i.customer = o.customer\n    \"\"\""
            val refused =
                "attribute `overdue_invoice.open_amount` is bound to an expression, which is not carried out yet; " +
                    "bind it to a column, or leave the binding out where the query has a column of that name"
            RecipeFixtures.findings(plan(read, base.replace(shared, sql))).map { it.message }.distinct() shouldBe
                listOf(refused)
            // the side of the port is not known, so a name that could be its own is not refused
            val open = sql.replace("i.open_amount", "open_amount")
            RecipeFixtures.findings(plan(read, base.replace(shared, open))).map { it.message }.shouldBeEmpty()
        }

        "its key and the column it is bound to are whole numbers of any width, or of one kind" {
            fun found(
                column: String,
                key: String,
            ) = RecipeFixtures
                .sharedPipeline(
                    orders = {
                        val customer = "def attribute customer             { type: int,"
                        it.split(customer).size shouldBe 2
                        it.replace(customer, "def attribute customer { type: $column,")
                    },
                ) { it.replace("def attribute customer    { type: int,", "def attribute customer { type: $key,") }
                .plan(base, "shared-order.ttrp")
                .let { RecipeFixtures.findings(it) }
            for ((column, key) in listOf("int" to "bigint", "bigint" to "int", "smallint" to "long")) {
                withClue("$column, $key") { found(column, key).map { it.message }.shouldBeEmpty() }
            }
            for ((column, key) in listOf("nvarchar" to "bigint", "int" to "money", "int" to "nvarchar")) {
                withClue("$column, $key") {
                    val refused = found(column, key).single()
                    refused.id shouldBe TtrpDiagnosticId.REC_105
                    refused.message shouldContain "is per `customer`, of the type $key, and"
                }
            }
        }

        "its ports need not be written" {
            val c = plan("context overdue query overdue_invoices per customer")
            RecipeFixtures.findings(c).map { it.message }.shouldBeEmpty()
            c.recipe!!
                .contexts
                .single()
                .row shouldBe
                plan(shared)
                    .recipe!!
                    .contexts
                    .single()
                    .row
        }

        "with a key of several columns each is bound by its name" {
            val c =
                plan(
                    "context overdue(in orders, out rows) query by_customer_and_channel per (channel: channel, customer: customer)",
                ).also { RecipeFixtures.findings(it).map { d -> d.message }.shouldBeEmpty() }
                    .recipe!!
                    .contexts
                    .single()
            c.shared!!.per shouldBe listOf("customer" to "customer", "channel" to "channel")
        }

        "a query nobody wrote" {
            refused(TtrpDiagnosticId.REC_105, shared.replace("overdue_invoices", "nothing"), "`nothing`")
        }

        "a query that no entity describes" {
            refused(TtrpDiagnosticId.REC_105, shared.replace("overdue_invoices", "undescribed"), "no entity")
        }

        "a query that two entities describe" {
            refused(
                TtrpDiagnosticId.REC_105,
                shared.replace("overdue_invoices", "described_twice"),
                "`first_view`",
                "`second_view`",
            )
        }

        "what it is per is not bound" {
            refused(TtrpDiagnosticId.REC_105, shared.replace(" per customer", ""), "`customer`")
        }

        "one of several key columns is not bound" {
            refused(
                TtrpDiagnosticId.REC_105,
                shared.replace("overdue_invoices per customer", "by_customer_and_channel per (customer: customer)"),
                "`channel`",
            )
        }

        "one column for a key of several" {
            refused(
                TtrpDiagnosticId.REC_105,
                shared.replace("overdue_invoices", "by_customer_and_channel"),
                "`customer`",
                "`channel`",
            )
        }

        "a key column the entity does not have" {
            refused(TtrpDiagnosticId.REC_105, shared.replace("per customer", "per (buyer: customer)"), "`buyer`")
        }

        "a key column bound twice" {
            refused(
                TtrpDiagnosticId.REC_105,
                shared.replace("per customer", "per (customer: customer, customer: value)"),
                "twice",
            )
        }

        "bound to a column the candidates do not have" {
            refused(TtrpDiagnosticId.REC_105, shared.replace("per customer", "per buyer"), "`buyer`")
        }

        "bound to a column of another type" {
            refused(TtrpDiagnosticId.REC_105, shared.replace("per customer", "per channel"), "`customer`", "`channel`")
        }

        "an attribute named as the recipe's key" {
            val byStatus = "query keyed_as_the_recipe per"
            refused(TtrpDiagnosticId.REC_105, shared.replace("query overdue_invoices per", byStatus), "`order_number`")
            refused(
                TtrpDiagnosticId.REC_105,
                shared.replace("query overdue_invoices per customer", "query per_order per (order_number: customer)"),
                "`order_number`",
            )
            RecipeFixtures.findings(
                plan(shared.replace("overdue_invoices per customer", "per_order per order_number")) {
                    it.replace("rules overdue_invoice()", "rules overdue_invoice(tolerance: :tolerance)")
                },
            ) shouldBe emptyList()
        }

        "a query with a parameter, its own or of a query it reads" {
            for (query in listOf("by_state", "over_by_state")) {
                refused(TtrpDiagnosticId.REC_105, shared.replace("overdue_invoices", query), "`$query`", "`state`")
            }
        }

        "a given context whose key is of another type" {
            refused(
                TtrpDiagnosticId.REC_106,
                "context overdue given schema invoices_by_day",
                "`order_number`",
                "`overdue`",
            )
        }

        "it reads the candidates and nothing else" {
            refused(TtrpDiagnosticId.REC_105, shared.replace("in orders", "in others"), "`orders`")
        }

        "it has no text of its own" {
            refused(TtrpDiagnosticId.REC_105, "$shared { orders -> rows }", "text")
        }

        "a given context is a schema that carries the key; nothing is read" {
            val r = plan("context overdue given schema given_invoices")
            RecipeFixtures.findings(r).map { it.message }.shouldBeEmpty()
            val c = r.recipe!!.contexts.single()
            c.kind shouldBe "given"
            c.contextClass shouldBe ContextClass.PER_CANDIDATE
            c.row!!.keys.toList() shouldContainExactly listOf("order_number", "open_amount")
        }

        "a given context read as if it had a query" {
            refused(
                TtrpDiagnosticId.REC_106,
                "context overdue(in orders, out rows) given schema given_invoices",
                "`orders`",
            )
            refused(
                TtrpDiagnosticId.REC_106,
                "context overdue given schema given_invoices { load(er.entity.invoice) -> rows }",
                "text",
            )
        }

        "a given context whose rows do not say whose they are" {
            refused(TtrpDiagnosticId.REC_103, "context overdue given schema invoice_amount", "`order_number`")
        }

        "a given context of a schema nobody wrote" {
            refused(TtrpDiagnosticId.RES_001, "context overdue given schema nothing", "nothing")
        }

        "only a rule set reads a given context" {
            refused(TtrpDiagnosticId.REC_106, "context overdue given schema given_invoices", "rule set") {
                it.replace("    parameters: [tolerance]\n", "").replace(
                    "rules overdue_invoice()",
                    "n = overdue -> aggregate { group_by: order_number  n = count(open_amount) }\n" +
                        "v = orders -> join(right: n, kind: left, on: left.order_number = right.order_number)\n" +
                        "v -> switch { go: n > 0 because: \"x\" }",
                )
            }
        }
    })
