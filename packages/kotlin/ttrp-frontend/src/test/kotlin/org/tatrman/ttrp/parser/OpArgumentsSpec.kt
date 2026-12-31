// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.parser

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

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

        fun said(chain: String) = refused("container c(in a, in b, out o) target polars {\n    $chain -> o\n}\n")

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
