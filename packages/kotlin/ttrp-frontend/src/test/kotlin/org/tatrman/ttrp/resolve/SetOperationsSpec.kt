// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

/** Where a union, an intersect and an except can stand, and that a step after an arrow keeps the table before it. */
class SetOperationsSpec :
    FunSpec({
        val q = "\"\"\""

        fun said(
            body: String,
            target: String = "polars",
        ): List<TtrpDiagnostic> =
            ResolutionFixtures
                .checker()
                .check("container c(in a, in b, in d, out o) target $target $body\n", "sets.ttrp")
                .errors
                .filter { it.id in CHECKED }

        fun flow(text: String) = "{\n    $text\n}"

        fun told(found: List<TtrpDiagnostic>) = found.map { it.message to it.suggestedAlternative }

        test("on a database each of them is refused, with its place and the word that SQL has for it") {
            fun way(word: String) =
                "write this container in SQL with `$word`" +
                    if (word == "UNION ALL") ", or give it an engine of Polars" else ""
            val texts =
                mapOf(
                    flow("a -> union(b) -> o") to ("`union` does not run on `erp_pg`" to way("UNION ALL")),
                    flow("union(a, b) -> o") to ("`union` does not run on `erp_pg`" to way("UNION ALL")),
                    flow("a -> intersect(b) -> o") to ("`intersect` does not run on `erp_pg`" to way("INTERSECT")),
                    flow("except(left: a, right: b) -> o") to ("`except` does not run on `erp_pg`" to way("EXCEPT")),
                    "${q}ttrb\nAppend a with b.\nSend that to output o.\n$q" to
                        ("`union` does not run on `erp_pg`" to way("UNION ALL")),
                )
            assertSoftly {
                for ((text, words) in texts) {
                    withClue(text) { told(said(text, "erp_pg")) shouldBe listOf(words) }
                    withClue("$text on Polars") { said(text).shouldBeEmpty() }
                }
            }
            val at = said(flow("a -> union(b) -> o"), "erp_pg").single().location
            at.line shouldBe 2
            at.column shouldBe "    a -> ".length
        }

        test("a SQL text of a database may have them, for it runs as it is written") {
            said("${q}sql\nSELECT x.n FROM a x UNION ALL SELECT y.n FROM b y\n$q", "erp_pg").shouldBeEmpty()
        }

        test("a table before the arrow is in the union, and the brackets do not name it again") {
            val inFlow = "for its rows twice, `union(a, "
            assertSoftly {
                told(said(flow("a -> union(a, b) -> o"))) shouldBe
                    listOf(
                        "`a` is in this union already" to
                            "write `a -> union(b)` or `union(a, b)`; ${inFlow}a, b)`",
                    )
                told(said(flow("a -> union(b, d, a) -> o"))) shouldBe
                    listOf(
                        "`a` is in this union already" to
                            "write `a -> union(b, d)` or `union(a, b, d)`; ${inFlow}a, b, d)`",
                    )
                told(said(flow("a -> union(a) -> o"))) shouldBe
                    listOf("`a` is in this union already" to "${inFlow}a)`")
                told(said("${q}pandas\na.union(a, b)\n$q")) shouldBe
                    listOf(
                        "`a` is in this union already" to
                            "write `a.union(b)`; for its rows twice, give it a second name: `again = a`",
                    )
            }
        }

        test("the same table twice is no error where the text says it plainly") {
            assertSoftly {
                said(flow("union(a, a) -> o")).shouldBeEmpty()
                said(flow("a -> filter(n > 1) -> union(a) -> o")).shouldBeEmpty()
                said("${q}ttrb\nAppend a with a.\nSend that to output o.\n$q").shouldBeEmpty()
            }
        }

        test("a join after an arrow has its left table, and the brackets do not name another one") {
            val on = "kind: inner, on: left.n = right.n"
            val texts =
                mapOf(
                    "a -> join(left: b, right: d, $on) -> o" to
                        (
                            "`join` has a left table already: `a`" to
                                "write `a -> join(right: d)`, or without the arrow `join(left: b, right: d)`"
                        ),
                    "a -> filter(n > 1) -> join(left: b, right: d, $on) -> o" to
                        (
                            "`join` has a left table already: the rows before the arrow" to
                                "write `… -> join(right: d)`, or without the arrow `join(left: b, right: d)`"
                        ),
                )
            assertSoftly {
                for ((text, words) in texts) withClue(text) { told(said(flow(text))) shouldBe listOf(words) }
                said(flow("a -> join(left: a, right: d, $on) -> o")).shouldBeEmpty()
                said(flow("a -> join(right: d, $on) -> o")).shouldBeEmpty()
                said(flow("join(left: b, right: d, $on) -> o")).shouldBeEmpty()
            }
        }

        test("a load begins a chain, for it does not read what stands before an arrow") {
            val way =
                "begin a chain with the `load`; " +
                    "for the rows of both tables put it in the brackets of a `join` or a `union`"
            assertSoftly {
                told(said(flow("a -> load(erp.accounts) -> o"))) shouldBe listOf("`load` does not read `a`" to way)
                told(said(flow("a -> filter(n > 1) -> load(erp.accounts) -> o"))) shouldBe
                    listOf("`load` does not read the rows before the arrow" to way)
                said(flow("a -> union(load(erp.accounts)) -> o")).shouldBeEmpty()
                told(said(flow("a -> values() -> o"))) shouldBe
                    listOf("`values` does not read `a`" to "begin a chain with the `values`")
            }
        }

        test("the advice says `load(…)` where the author wrote one") {
            val on = "kind: inner, on: left.n = right.n"
            assertSoftly {
                told(said(flow("a -> union(a, load(erp.accounts)) -> o"))) shouldBe
                    listOf(
                        "`a` is in this union already" to
                            "write `a -> union(load(…))` or `union(a, load(…))`; " +
                            "for its rows twice, `union(a, a, load(…))`",
                    )
                told(said(flow("a -> join(left: b, right: load(erp.accounts), $on) -> o"))) shouldBe
                    listOf(
                        "`join` has a left table already: `a`" to
                            "write `a -> join(right: load(…))`, " +
                            "or without the arrow `join(left: b, right: load(…))`",
                    )
                // A variable may be called so.
                told(said(flow("_ld0 = b -> filter(n > 1)\n    a -> union(a, _ld0) -> o"))).single().second shouldBe
                    "write `a -> union(_ld0)` or `union(a, _ld0)`; for its rows twice, `union(a, a, _ld0)`"
            }
        }
    })

private val CHECKED = setOf(TtrpDiagnosticId.CAP_006, TtrpDiagnosticId.PRS_003, TtrpDiagnosticId.PRS_004)
