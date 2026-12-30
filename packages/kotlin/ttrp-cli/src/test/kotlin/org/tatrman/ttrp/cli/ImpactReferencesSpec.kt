// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files

/**
 * Every way in which one piece of a project can name another, by the rules of the grammar and the properties of the
 * model, one case each: the impact has the user and says how it is reached. What the command does not look at is a case
 * too: it says so.
 */
class ImpactReferencesSpec :
    StringSpec({
        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        val operations = ModelProject.PARAMETERS
        val order = "hartland/workflows/release_order.ttrp"
        val block = "hartland/workflows/release_blocked_order.ttrp"
        val text = "\"".repeat(3)

        fun ModelProject.append(
            file: String,
            more: String,
        ) = write(file, Files.readString(root.resolve(file)) + "\n" + more.trimIndent() + "\n")

        /** A query of the entity level that reads [from], and the entity over it. */
        fun ModelProject.stacked(
            name: String,
            from: String,
        ) = write(
            "hartland/model/${name}s.ttrm",
            """
            package hartland.model
            model er

            def query ${name}s { description: "Some of the invoices.", sourceText: ${text}sql
            SELECT i.customer, i.invoice_id, i.open_amount FROM $from i WHERE i.open_amount > 100
            $text }
            def entity $name {
                description: "One of them.",
                binding: { target: { query: er.query.${name}s } },
                attributes: [
                    def attribute customer { type: int, isKey: true },
                    def attribute invoice_id { type: int },
                    def attribute open_amount { type: { type: decimal, length: 12, precision: 2 } }
                ]
            }
            """.trimIndent(),
        )

        /** A recipe that reads [entity] by itself. */
        fun ModelProject.reads(
            name: String,
            entity: String,
        ) {
            write(
                "hartland/rules/owes.ttrp",
                "rules owes(amount: decimal(12, 2)) { if amount > 0 then ask else leave }",
            )
            write(
                "hartland/recipes/$name.ttrp",
                """
                uses world "hartland.worlds.hero"
                import hartland.*
                import hartland.automation.*
                import hartland.model.*

                recipe {
                    key: $entity.customer

                    candidates owed(out owed) target erp ${text}sql
                        SELECT i.customer, i.open_amount FROM er.entity.$entity i
                    $text

                    decision verdict(in owed) { rules owes(amount: owed.open_amount) }
                }
                """.trimIndent(),
            )
        }

        fun ModelProject.askInvoices(query: String) {
            append(
                "hartland/automation/blocks_of_order.ttrm",
                """
                def schema invoice_key  { columns: [def column order_number { type: int }] }
                def schema invoice_rows { columns: [def column invoice_id { type: int }] }
                def operation read_invoices {
                    kind: query, write: false, request: invoice_key, response: invoice_rows, query: $query, timeout: 10 seconds
                }
                """,
            )
            change(
                order,
                "    left := call",
                "    invoices := call read_invoices(order_number: request.order)\n    left := call",
            )
        }

        fun ModelProject.given() {
            write(
                "hartland/rules/seen.ttrp",
                "def schema kind { block_id: int }\n" +
                    "rules seen(kinds: set of kind) { n := count(kinds) if n > 0 then yes else no }",
            )
            append(
                operations,
                """
                def schema handed_remarks {
                    columns: [def column block_id { type: int }, def column remark_type { type: closed_list.order_remark_types }]
                }
                """,
            )
            write(
                "hartland/recipes/handed.ttrp",
                """
                uses world "hartland.worlds.hero"
                import hartland.*
                import hartland.automation.*
                import hartland.model.*

                                recipe {
                    key: order_block.block_id

                    candidates blocks(out blocks) target erp ${text}sql
                        SELECT b.block_id FROM er.entity.order_block b
                    $text

                    context typing given schema handed_remarks

                    decision verdict(in blocks, in typing) { rules seen(kinds: typing) }
                }
                """.trimIndent(),
            )
        }

        /** A workflow that calls an operation with an LLM call of its own. */
        fun ModelProject.typed() {
            append(
                operations,
                """
                def closed_list remark_kinds { items: { praise: { description: "thanks" } } }
                def llm_call remark_kind {
                    model: "typing-small", prompt: "What is {remark}", params: { remark: text },
                    returns: { remark_type: closed_list.remark_kinds }, timeout: 20 seconds
                }
                def operation kind_of_remark {
                    kind: llm, write: false, request: remark_in, response: remark_typed, llm_call: remark_kind
                }
                """,
            )
            write(
                "hartland/workflows/typed.ttrp",
                """
                uses world "hartland.worlds.hero"
                import hartland.*
                import hartland.automation.*

                workflow typed {
                    request: remark_in
                    result:  remark_typed
                    typing := call kind_of_remark(remark: request.remark)
                    return { remark_type: typing.remark_type }
                }
                """.trimIndent(),
            )
        }

        fun ModelProject.program(target: String = "x = load(er.entity.open_invoice)") =
            write(
                "hartland/programs/p.ttrp",
                """
                uses world "hartland.worlds.hero"
                import hartland.model.*

                def schema kinds { kind: closed_list.order_remark_types }

                container c(out result) target erp {
                    $target
                    x -> result
                }
                c.result -> display(d)
                """.trimIndent(),
            )

        class Row(
            val what: String,
            val piece: String,
            val users: List<String>,
            val change: ModelProject.() -> Unit = {},
        )

        val rows =
            listOf(
                Row("a recipe's decision names a rule set", "overdue_invoice", listOf("recipe release_payment_block")),
                Row("a rule set names a rule set", "block_state", listOf("rule_set comment_block")),
                Row("a recipe asks a shared query", "open_invoices", listOf("recipe release_payment_block")),
                Row(
                    "a recipe reads the entity of a shared query",
                    "open_invoices",
                    listOf("recipe owed  reads its entity open_invoice"),
                ) { reads("owed", "open_invoice") },
                Row(
                    "a shared query reads the entity of another",
                    "open_invoices",
                    listOf("context large_invoices  reads its entity open_invoice"),
                ) { stacked("large_invoice", "er.entity.open_invoice") },
                Row(
                    "a shared query whose entity is bound with the package in front",
                    "open_invoices",
                    listOf("context large_invoices  reads its entity open_invoice"),
                ) {
                    stacked("large_invoice", "er.entity.open_invoice")
                    change(ModelProject.MODEL, "    binding: { target: { query: er.query.open_invoices } },\n", "")
                    append(
                        "hartland/model/er2db.ttrm",
                        """
                        def er2db_entity open_invoice_map {
                            entity: hartland.model.er.entity.open_invoice, target: { query: er.query.open_invoices }
                        }
                        """,
                    )
                },
                Row(
                    "a shared query names another",
                    "open_invoices",
                    listOf("context large_invoices", "recipe owed  through context large_invoices"),
                ) {
                    stacked("large_invoice", "obj.query.open_invoices")
                    reads("owed", "large_invoice")
                },
                Row(
                    "a recipe has the entity of a shared query in its key only",
                    "open_invoices",
                    listOf("recipe keyed  reads its entity open_invoice"),
                ) {
                    write(
                        "hartland/recipes/keyed.ttrp",
                        Files
                            .readString(root.resolve("hartland/recipes/still_blocked.ttrp"))
                            .replace("key: order_block.block_id", "key: open_invoice.customer")
                            .replace("SELECT b.block_id,", "SELECT b.block_id AS customer,"),
                    )
                },
                Row(
                    "a query over tables names the entity of a shared one in its text",
                    "open_invoices",
                    listOf("context large_debts  reads its entity open_invoice"),
                ) {
                    write(
                        "hartland/model/debts.ttrm",
                        """
                        package hartland.model
                        model query

                        def query large_debts {
                            description: "The large ones.", language: SQL,
                            sourceText: "select i.customer from er.entity.open_invoice i where i.open_amount > 100"
                        }
                        """.trimIndent(),
                    )
                    write(
                        "hartland/model/debt.ttrm",
                        """
                        package hartland.model
                        model er

                        def entity large_debt {
                            description: "One of them.", binding: { target: { query: db.query.large_debts } },
                            attributes: [def attribute customer { type: int, isKey: true }]
                        }
                        """.trimIndent(),
                    )
                },
                Row("a recipe names an LLM call", "order_remark_type", listOf("recipe release_comment_block")),
                Row(
                    "a recipe takes the answers of a list",
                    "order_remark_types",
                    listOf("recipe release_comment_block"),
                ),
                Row(
                    "a schema of a rule set is typed by a list",
                    "order_remark_types",
                    listOf("rule_set comment_block"),
                ),
                Row("an input of a rule set is typed by a list", "order_remark_types", listOf("rule_set alone")) {
                    write(
                        "hartland/rules/alone.ttrp",
                        "import hartland.automation.*\n" +
                            "rules alone(kind: closed_list.order_remark_types) { if kind = \"unknown\" then x else y }",
                    )
                },
                Row(
                    "an LLM call answers from a closed list",
                    "order_remark_types",
                    listOf("llm_call order_remark_type"),
                ),
                Row("an LLM call answers from a template list", "remark_replies", listOf("llm_call reply_to_remark")) {
                    append(
                        operations,
                        """
                        def template_list remark_replies { items: { wait: { description: "we wait", params: { days: int } } } }
                        def llm_call reply_to_remark {
                            model: "typing-small", prompt: "Answer {remark}", params: { remark: text },
                            returns: { reply: template_list.remark_replies }, timeout: 20 seconds
                        }
                        """,
                    )
                },
                Row("an operation names an LLM call", "order_remark_type", listOf("operation type_order_remark")),
                Row(
                    "an operation asks a shared query, and a workflow calls it",
                    "open_invoices",
                    listOf("operation read_invoices", "workflow release_order  through operation read_invoices"),
                ) { askInvoices("open_invoices") },
                Row(
                    "an operation asks a query that reads the entity of a shared one",
                    "open_invoices",
                    listOf("context large_invoices  reads", "operation read_invoices  through context large_invoices"),
                ) {
                    stacked("large_invoice", "er.entity.open_invoice")
                    askInvoices("large_invoices")
                },
                Row("an operation is polled by another", "read_order_block", listOf("operation start_change")) {
                    append(
                        operations,
                        """
                        def schema change_begun {
                            columns: [def column result_code { type: int }, def column job { type: text }]
                        }
                        def operation start_change {
                            kind: procedure, connection: hartland_erp, procedure: "erp.start_change", write: true,
                            request: release_block_in, response: change_begun, idempotency: action_id, code: result_code,
                            returns: { 0: done }, mode: async, accepted: [7], reference: job, completion: poll,
                            status: read_order_block, poll_every: 30 seconds, completion_timeout: 1 hours
                        }
                        """,
                    )
                },
                Row("a recipe is handed a set whose schema has a list", "order_remark_types", listOf("recipe handed")) {
                    given()
                },
                Row(
                    "the schema of an operation is typed by a list",
                    "order_remark_types",
                    listOf("operation kinds_of"),
                ) {
                    append(
                        operations,
                        """
                        def schema kinds { columns: [def column kind { type: closed_list.order_remark_types }] }
                        def operation kinds_of {
                            kind: query, write: false, request: block_key, response: kinds, query: order_block_type,
                            timeout: 10 seconds
                        }
                        """,
                    )
                },
                Row(
                    "through others, to any depth",
                    "open_invoices",
                    listOf(
                        "context large_invoices  reads its entity open_invoice",
                        "operation read_invoices  through context large_invoices",
                        "workflow release_order  through operation read_invoices",
                        "workflow outer  through workflow release_order",
                    ),
                ) {
                    stacked("large_invoice", "er.entity.open_invoice")
                    askInvoices("large_invoices")
                    write(
                        "hartland/workflows/outer.ttrp",
                        """
                        uses world "hartland.worlds.hero"
                        import hartland.*
                        import hartland.automation.*

                        def schema outer_in  { order: int }
                        def schema outer_out { left: int }

                        workflow outer {
                            request: outer_in
                            result:  outer_out
                            order := do release_order(order: request.order)
                            return { left: order.blocks_left }
                        }
                        """.trimIndent(),
                    )
                },
                Row("a schema of a program is typed by a list", "order_remark_types", listOf("program p.ttrp")) {
                    program()
                },
                Row("a workflow calls an operation", "read_order_block", listOf("workflow release_blocked_order")),
                Row(
                    "a workflow decides by a recipe",
                    "release_payment_block",
                    listOf("workflow release_blocked_order"),
                ),
                Row("a workflow calls an operation with an LLM call", "remark_kinds", listOf("workflow typed")) {
                    typed()
                },
                Row(
                    "a workflow has the LLM call of its operation",
                    "remark_kind",
                    listOf("workflow typed"),
                ) { typed() },
                Row("a workflow runs a workflow", "format_release", listOf("workflow release_blocked_order")),
                Row("the request of a workflow is typed by a list", "order_remark_types", listOf("workflow kinds")) {
                    write("hartland/workflows/kinds.ttrp", kinds("closed_list.order_remark_types", "text"))
                },
                Row("the result of a workflow is typed by a list", "order_remark_types", listOf("workflow kinds")) {
                    write("hartland/workflows/kinds.ttrp", kinds("text", "closed_list.order_remark_types"))
                },
            )

        // One build each: the command builds the project, and an error in a text ends it.
        for ((form, row) in listOf("TTR", "YAML").flatMap { form -> rows.map { form to it } }) {
            "${row.what}: the impact has it, with the pieces in $form" {
                ModelProject.with {
                    row.change(this)
                    if (form == "YAML") yaml().size shouldBeGreaterThan 10
                    val r = run("impact", row.piece, "--project", "$root")
                    r.ends(0)
                    val lines = r.stdout.lines()
                    for (u in row.users) {
                        withClue("$u in ${r.output}") {
                            lines.any { it == "  $u" || it.startsWith("  $u ") } shouldBe
                                true
                        }
                    }
                    withClue(r.output) { lines.filter { it.startsWith("  ") }.distinct().size shouldBe lines.size - 2 }
                }
            }
        }

        // ---- what the command does not look at ----

        "a shared query that nothing names is a piece without a user" {
            ModelProject.with {
                stacked("large_invoice", "er.entity.open_invoice")
                val r = run("impact", "large_invoices", "--project", "$root")
                r.ends(0)
                r.output shouldContain "context large_invoices is used by no piece"
            }
        }

        "a program and a query over tables are not looked into: said where they may read the shared query" {
            ModelProject.with {
                program()
                change(
                    "hartland/queries/order_block.ttrm",
                    "from erp.order_block",
                    "from erp.order_block join open_invoice on true",
                )
                val r = run("impact", "open_invoices", "--project", "$root")
                r.ends(0)
                r.stderr shouldContain "passed over: program p.ttrp"
                r.stderr shouldContain "passed over: operation read_order_block"
                r.stdout shouldNotContain "p.ttrp"
                val other = run("impact", "block_state", "--project", "$root")
                other.stderr shouldNotContain "passed over"
            }
        }

        "a query over tables with the entity's name in its text as a mere word: said, for it may be a table's" {
            ModelProject.with {
                write(
                    "hartland/model/debts.ttrm",
                    "package hartland.model\nmodel query\n\ndef query large_debts { description: \"Debts.\", " +
                        "language: SQL, sourceText: \"select i.customer from erp.open_invoice i\" }\n",
                )
                write(
                    "hartland/model/debt.ttrm",
                    "package hartland.model\nmodel er\n\ndef entity large_debt { description: \"One of them.\", " +
                        "binding: { target: { query: db.query.large_debts } }, " +
                        "attributes: [def attribute customer { type: int, isKey: true }] }\n",
                )
                val others = "hartland/model/others.ttrm"
                write(others, Files.readString(root.resolve("hartland/model/debts.ttrm")))
                change(others, "large_debts", "other_debts")
                change(others, "erp.open_invoice i", "erp.invoice i")
                write("hartland/model/other.ttrm", Files.readString(root.resolve("hartland/model/debt.ttrm")))
                change("hartland/model/other.ttrm", "entity large_debt", "entity other_debt")
                change("hartland/model/other.ttrm", "query.large_debts", "query.other_debts")
                val r = run("impact", "open_invoices", "--project", "$root")
                r.ends(0)
                r.stderr shouldNotContain "other_debts"
                r.stderr shouldContain "passed over: context large_debts"
                r.stdout shouldNotContain "large_debts"
                run("impact", "block_state", "--project", "$root").stderr shouldNotContain "large_debts"
            }
        }

        "a shared query that cannot be read and that no recipe reads: said, for what it reads is not known" {
            ModelProject.with {
                stacked("large_invoice", "er.entity.nowhere")
                val r = run("impact", "open_invoices", "--project", "$root")
                r.ends(0)
                r.stderr shouldContain "passed over: the query `large_invoices` cannot be read"
            }
        }

        "a schema of the model that is typed by a list is refused where a workflow is asked with it" {
            ModelProject.with {
                append(
                    operations,
                    "def schema kind_in { columns: [def column kind { type: closed_list.order_remark_types }] }",
                )
                write(
                    "hartland/workflows/kinds.ttrp",
                    kinds("text", "text").replace("def schema kind_in  { kind: text }", ""),
                )
                val r = run("check", "$root")
                r.ends(1)
                r.output shouldContain "kind_in"
            }
        }

        "a program without a connection for its engine is an error in words" {
            ModelProject.with {
                write(
                    "hartland/programs/p.ttrp",
                    """
                    uses world "hartland.worlds.hero"
                    import hartland.model.*
                    container c target erp ${text}sql
                        select i.invoice_id from er.entity.open_invoice i
                    $text
                    c -> display(d)
                    """.trimIndent(),
                )
                for (command in listOf(
                    listOf("check", "$root"),
                    listOf("impact", "block_state", "--project", "$root"),
                )) {
                    val r = run(*command.toTypedArray())
                    r.ends(1)
                    r.output shouldContain "no connection bound"
                    r.output shouldContain "p.ttrp"
                }
            }
        }

        "a world names a workflow and a recipe: said, and no piece" {
            ModelProject.with {
                val r = run("impact", "release_blocked_order", "--project", "$root")
                r.ends(0)
                r.stderr shouldContain "passed over: the world `hero` names it in 1 grant and 1 deployment"
                r.stdout shouldNotContain "hero"
                run("impact", "still_blocked", "--project", "$root").stderr shouldNotContain "passed over"
                change(
                    ModelProject.WORLD,
                    "    def deployment release_blocked_order {",
                    "    def deployment stock { recipe: release_stock_block, run_as: author }\n" +
                        "    def deployment release_blocked_order {",
                )
                run("impact", "release_stock_block", "--project", "$root").stderr shouldContain
                    "passed over: the world `hero` names it in 1 deployment"
                run("impact", "release_blocked_order", "--project", "$root").stderr shouldContain
                    "names it in 1 grant and 1 deployment"
            }
        }

        "a query over tables, a parameter, a schema and an entity are no pieces, and are said to be none" {
            ModelProject.with {
                for ((name, what) in listOf(
                    "order_block_type" to "a query over tables",
                    "invoice_tolerance" to "a parameter",
                    "block_key" to "a schema",
                    "open_invoice" to "an entity",
                    "hero" to "a world",
                )) {
                    val r = run("impact", name, "--project", "$root")
                    r.ends(2)
                    r.output shouldContain "`$name` is $what"
                }
            }
        }

        "a text that is passed over is said, for a user may be in it" {
            ModelProject.with {
                val away = Files.createDirectories(root.resolveSibling("away")).resolve("still_blocked.ttrp")
                val here = root.resolve("hartland/recipes/linked.ttrp")
                Files.writeString(away, "recipe { }")
                Files.createSymbolicLink(here, away)
                val r = run("impact", "block_state", "--project", "$root", "--json")
                r.ends(0)
                r.stderr shouldContain "linked.ttrp"
                r.stderr shouldContain "not read"
                r.stdout.trim().first() shouldBe '{'
                r.stdout shouldContain "\"passedOver\""
            }
        }
    })

private fun kinds(
    request: String,
    result: String,
) = """
    uses world "hartland.worlds.hero"
    import hartland.*
    import hartland.automation.*

    def schema kind_in  { kind: $request }
    def schema kind_out { kind: $result }

    workflow kinds {
        request: kind_in
        result:  kind_out
        return { kind: request.kind }
    }
    """.trimIndent()
