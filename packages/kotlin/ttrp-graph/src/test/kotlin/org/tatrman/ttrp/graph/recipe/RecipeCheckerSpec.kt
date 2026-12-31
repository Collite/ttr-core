// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

/**
 * AU-core-P1 · S1.1 + S1.2 (AU contracts §4): the four `17` recipes check clean against the hartland model, and
 * every negative fixture fires exactly its id, naming the offending element.
 */
class RecipeCheckerSpec :
    StringSpec({
        fun ids(name: String) = RecipeFixtures.findings(RecipeFixtures.negative(name)).map { it.id }

        fun message(name: String) =
            RecipeFixtures.findings(RecipeFixtures.negative(name)).joinToString("\n") { it.message }

        for (f in RecipeFixtures.SEVENTEEN) {
            "the `17` recipe $f checks clean — no error, no warning" {
                val r = RecipeFixtures.sharedRecipe(f)
                RecipeFixtures
                    .findings(
                        r,
                    ).map { "${it.id.id} ${it.location.line}:${it.location.column} ${it.message}" }
                    .shouldBeEmpty()
                // AU-core-P2: a checked recipe compiles — the plan is whole, nothing said
                r.diagnostics.shouldBeEmpty()
                r.ok shouldBe true
                r.recipe!!.mode shouldBe RecipeMode.PER_CANDIDATE
            }
        }

        "the positive controls check clean" {
            for (f in listOf("base-order.ttrp", "base-line.ttrp")) {
                RecipeFixtures.findings(RecipeFixtures.fixture(f)).shouldBeEmpty()
            }
        }

        "REC-000 — the role wiring: a port nothing feeds, a missing candidates island, no actions" {
            val r =
                RecipeFixtures.inline(
                    """
                    key: order.order_number
                    candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                    context c(in nowhere, out rows) target erp { nowhere -> rows }
                    decision v(in orders) { orders -> switch { go: value > 0  because: "x" } }
                    """,
                )
            RecipeFixtures.findings(r).map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.REC_000)
            RecipeFixtures.findings(r).single().message shouldContain "`c` reads `nowhere`"

            val bare =
                RecipeFixtures.inline(
                    """
                    key: order.order_number
                    context c(out rows) target erp { load(er.entity.order) -> rows }
                    """,
                )
            RecipeFixtures.findings(bare).map { it.message }.let { msgs ->
                msgs.any { "no `candidates` island" in it } shouldBe true
            }
        }

        "REC-004 — the candidates do not project the key" {
            // The two joins of what follows name the key as a column of the candidates, too.
            ids("rec-004-no-key.ttrp") shouldContainExactly
                listOf(TtrpDiagnosticId.REC_004, TtrpDiagnosticId.EXP_005, TtrpDiagnosticId.EXP_005)
        }

        "REC-005 — the candidates filter on the key" {
            // a program on `port: key` binds the key, so the filter is the only finding
            RecipeFixtures.negativeWithPrograms("rec-005-key-filter.ttrp").map { it.id } shouldContainExactly
                listOf(TtrpDiagnosticId.REC_005)
        }

        "REC-010 — a set-level context without a window: a warning, an error under an on-event program" {
            val warn = RecipeFixtures.findings(RecipeFixtures.negative("rec-010-self-join.ttrp")).single()
            warn.id shouldBe TtrpDiagnosticId.REC_010
            warn.severity shouldBe Severity.WARNING
            warn.message shouldContain "context `siblings`"
            warn.message shouldContain "not on the key"
            val error = RecipeFixtures.negativeWithPrograms("rec-010-event.ttrp").single()
            error.severity shouldBe Severity.ERROR
            error.message shouldContain "program `probe_event_setlevel` runs it per event"
        }

        "REC-010 — a window grouping by a column its rows lack" {
            ids("window-by-missing.ttrp") shouldContainExactly listOf(TtrpDiagnosticId.REC_010)
            message("window-by-missing.ttrp") shouldContain "`by: warehouse`"
        }

        "REC-011 — a daily batch program over a weekly window" {
            val d = RecipeFixtures.negativeWithPrograms("rec-011-batch-scope.ttrp").single()
            d.id shouldBe TtrpDiagnosticId.REC_011
            d.message shouldContain "`probe_keys_batch`"
        }

        "REC-012 — `port: key` on a set-level recipe" {
            val d = RecipeFixtures.negativeWithPrograms("rec-012-port-key-on-set-level.ttrp").single()
            d.id shouldBe TtrpDiagnosticId.REC_012
            d.message shouldContain "program `probe_key`"
        }

        "REC-020 — a `:name` nothing binds" {
            ids("rec-020-unbound-param.ttrp") shouldContainExactly listOf(TtrpDiagnosticId.REC_020)
            message("rec-020-unbound-param.ttrp") shouldContain "`:limit`"
        }

        "REC-021 — an unknown `def parameter` (error), an unused one (warning)" {
            ids("rec-021-unknown-param.ttrp") shouldContainExactly listOf(TtrpDiagnosticId.REC_021)
            message("rec-021-unknown-param.ttrp") shouldContain "`nonesuch` is no `def parameter`"
            val unused = RecipeFixtures.findings(RecipeFixtures.negative("rec-021-unused-param.ttrp")).single()
            unused.id shouldBe TtrpDiagnosticId.REC_021
            unused.severity shouldBe Severity.WARNING
            unused.message shouldContain "`tolerance`"
        }

        "REC-060 / REC-070 — parse-time: an island that writes, a decision with an island of its own" {
            RecipeFixtures.negative("rec-060-dml.ttrp").diagnostics.map { it.id } shouldContainExactly
                listOf(TtrpDiagnosticId.SQL_001, TtrpDiagnosticId.REC_060)
            RecipeFixtures.negative("rec-070-fragment-decision.ttrp").diagnostics.map { it.id } shouldContainExactly
                listOf(TtrpDiagnosticId.REC_070)
        }
    })
