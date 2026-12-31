// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

/**
 * An entity that a recipe or a workflow reads behind a query needs its binding as one that it reads itself does, and a
 * binding that leads to nothing is refused in both places, in quotes or not.
 */
class EntitiesBehindQueriesSpec :
    StringSpec({
        val entities = "hartland/model/er.ttrm"
        val bindings = "hartland/model/er2db.ttrm"
        val payment = "recipes/release_payment_block"
        val stock = "recipes/release_stock_block"
        val invoices = "FROM er.entity.invoice i\nWHERE i.status = 'open'"
        val invoice = "def er2db_entity invoice_map { entity: er.entity.invoice, target: { table: db.dbo.invoice } }\n"

        fun refusal(
            text: String,
            vararg changes: Triple<String, String, String>,
        ): String = runCatching { HeroProject.build(text, *changes) }.exceptionOrNull()?.message.orEmpty()

        /** An entity of the model that nobody has bound. */
        fun unbound(
            name: String,
            vararg attributes: String,
        ): Triple<String, String, String> {
            val all = attributes.joinToString(", ") { "def attribute $it { type: int }" }
            val before = "def entity open_invoice {"
            return Triple(entities, before, "def entity $name { attributes: [$all] }\n$before")
        }

        "an entity behind a shared query that has no binding is the error of one read directly, with the way to it" {
            refusal(payment, Triple(bindings, invoice, "")).let {
                // at the shared context
                it shouldContain ":18:"
                it shouldContain "TTRP-RES-005"
                it shouldContain "`open_invoices` reads `invoice`"
            }
        }

        "so it is two queries down, by the query that reads it" {
            val stacked =
                Triple(
                    entities,
                    "$invoices\n\"\"\" }",
                    "FROM er.entity.not_paid i\n\"\"\" }\n" +
                        "def query unpaid { description: \"x\", sourceText: \"\"\"sql\n" +
                        "SELECT i.customer, i.invoice_id, i.amount, i.paid FROM er.entity.invoice i\n\"\"\" }\n" +
                        "def entity not_paid { binding: { target: { query: er.query.unpaid } }, attributes: [ " +
                        "def attribute customer { type: int }, def attribute invoice_id { type: int, isKey: true }, " +
                        "def attribute amount { type: { type: decimal, length: 12, precision: 2 } }, " +
                        "def attribute paid { type: { type: decimal, length: 12, precision: 2 } } ] }",
                )
            shouldNotThrowAny { HeroProject.build(payment, stacked) }
            refusal(payment, stacked, Triple(bindings, invoice, "")).let {
                it shouldContain "TTRP-RES-005"
                it shouldContain "`unpaid` reads `invoice`"
            }
        }

        "wherever the query reads the entity: after a comma, in a join, in a condition" {
            for (text in listOf(
                "FROM er.entity.invoice i, er.entity.pledge p\nWHERE p.customer = i.customer AND i.status = 'open'",
                "FROM er.entity.invoice i JOIN er.entity.pledge p ON p.customer = i.customer\nWHERE i.status = 'open'",
                "FROM er.entity.invoice i\nWHERE i.customer NOT IN (SELECT p.customer FROM er.entity.pledge p)",
            )) {
                withClue(text) {
                    refusal(payment, unbound("pledge", "customer"), Triple(entities, invoices, text)).let {
                        it shouldContain "TTRP-RES-005"
                        it shouldContain "`open_invoices` reads `pledge`"
                    }
                }
            }
        }

        "a target that names no object is refused with that name, behind a query and where the recipe reads it itself" {
            val state = "column: db.dbo.order_block.ob_state }"
            for ((recipe, was, target) in listOf(
                Triple(payment, "table: db.dbo.invoice }", "table: %sdb.dbo.nowhere%s }"),
                Triple(payment, "table: db.dbo.invoice }", "table: %sdb.dbo.invoice.more%s }"),
                Triple(payment, "column: db.dbo.invoice.iv_status }", "column: %sdb.dbo.invoice.nowhere%s }"),
                Triple(payment, "column: db.dbo.invoice.iv_status }", "column: %sdb.dbo.invoice.iv_status.more%s }"),
                Triple(stock, "table: db.dbo.order_block }", "table: %sdb.dbo.nowhere%s }"),
                Triple(stock, "table: db.dbo.order_block }", "table: %sdb.dbo.order_block.more%s }"),
                Triple(stock, state, "column: %sdb.dbo.order_block.nowhere%s }"),
                Triple(stock, state, "column: %sdb.dbo.order_block.ob_state.more%s }"),
            )) {
                for (quote in listOf("", "\"")) {
                    val written = target.replace("%s", quote)
                    withClue("$recipe, $written") {
                        refusal(recipe, Triple(bindings, was, written)).let {
                            it shouldContain "TTRP-RES-005"
                            it shouldContain target.substringAfter("%s").substringBefore("%s")
                        }
                    }
                }
            }
        }

        "a text that is no name leads nowhere in the build of one text too, which does not read the model's errors" {
            // The table has a column of the attribute's own name, which an attribute without a binding reads.
            val beside = "def column ob_state { type: varchar }"
            val own = Triple("hartland/model/db.ttrm", beside, "$beside,\n        def column state { type: varchar }")
            shouldNotThrowAny { HeroProject.build(stock, own) }
            for ((was, target) in listOf(
                "column: db.dbo.order_block.ob_state }" to "column: \"db.dbo.order_block.ob state\" }",
                "table: db.dbo.order_block }" to "table: \"db.dbo.order-block\" }",
            )) {
                withClue(target) {
                    refusal(stock, own, Triple(bindings, was, target)).let {
                        it shouldContain "TTRP-RES-005"
                        it shouldContain "<${target.substringAfter('"').substringBefore('"')}>"
                    }
                }
            }
        }

        "a column in another case of letters is another column, as it is for the statement" {
            // The translator looks a column up by its letters, in the table that the model has, and asks no database.
            for ((recipe, was, target) in listOf(
                Triple(payment, "db.dbo.invoice.iv_status }", "db.dbo.invoice.IV_STATUS"),
                Triple(stock, "db.dbo.order_block.ob_state }", "db.dbo.order_block.OB_STATE"),
            )) {
                withClue("$recipe, $target") {
                    refusal(recipe, Triple(bindings, was, "$target }")).let {
                        it shouldContain "TTRP-RES-005"
                        it shouldContain target
                    }
                }
            }
        }

        "a table that the model has without its columns says nothing of a column" {
            val columns =
                """
                |    primaryKey: [iv_invoice_id],
                |    columns: [
                |        def column iv_invoice_id { type: int, isKey: true },
                |        def column iv_customer { type: int },
                |        def column iv_amount { type: { type: decimal, length: 12, precision: 2 } },
                |        def column iv_paid { type: { type: decimal, length: 12, precision: 2 } },
                |        def column iv_status { type: varchar }
                |    ]
                """.trimMargin()
            shouldNotThrowAny { HeroProject.build(payment, Triple("hartland/model/db.ttrm", columns, "")) }
        }

        "a target of another package is refused behind a query too, with both packages" {
            val other = Triple(bindings, "table: db.dbo.invoice }", "table: bank.db.dbo.invoice }")
            refusal(payment, other).let {
                it shouldContain "TTRP-REC-105"
                it shouldContain "`open_invoices`"
                it shouldContain "'bank.db.dbo.invoice'"
                it shouldContain "from the package 'hartland.model'"
            }
        }

        "a column with the name of an unbound entity is no reading of the entity" {
            // the query has `i.status = 'open'`
            shouldNotThrowAny { HeroProject.build(payment, unbound("status", "code")) }
        }

        "an entity that the world's storage holds needs no binding, behind a query either" {
            val decided =
                "FROM er.entity.invoice i\n" +
                    "WHERE i.customer NOT IN (SELECT l.customer FROM er.entity.late_verdict l)"
            shouldNotThrowAny {
                HeroProject.build(payment, unbound("late_verdict", "customer"), Triple(entities, invoices, decided))
            }
        }

        // The text of a workflow's saved query is no plain SQL, `{order_number}`, so the words say what it reads.
        val workflow = "workflows/release_order"
        val toml = Triple("modeler.toml", "", "[ttrp]\nworld = \"hartland.worlds.hero\"\n")
        val queries = "hartland/queries/blocks_of_order.ttrm"

        fun asks(from: String) = Triple(queries, "from erp.order_block where", "from $from where")

        val hold = unbound("hold", "order_number", "block_id", "block_type", "state")

        "an entity in a workflow's saved query that has no binding is the same error at the step" {
            for (from in listOf(
                "er.entity.hold",
                "er.entity.order_block b join er.entity.hold h on h.block_id = b.block_id",
            )) {
                withClue(from) {
                    refusal(workflow, toml, hold, asks(from)).let {
                        it shouldContain "TTRP-RES-005"
                        it shouldContain "`active_order_blocks` reads `hold`"
                    }
                }
            }
        }

        "a word of a workflow's saved query is no entity, nor is the name of its own `with`" {
            // the query has `state = 'active'`
            shouldNotThrowAny {
                HeroProject.build(workflow, toml, unbound("state", "code"), asks("er.entity.order_block"))
            }
            // a value after `from`, which is no relation
            val distinct = "er.entity.order_block b join er.entity.order_block c on c.block_type is distinct from state"
            shouldNotThrowAny { HeroProject.build(workflow, toml, unbound("state", "code"), asks(distinct)) }
            val named =
                "with hold as (select block_id, block_type, order_number, state from er.entity.order_block) " +
                    "select"
            shouldNotThrowAny {
                HeroProject.build(workflow, toml, hold, Triple(queries, "\"select", "\"$named"), asks("hold"))
            }
        }

        "the second name of a list with commas in a workflow's saved query is not found, which is known" {
            shouldNotThrowAny {
                HeroProject.build(workflow, toml, hold, asks("er.entity.order_block b, er.entity.hold h"))
            }
        }

        "a recipe reads an entity of a model that was read in from PowerDesigner" {
            val sample =
                generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                    .map { it.resolve("tests/conformance/readers/pdm/model") }
                    .first(Files::exists)
            val model =
                listOf("db_sales/db.ttrm", "db_sales/binding.ttrm", "er_sales/er.ttrm").map {
                    Triple(it, "", Files.readString(sample.resolve(it)))
                }
            val recipe =
                """
                uses world "hartland.worlds.hero"
                import er_sales.*

                recipe {
                    key: Customer.id
                    candidates picked(out customers) target erp ${"\"\"\""}sql
                        SELECT c.id, c.email FROM er.entity.Customer c
                    ${"\"\"\""}
                    decision verdict(in customers) {
                        customers -> switch {
                            mode: exclusive
                            late: id > 1000 because: "a late customer"
                            else: early
                        }
                    }
                }
                """.trimIndent()
            shouldNotThrowAny {
                HeroProject.build(
                    "recipes/late_customer",
                    *model.toTypedArray(),
                    Triple("hartland/recipes/late_customer.ttrp", "", recipe),
                    Triple("hartland/worlds/hero.ttrm", "hosts: [hartland]", "hosts: [hartland, db_sales]"),
                )
            }
        }
    })
