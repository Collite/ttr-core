// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

/** What a text calls a table: a variable, an input, or a port of one. Any other name is refused, with its place. */
class TableNamesSpec :
    FunSpec({
        // The variable has the name of the last part of `erp.accounts`, which is another table.
        val loads =
            "accounts = load(files.sales_2026, schema: sales_csv) -> filter(region = \"eu\")\n" +
                "b = branch(accounts, amount > 1)\n"
        val on = "kind: inner, on: left.region = right.region"
        val before = "container other(out x) target polars {\n    x = load(files.sales_2026, schema: sales_csv)\n}\n"

        fun said(
            body: String,
            target: String = "polars",
            after: String = "",
        ): List<TtrpDiagnostic> =
            ResolutionFixtures
                .checker()
                .check("${before}container c(in i, out o) target $target $body\n$after", "names.ttrp")
                .errors
                .filter { it.id == TtrpDiagnosticId.RES_001 }

        fun flow(
            body: String,
            target: String = "polars",
        ) = said("{\n$loads$body\n}", target)

        test("a variable, an input and a port of a variable are tables") {
            val texts =
                listOf(
                    "i -> join(right: accounts, $on) -> o",
                    "join(left: b.true, right: b.false, $on) -> o",
                    "filter(accounts, amount > 1) -> o",
                    "aggregate(accounts) { n = count(*) } -> o",
                    "union(i, accounts, b.true) -> o",
                    "b.true -> filter(amount > 1) -> o",
                    "i -> join(right: load(erp.accounts), $on) -> o",
                )
            assertSoftly { for (text in texts) withClue(text) { flow(text).shouldBeEmpty() } }
        }

        test("a full name in the brackets or at the start is refused once, on each engine") {
            val told = "`erp.accounts` is not loaded here" to "load it first: write `load(erp.accounts)` here"
            val texts =
                listOf(
                    "i -> join(right: erp.accounts, $on) -> o",
                    "join(left: erp.accounts, right: i, $on) -> o",
                    "filter(erp.accounts, amount > 1) -> o",
                    "select(erp.accounts, region) -> o",
                    "sort(erp.accounts, amount) -> o",
                    "aggregate(erp.accounts) { n = count(*) } -> o",
                    "distinct(erp.accounts) -> o",
                    "limit(erp.accounts, 5) -> o",
                    "branch(erp.accounts, amount > 1)",
                    "union(i, erp.accounts) -> o",
                    "i -> union(erp.accounts) -> o",
                    "erp.accounts -> filter(amount > 1) -> o",
                )
            assertSoftly {
                for (target in listOf("polars", "erp_pg")) {
                    for (text in texts) {
                        withClue("$target: $text") {
                            flow(text, target).map { it.message to it.suggestedAlternative } shouldBe listOf(told)
                        }
                    }
                }
            }
        }

        test("what is no table is told with what to write") {
            val inBrackets = "begin the chain with a table, or name it in the brackets"
            val texts =
                mapOf(
                    "nowhere -> select(region, amount) -> o" to
                        (
                            "`nowhere` is no variable and no input here" to
                                "load the table under this name, or take it in through an input: `in nowhere`"
                        ),
                    "i -> join(right: b.maybe, $on) -> o" to
                        ("`b` has no output `maybe`" to "its outputs are `true`, `false`, `rejects`"),
                    "b.maybe -> filter(amount > 1) -> o" to
                        ("`b` has no output `maybe`" to "its outputs are `true`, `false`, `rejects`"),
                    "i -> join(right: other, $on) -> o" to
                        ("`other` is another container" to "take its rows in through an input: `in other`"),
                    "i -> join($on) -> o" to ("`join` has no right table" to inBrackets),
                    "filter(amount > 1) -> o" to ("`filter` has no table to read" to inBrackets),
                )
            assertSoftly {
                for ((text, told) in texts) {
                    withClue(text) { flow(text).map { it.message to it.suggestedAlternative } shouldBe listOf(told) }
                }
            }
        }

        test("a chain ends in an output of its container, and an arrow gives nothing a name") {
            fun no(name: String) =
                "`$name` is no output of `c`" to "its outputs are `o`; to name a value, begin with it: `$name = …`"
            val texts =
                mapOf(
                    // The output `o` would have the rows of the last variable, without the filter.
                    "accounts -> filter(amount > 1) -> oo" to listOf(no("oo")),
                    "accounts -> filter(amount > 1) -> b" to listOf(no("b")),
                    "accounts -> filter(amount > 1) -> kept\nkept -> select(region) -> o" to
                        listOf(
                            no("kept"),
                            "`kept` is no variable and no input here" to
                                "load the table under this name, or take it in through an input: `in kept`",
                        ),
                    // An operation without its brackets is read as a name.
                    "accounts -> distinct -> o" to
                        listOf("`distinct` stands here without its brackets" to "write `distinct(…)`"),
                )
            assertSoftly {
                for ((text, told) in texts) {
                    withClue(text) { flow(text).map { it.message to it.suggestedAlternative } shouldBe told }
                }
                flow("kept = accounts -> filter(amount > 1)\nkept -> select(region) -> o").shouldBeEmpty()
            }
        }

        test("a chain does not lead into another container; that is written beside them") {
            flow("accounts -> other.x").map { it.message to it.suggestedAlternative } shouldBe
                listOf(
                    "`other.x` is no output of `c`" to
                        "its outputs are `o`; beside the containers write `c.o -> other.x`",
                )
        }

        test("the place is that of the name") {
            val at = flow("i -> join(right: erp.accounts, $on) -> o").single().location
            at.line shouldBe 7
            at.column shouldBe "i -> join(".length
        }

        test("an output that nobody names has the last value, and that is no error") {
            val texts =
                listOf(
                    "accounts -> filter(amount > 1)",
                    "kept = accounts -> filter(amount > 1)",
                    "kept = accounts -> filter(amount > 1)\nkept",
                )
            assertSoftly { for (text in texts) withClue(text) { flow(text).shouldBeEmpty() } }
        }

        test("the program's level names containers, and what it has assigned") {
            fun level(text: String) = said("{\n    i -> o\n}", after = "$text\n").map { it.message }
            assertSoftly {
                level("other -> c.i\nx = c.o -> filter(amount > 1)\nx -> store(files.out)").shouldBeEmpty()
                level("nowhere -> c.i") shouldBe listOf("`nowhere` is no variable and no container here")
                level("other -> nowhere.i") shouldBe listOf("`nowhere.i` is no container here")
                level("c.o -> filter(amount > 1) -> kept\nkept -> store(files.out)") shouldBe
                    listOf("`kept` is no container here", "`kept` is no variable and no container here")
                level("c.o -> display") shouldBe listOf("`display` stands here without its brackets")
            }
        }

        test("a name of one container is none in another") {
            val taken = "\ncontainer d(out o) target polars {\n    x -> filter(amount > 1) -> o\n}\nother -> c.i"
            said("{\n    i -> o\n}", after = taken).map { it.message } shouldBe
                listOf("`x` is no variable and no input here")
        }

        test("a text that runs as it is written may name a table of its database") {
            val text = "\"\"\"sql\nSELECT a.region FROM somewhere a JOIN elsewhere b ON b.region = a.region\n\"\"\""
            said(text, "erp_pg").shouldBeEmpty()
        }

        test("a SQL text for Polars is told to write the full name, for it has no `load`") {
            val text = "\"\"\"sql\nSELECT a.region FROM somewhere a\n\"\"\""
            said(text).map { it.message to it.suggestedAlternative } shouldBe
                listOf(
                    "`somewhere` is no variable and no input here" to
                        "write the full name of the table, such as `er.entity.order`, " +
                        "or take it in through an input: `in somewhere`",
                )
        }

        test("a load with its schema stands in the brackets, and nowhere inside a condition") {
            val load = "load(files.sales_2026, schema: sales_csv)"

            fun errors(body: String) =
                ResolutionFixtures
                    .checker()
                    .check("container c(in i, out o) target polars {\n$body\n}\n", "names.ttrp")
                    .errors
                    .map { it.message }
            assertSoftly {
                for (text in listOf("i -> join(right: $load, $on) -> o", "i -> union($load) -> o")) {
                    withClue(text) { errors(text).shouldBeEmpty() }
                }
                errors("i -> union(load(files.sales_2026)) -> o").size shouldBe 1
                // It is no function, and the way out is told with its place.
                errors("i -> filter(amount > $load) -> o") shouldContainExactlyInAnyOrder
                    listOf("`load` stands inside `filter`", "unknown function `load`")
            }
        }
    })
