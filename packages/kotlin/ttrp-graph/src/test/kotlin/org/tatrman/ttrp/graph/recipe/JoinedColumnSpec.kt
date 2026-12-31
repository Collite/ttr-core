// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/**
 * Entities that are joined and have columns of one name and of different types. A column that says whose it is has the
 * type of that one, wherever it stands in the join; one that does not say it is refused, unless the join makes the
 * two equal.
 */
class JoinedColumnSpec :
    StringSpec({
        fun entity(
            name: String,
            code: String,
            codeType: String,
            amount: String,
            key: String = "order_number",
        ): String {
            fun attribute(
                attribute: String,
                type: String,
            ) = "def attribute $attribute { type: $type${if (attribute == key) ", isKey: true" else ""} }"
            return "def query rows_of_$name { description: \"Rows for a join.\", sourceText: \"\"\"sql\n" +
                "SELECT invoice.order_number, $code AS code, invoice.amount AS amount, invoice.customer AS day\n" +
                "FROM invoice\n\"\"\" }\n" +
                "def entity $name {\n  binding: { target: { query: er.query.rows_of_$name } },\n  attributes: [ " +
                listOf(
                    attribute("order_number", "int"),
                    attribute("code", codeType),
                    attribute("amount", amount),
                    attribute("day", "int"),
                ).joinToString(",\n  ") + " ]\n}\n"
        }

        // `code` is a text, a whole number or a time of day; only the `day` of `named_number` leads to the calendar.
        val entities =
            "package hartland\nmodel er\n\n" +
                entity("named_text", "invoice.status", "text", "{ type: decimal, length: 12, precision: 2 }") +
                entity(
                    "named_number",
                    "invoice.customer",
                    "int",
                    "{ type: decimal, length: 14, precision: 4 }",
                    key = "code",
                ) +
                entity("named_time", "invoice.due", "time", "{ type: decimal, length: 12, precision: 2 }") +
                "def relation named_number_day { from: er.entity.named_number, to: er.entity.date_dim, " +
                "cardinality: { from: \"0..*\", to: \"1\" }, " +
                "join: [{ from: er.entity.named_number.day, to: er.entity.date_dim.sk }] }\n" +
                "def query owed_by_codes { description: \"What is owed per code.\", sourceText: \"\"\"sql\n" +
                "SELECT invoice.customer AS code, invoice.amount AS owed FROM invoice\n\"\"\" }\n" +
                "def entity owed_by_code { binding: { target: { query: er.query.owed_by_codes } }, attributes: [ " +
                "def attribute code { type: int, isKey: true }, def attribute owed { type: int } ] }\n"

        val schemas =
            """
            package hartland.automation
            model automation

            def schema owed_by_number { columns: [def column code { type: int }, def column owed { type: int }] }
            def schema owed_by_text { columns: [def column code { type: text }, def column owed { type: int }] }
            """.trimIndent() + "\n"

        val rules =
            """
            def schema owed_row { owed: int }
            rules takes_number(code: int) { if code > 100 then keep else release }
            rules takes_text(code: text) { if code = "x" then keep else release }
            rules takes_rows(rows: set of owed_row) { if sum(rows.owed) > 100 then keep else release }
            """.trimIndent() + "\n"

        val pipeline by lazy {
            val dir = Files.createTempDirectory("recipes-with-joins")
            RecipeFixtures.root
                .resolve("model")
                .toFile()
                .copyRecursively(dir.resolve("model").toFile())
            Files.writeString(dir.resolve("model/hartland/er/joined.ttrm"), entities)
            Files.writeString(dir.resolve("model/hartland/automation/joined.ttrm"), schemas)
            Files.writeString(dir.resolve("rule_sets.ttrp"), rules)
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }

        /** What the build says of a recipe with these [candidates], decided by the rule set of [call]. */
        fun said(
            candidates: String,
            call: String,
            key: String = "named_text.order_number",
            context: String = "",
        ): List<TtrpDiagnostic> =
            RecipeFixtures.findings(
                pipeline.plan(
                    """
                    uses world "hartland.worlds.demo"
                    import hartland.*
                    import hartland.automation.*
                    recipe {
                        key: $key
                        as of: now
                        candidates placed(out orders) target erp $candidates
                        $context
                        decision verdict(in orders${if (context.isEmpty()) "" else ", in owed"}) { rules $call }
                    }
                    """.trimIndent(),
                    "joined.ttrp",
                ),
            )

        val tables = mapOf('t' to "named_text", 'n' to "named_number", 'o' to "order", 'm' to "named_time")

        /** The [columns] of the tables whose letters [order] gives, each joined to the first by the order's number. */
        fun sql(
            columns: String,
            order: String,
        ): String {
            val from =
                order.drop(1).fold("er.entity.${tables[order.first()]} ${order.first()}") { text, a ->
                    "$text JOIN er.entity.${tables[a]} $a ON $a.order_number = ${order.first()}.order_number"
                }
            return "\"\"\"sql\nSELECT $columns\nFROM $from\n\"\"\""
        }

        // In the last four `n` is no side of the last join by itself: it is joined before, or it stands first of three.
        val orders = listOf("tn", "nt", "otn", "ton", "tno", "nto", "ont", "not")

        "a column has the type of the table that it names, in every place of a join" {
            for (order in orders) {
                for ((column, fits, refused) in listOf(
                    Triple("n.code", "takes_number", "takes_text"),
                    Triple("t.code", "takes_text", "takes_number"),
                )) {
                    withClue("$column of $order") {
                        val candidates = sql("t.order_number, $column", order)
                        said(candidates, "$fits(code: orders.code)").map { it.message }.shouldBeEmpty()
                        said(candidates, "$refused(code: orders.code)").single().id shouldBe TtrpDiagnosticId.REC_103
                    }
                }
            }
        }

        "a grouped column has the type of the table that it names" {
            for (order in orders) {
                for ((column, fits, refused) in listOf(
                    Triple("n.code", "takes_number", "takes_text"),
                    Triple("t.code", "takes_text", "takes_number"),
                )) {
                    withClue("$column of $order") {
                        val candidates =
                            sql("t.order_number, $column", order).removeSuffix("\"\"\"") +
                                "GROUP BY t.order_number, $column\n\"\"\""
                        said(candidates, "$fits(code: orders.code)").map { it.message }.shouldBeEmpty()
                        said(candidates, "$refused(code: orders.code)").single().id shouldBe TtrpDiagnosticId.REC_103
                    }
                }
            }
        }

        "a computed value is computed from the column that it names" {
            for (order in orders) {
                withClue(order) {
                    said(sql("t.order_number, n.code + 1 AS code", order), "takes_number(code: orders.code)")
                        .map { it.message }
                        .shouldBeEmpty()
                    said(sql("t.order_number, coalesce(t.code, '-') AS code", order), "takes_text(code: orders.code)")
                        .map { it.message }
                        .shouldBeEmpty()
                }
            }
        }

        "a shared context is bound to the column that is named" {
            val owed = "context owed(in orders, out rows) query owed_by_codes per code"
            for (order in orders) {
                withClue(order) {
                    said(sql("t.order_number, n.code", order), "takes_rows(rows: owed)", context = owed)
                        .map { it.message }
                        .shouldBeEmpty()
                    said(sql("t.order_number, t.code", order), "takes_rows(rows: owed)", context = owed)
                        .single()
                        .id shouldBe TtrpDiagnosticId.REC_105
                }
            }
        }

        "a given context is compared with the key that is named" {
            for (order in orders) {
                withClue(order) {
                    fun given(schema: String) =
                        said(
                            sql("n.code", order),
                            "takes_rows(rows: owed)",
                            key = "named_number.code",
                            context = "context owed given schema $schema",
                        )
                    given("owed_by_number").map { it.message }.shouldBeEmpty()
                    given("owed_by_text").single().id shouldBe TtrpDiagnosticId.REC_106
                }
            }
        }

        "a key whose type no recipe takes is refused where it is the one that is named" {
            for (order in listOf("mn", "nm", "mno", "nmo")) {
                withClue(order) {
                    fun key(column: String) =
                        said(sql(column, order), "takes_number(code: orders.code)", key = "named_number.code")
                    key("n.code").map { it.message }.shouldBeEmpty()
                    val refused = key("m.code")
                    refused.map { it.id } shouldContain TtrpDiagnosticId.REC_004
                    refused.first { it.id == TtrpDiagnosticId.REC_004 }.message shouldContain "`time`"
                }
            }
        }

        // What a node after the join can call the two sides, and which type its `code` has.
        val texts = listOf("texts.code", "named_text.code")
        val numbers = listOf("numbers.code", "named_number.code")

        fun chain(
            right: String,
            value: String,
            between: String = "",
        ): String {
            val left = if (right == "numbers") "texts" else "numbers"
            return "{\n numbers = load(er.entity.named_number)\n texts = load(er.entity.named_text)\n" +
                " $left -> join(right: $right, kind: inner, on: left.order_number = right.order_number) " +
                "$between-> calc(chosen = $value) -> orders\n}"
        }

        fun chosen(
            candidates: String,
            type: String,
        ) = said(candidates, "takes_$type(code: orders.chosen)")

        "without SQL a side is named by its word, its variable or its entity, also after a filter" {
            for (between in listOf("", "-> filter(left.day > 0) ")) {
                for ((right, named) in mapOf(
                    "numbers" to mapOf("number" to numbers + "right.code", "text" to texts + "left.code"),
                    "texts" to mapOf("number" to numbers + "left.code", "text" to texts + "right.code"),
                )) {
                    for ((type, values) in named) {
                        val other = if (type == "number") "text" else "number"
                        for (value in values) {
                            withClue("$value, $right on the right $between") {
                                chosen(chain(right, value, between), type).map { it.message }.shouldBeEmpty()
                                chosen(chain(right, value, between), other).single().id shouldBe
                                    TtrpDiagnosticId.REC_103
                            }
                        }
                    }
                }
            }
        }

        "without SQL a chosen column is the one of the side that is named" {
            for ((right, number) in listOf("numbers" to "right", "texts" to "left")) {
                val text = if (number == "right") "left" else "right"

                fun by(side: String) =
                    chain(right, "0").replace("calc(chosen = 0)", "select(left.order_number, $side.code)")
                withClue("$right on the right") {
                    said(by(number), "takes_number(code: orders.code)").map { it.message }.shouldBeEmpty()
                    said(by(text), "takes_text(code: orders.code)").map { it.message }.shouldBeEmpty()
                    said(by(text), "takes_number(code: orders.code)").single().id shouldBe TtrpDiagnosticId.REC_103
                }
            }
        }

        "a column of both tables that does not say whose it is, is refused with both" {
            for (right in listOf("numbers", "texts")) {
                val refused = said(chain(right, "code"), "takes_number(code: orders.order_number)").single()
                refused.id shouldBe TtrpDiagnosticId.EXP_003
                refused.message shouldContain "`numbers`"
                refused.message shouldContain "`texts`"
            }
            val inSql = said(sql("t.order_number, code", "tn"), "takes_number(code: orders.order_number)").single()
            inSql.id shouldBe TtrpDiagnosticId.EXP_003
            inSql.message shouldContain "`named_text`"
            inSql.message shouldContain "`named_number`"
            val condition = sql("t.order_number, t.code", "tn").replace("ON", "ON day > 3 AND")
            said(condition, "takes_number(code: orders.order_number)").single().id shouldBe TtrpDiagnosticId.EXP_003
        }

        fun ids(candidates: String) =
            said(candidates, "takes_number(code: orders.order_number)").map { it.id }.distinct()

        /** Three tables with one `code` each, the last of them joined [on]. */
        fun three(
            then: String,
            on: String = "left.order_number = right.order_number",
        ) = "{\n numbers = load(er.entity.named_number)\n texts = load(er.entity.named_text)\n" +
            " times = load(er.entity.named_time)\n" +
            " numbers -> join(right: texts, kind: inner, on: left.order_number = right.order_number)" +
            " -> join(right: times, kind: inner, on: $on) -> $then -> orders\n}"

        "a word that fits two joined columns is refused with both, and one that fits one of them is read" {
            val inCondition = "left.order_number = right.order_number and left.day = right.day"
            for (candidates in listOf(
                three("calc(chosen = left.code)"),
                three("select(order_number, left.code)"),
                three("sort(left.code)"),
                three("calc(chosen = 0)", on = inCondition),
                "{\n numbers = load(er.entity.named_number)\n texts = load(er.entity.named_text)\n" +
                    " both = numbers -> join(right: texts, kind: inner, on: left.order_number = right.order_number)\n" +
                    " both -> calc(chosen = both.code) -> orders\n}",
            )) {
                withClue(candidates) {
                    val refused = said(candidates, "takes_number(code: orders.order_number)").single()
                    refused.id shouldBe TtrpDiagnosticId.EXP_003
                    refused.message shouldContain "`numbers`"
                    refused.message shouldContain "`texts`"
                }
            }
            for (word in listOf("numbers", "named_number")) {
                chosen(three("calc(chosen = $word.code)"), "number").map { it.message }.shouldBeEmpty()
            }
            chosen(three("calc(chosen = texts.code)"), "text").map { it.message }.shouldBeEmpty()
            ids(three("calc(chosen = 0)", on = inCondition.replace("left.day", "numbers.day"))).shouldBeEmpty()
            ids(three("filter(left.order_number > 0) -> calc(chosen = 0)")).shouldBeEmpty()
        }

        "a word whose table has no such column is refused, and the name alone is not read" {
            // `customer` is a column of the order alone, `code` one of both others.
            val inSql =
                said(sql("t.order_number, t.customer", "to"), "takes_number(code: orders.order_number)").single()
            inSql.id shouldBe TtrpDiagnosticId.EXP_005
            inSql.message shouldContain "`named_text`"
            inSql.message shouldContain "`order`"
            ids(sql("t.order_number, o.customer", "to")).shouldBeEmpty()
            ids(sql("t.order_number", "to").replace("ON", "ON t.customer > 3 AND")) shouldBe
                listOf(TtrpDiagnosticId.EXP_005)
            ids(sql("t.order_number", "ton").replace("ON n.", "ON t.customer > 3 AND n.")) shouldBe
                listOf(TtrpDiagnosticId.EXP_005)
            ids(sql("t.order_number", "to").removeSuffix("\"\"\"") + "WHERE t.customer > 3\n\"\"\"") shouldBe
                listOf(TtrpDiagnosticId.EXP_005)
            ids(chain("numbers", "txets.code")) shouldBe listOf(TtrpDiagnosticId.EXP_005)
        }

        "a WITH over a join is read by its alias, and a computed value by the word of its row" {
            for (order in orders) {
                val joined = sql("t.order_number, n.code", order).removePrefix("\"\"\"sql\n").removeSuffix("\n\"\"\"")
                val candidates =
                    "\"\"\"sql\nWITH j AS ($joined)\n" +
                        "SELECT q.order_number, q.code FROM j q WHERE q.code > 0\n\"\"\""
                withClue(order) {
                    said(candidates, "takes_number(code: orders.code)").map { it.message }.shouldBeEmpty()
                }
            }
            val value = chain("numbers", "left.extra", "-> calc(extra = 1) ")
            chosen(value, "number").map { it.message }.shouldBeEmpty()
        }

        "the `per:` of a `latest` says whose it is, and its `by:` need not" {
            fun latest(per: String) = chain("numbers", "0", "-> latest(by: day, per: $per) ")
            ids(latest("code")) shouldBe listOf(TtrpDiagnosticId.EXP_003)
            for (per in listOf("order_number", "right.code", "left.code", "texts.code")) {
                withClue(per) { ids(latest(per)).shouldBeEmpty() }
            }
        }

        "the column that the tables are joined by needs no table, but after a right or a full join it does" {
            fun joined(kind: String) =
                chain("numbers", "order_number").replace("kind: inner", "kind: $kind")

            fun undecided(candidates: String) =
                said(candidates, "takes_number(code: orders.order_number)").count { it.id == TtrpDiagnosticId.EXP_003 }
            undecided(joined("inner")) shouldBe 0
            undecided(joined("left")) shouldBe 0
            undecided(joined("right")) shouldBe 1
            undecided(joined("full")) shouldBe 1
            for (order in orders) {
                withClue(order) { undecided(sql("order_number, n.code", order)) shouldBe 0 }
            }
        }

        "a whole number is a date where the attribute that is named leads to the calendar" {
            for ((right, dated, other) in listOf(
                Triple("numbers", "right.day", "left.day"),
                Triple("texts", "left.day", "right.day"),
            )) {
                withClue("$right on the right") {
                    chosen(chain(right, "age(since: $dated)"), "number").map { it.message }.shouldBeEmpty()
                    chosen(chain(right, "age(since: $other)"), "number").map { it.id } shouldBe
                        listOf(TtrpDiagnosticId.TYP_001)
                }
                withClue("$right on the right, in the condition of the join") {
                    fun joinedBy(day: String) =
                        chain(right, "numbers.code").replace(
                            "= right.order_number)",
                            "= right.order_number and age(since: $day) > 3)",
                        )
                    chosen(joinedBy(dated), "number").map { it.message }.shouldBeEmpty()
                    chosen(joinedBy(other), "number").map { it.id } shouldBe listOf(TtrpDiagnosticId.TYP_001)
                }
            }
        }
    })
