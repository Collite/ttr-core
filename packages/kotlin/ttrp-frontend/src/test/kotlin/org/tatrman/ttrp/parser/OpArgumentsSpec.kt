// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.parser

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.catalog.BuiltinCatalog

/** An argument that an operation does not read is refused, at its place. */
class OpArgumentsSpec :
    FunSpec({
        /** Each refusal with the text that it stands at. */
        fun refused(text: String): List<Pair<String, String>> =
            TtrpParser
                .parseString(text, "args.ttrp")
                .diagnostics
                .filter { it.id == TtrpDiagnosticId.PRS_014 }
                .map { it.message to text.substring(it.location.offsetStart, it.location.offsetEnd) }

        fun inFlow(chain: String) = "container c(in a, in b, out o) target polars {\n    $chain -> o\n}\n"

        fun said(chain: String) = refused(inFlow(chain))

        /** Every error, so that a text that does not parse is not taken for a right one. */
        fun anything(chain: String) = TtrpParser.parseString(inFlow(chain), "args.ttrp").diagnostics.map { it.render() }

        test("what was left out without a word is refused, with its place") {
            val texts =
                mapOf(
                    "a -> filter(n > 1, m > 2)" to ("`filter` does not read this" to "m > 2"),
                    "filter(a, n > 1, m > 2)" to ("`filter` does not read this" to "m > 2"),
                    "a -> filter(where: n > 1)" to ("`filter` does not read `where:`" to "where: n > 1"),
                    "a -> filter(b, n > 1)" to ("`filter` does not read this" to "n > 1"),
                    "a -> filter(n > 1) { x = 1 }" to ("`filter` does not read this" to "x = 1"),
                    "a -> branch(n > 1, m > 2)" to ("`branch` does not read this" to "m > 2"),
                    "a -> aggregate(b) { group by n  k = count(m) }" to ("`aggregate` does not read this" to "b"),
                    "a -> aggregate(by: n) { k = count(m) }" to ("`aggregate` does not read `by:`" to "by: n"),
                    "a -> calc { group by n  x = 1 }" to ("`calc` does not read this" to "group by n"),
                    "a -> join(b, on: left.n = right.n)" to ("`join` does not read this" to "b"),
                    "a -> join(right: b, how: left, on: left.n = right.n)" to
                        ("`join` does not read `how:`" to "how: left"),
                    "a -> join(right: b, kind: outer, on: left.n = right.n)" to
                        ("a join has no kind `outer`" to "kind: outer"),
                    "a -> join(right: b, kind: 'left', on: left.n = right.n)" to
                        ("a join has no kind this" to "kind: 'left'"),
                    "a -> join(right: b, on: left.n = right.n, on: left.m = right.m)" to
                        ("`join` has `on:` twice" to "on: left.m = right.m"),
                    "a -> union(b) { x = 1 }" to ("`union` does not read this" to "x = 1"),
                    "a -> sort(desc: n)" to ("`sort` does not read `desc:`" to "desc: n"),
                    "a -> select(x: n)" to ("`select` does not read `x:`" to "x: n"),
                    "a -> limit(5, 2)" to ("`limit` does not read this" to "2"),
                    "a -> limit(n)" to ("`limit` does not read this" to "n"),
                    "a -> limit(n: 5)" to ("`limit` does not read `n:`" to "n: 5"),
                    "a -> limit(5.5)" to ("`limit` does not read this" to "5.5"),
                    "load(files.x, files.y)" to ("`load` does not read this" to "files.y"),
                    "load(files.x, skip: 1)" to ("`load` does not read `skip:`" to "skip: 1"),
                    "a -> store(files.x, mode: n)" to ("`store` does not read `mode:`" to "mode: n"),
                    "a -> within(d, n, last: days(3))" to ("`within` does not read this" to "n"),
                )
            assertSoftly { for ((text, words) in texts) withClue(text) { said(text) shouldBe listOf(words) } }
        }

        test("a word that is no operation, and one that lacks what it works with, are refused") {
            val texts =
                mapOf(
                    "a -> fliter(n > 1)" to ("`fliter` is no operation" to "fliter(n > 1)"),
                    "a -> head(2)" to ("`head` is no operation" to "head(2)"),
                    "a -> filter()" to ("`filter` has no condition" to "filter()"),
                    "filter(a)" to ("`filter` has no condition" to "filter(a)"),
                    "a -> branch()" to ("`branch` has no condition" to "branch()"),
                    "a -> limit()" to ("`limit` has no number" to "limit()"),
                    "limit(a)" to ("`limit` has no number" to "limit(a)"),
                    "a -> select()" to ("`select` has no column" to "select()"),
                    "a -> project()" to ("`project` has no column" to "project()"),
                    "a -> sort()" to ("`sort` has no column" to "sort()"),
                    "a -> aggregate()" to ("`aggregate` has no value" to "aggregate()"),
                    "a -> calc()" to ("`calc` has no value" to "calc()"),
                    "a -> join(right: b)" to ("`join` has no `on:`" to "join(right: b)"),
                    "a -> join(right: b, kind: left)" to ("`join` has no `on:`" to "join(right: b, kind: left)"),
                )
            assertSoftly { for ((text, words) in texts) withClue(text) { said(text) shouldBe listOf(words) } }
            said("a -> join(right: b, kind: cross)").shouldBeEmpty()
        }

        test("a step inside another one is refused, wherever it stands") {
            val on = "on: left.n = right.n"
            val texts =
                mapOf(
                    "a -> union(filter(b, n > 1))" to ("`filter` stands inside `union`" to "filter(b, n > 1)"),
                    "union(a, limit(b, 5))" to ("`limit` stands inside `union`" to "limit(b, 5)"),
                    "a -> intersect(filter(b, n > 1))" to ("`filter` stands inside `intersect`" to "filter(b, n > 1)"),
                    "except(left: a, right: sort(b, n))" to ("`sort` stands inside `except`" to "sort(b, n)"),
                    "a -> join(right: filter(b, n > 1), $on)" to
                        ("`filter` stands inside `join`" to "filter(b, n > 1)"),
                    "join(left: limit(a, 5), right: b, $on)" to ("`limit` stands inside `join`" to "limit(a, 5)"),
                    "filter(filter(a, n > 1), m > 2)" to ("`filter` stands inside `filter`" to "filter(a, n > 1)"),
                    "aggregate(filter(a, n > 1)) { k = count(m) }" to
                        ("`filter` stands inside `aggregate`" to "filter(a, n > 1)"),
                    "a -> filter(n > 1 and limit(b, 5))" to ("`limit` stands inside `filter`" to "limit(b, 5)"),
                    "a -> filter(load(files.x))" to ("`load` stands inside `filter`" to "load(files.x)"),
                    "a -> aggregate { k = count(limit(b, 5)) }" to
                        ("`limit` stands inside `aggregate`" to "limit(b, 5)"),
                    "a -> calc(x = limit(b, 5))" to ("`limit` stands inside `calc`" to "limit(b, 5)"),
                    "a -> display(filter(b, n > 1))" to ("`filter` stands inside `display`" to "filter(b, n > 1)"),
                    "a -> union(load(filter(files.x, n > 1)))" to
                        ("`filter` stands inside `load`" to "filter(files.x, n > 1)"),
                )
            assertSoftly { for ((text, words) in texts) withClue(text) { said(text) shouldBe listOf(words) } }
        }

        test("a function, a column or a table with the name of a step is none") {
            val steps =
                listOf("load", "store", "display", "filter", "branch", "join", "aggregate", "calc", "union") +
                    listOf("intersect", "except", "sort", "select", "project", "limit", "latest", "within") +
                    listOf("distinct", "switch", "values", "pivot")
            assertSoftly {
                for (step in steps) {
                    withClue(step) {
                        // A function of this name would have to go on in a condition.
                        BuiltinCatalog.resolve(step).shouldBeEmpty()
                        anything("a -> filter($step > 5) -> sort($step) -> select(n, $step)").shouldBeEmpty()
                        anything("a -> calc(x = $step + 1) -> aggregate { k = sum($step) }").shouldBeEmpty()
                        anything("a -> union($step)").shouldBeEmpty()
                        anything("a -> join(right: $step, on: left.$step = right.n)").shouldBeEmpty()
                    }
                }
                val texts =
                    listOf(
                        "a -> filter(within(day, last: days(30)))",
                        "a -> filter(n > 1 and not within(day, from: :lo, to: :hi))",
                        "a -> calc(x = left(n, 3), y = rank(m))",
                        "a -> aggregate { k = count(distinct n) }",
                        "a -> aggregate { k = count(distinct (n)) }",
                    )
                for (text in texts) withClue(text) { anything(text).shouldBeEmpty() }
                said("a -> union(within(b, day, last: days(30)))") shouldBe
                    listOf("`within` stands inside `union`" to "within(b, day, last: days(30))")
            }
        }

        test("a `load` in the brackets reads what any other reads, and a table is a name") {
            val on = "on: left.n = right.n"
            val texts =
                mapOf(
                    "a -> union(load(files.x, files.y))" to ("`load` does not read this" to "files.y"),
                    "a -> join(right: load(files.x, files.y), $on)" to ("`load` does not read this" to "files.y"),
                    "filter(load(files.x, files.y), n > 1)" to ("`load` does not read this" to "files.y"),
                    "a -> union(b, 5)" to ("`union` does not read this" to "5"),
                    "a -> except(right: 5)" to ("`except` does not read this" to "right: 5"),
                    "a -> sort(relation r)" to ("`sort` does not read this" to "relation r"),
                )
            assertSoftly { for ((text, words) in texts) withClue(text) { said(text) shouldBe listOf(words) } }
            val right =
                listOf(
                    "a -> union(load(files.x))",
                    "a -> join(right: load(files.x, schema: s), $on)",
                    "filter(load(files.x), n > 1)",
                    "a -> except(b)",
                )
            assertSoftly { for (text in right) withClue(text) { said(text).shouldBeEmpty() } }
        }

        test("in a recipe an aggregate in the braces of a step that reads none is refused here") {
            val recipe =
                """
                recipe {
                    key: order.order_number
                    candidates orders(out rows) target erp {
                        load(er.entity.order) -> select(customer) { n = count(order_number) } -> rows
                    }
                    decision verdict(in orders) { orders -> switch { release: true } }
                }
                """.trimIndent()
            refused(recipe) shouldBe listOf("`select` does not read this" to "n = count(order_number)")
        }

        test("what another check tells is not told twice") {
            said("a -> sort(n) { k = sum(m) }").shouldBeEmpty()
            said("a -> within(d, 3)").shouldBeEmpty()
        }

        test("what an operation reads goes on") {
            val texts =
                listOf(
                    "a -> filter(n > 1 and m > 2)",
                    "filter(a, n > 1)",
                    "branch(a, n > 1)",
                    "a -> aggregate { group by n  k = count(m) }",
                    "a -> aggregate { group by n }",
                    "aggregate(a) { group by n  k = count(m) }",
                    "a -> calc(x = n + 1, y = 2)",
                    "a -> calc { x = n + 1 }",
                    "a -> join(right: b, kind: left, on: left.n = right.n)",
                    "a -> join(right: b, type: Semi, on: left.n = right.n)",
                    "join(left: a, right: b, on: relation orders_lines)",
                    "a -> union(b)",
                    "union(a, b)",
                    "a -> intersect(b)",
                    "except(left: a, right: b)",
                    "a -> sort(n, m)",
                    "a -> sort(by: n)",
                    "a -> sort(by: n, by: m)",
                    "a -> select(n, x = m + 1)",
                    "a -> project(n, x: m)",
                    "a -> limit(5)",
                    "limit(a, 5)",
                    "a -> distinct()",
                    "load(files.x, schema: s)",
                )
            assertSoftly { for (text in texts) withClue(text) { said(text).shouldBeEmpty() } }
        }

        test("a recipe's parts and its decision are read the same way") {
            val recipe =
                """
                recipe {
                    key: order.order_number
                    candidates orders(out rows) target erp { load(er.entity.order) -> filter(n > 1, m > 2) -> rows }
                    decision verdict(in orders) {
                        v = orders -> join(right: orders, how: left, on: left.n = right.n)
                        v -> switch { release: true }
                    }
                }
                """.trimIndent()
            refused(recipe) shouldBe
                listOf("`filter` does not read this" to "m > 2", "`join` does not read `how:`" to "how: left")
        }

        test("a sentence and a text of TTR-pandas are not the flow form") {
            val q = "\"\"\""
            val sentences = "${q}ttrb\nLoad a.\nJoin that with b on n is b.n.\n$q"
            for (body in listOf(sentences, "${q}pandas\na.sort(by: n)\n$q")) {
                refused("container c(in a, in b, out o) target polars $body\n").shouldBeEmpty()
            }
        }
    })
