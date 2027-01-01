// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.rules

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.ttrp.emit.GoldenSupport
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleSetChecker

/** The island's text. What it answers is the golden cases' (ttrp-conform, `ttrp test`); here, that it stays as reviewed. */
class RuleSetSqlSpec :
    StringSpec({

        fun ruleSet(
            text: String,
            name: String,
        ): CheckedRuleSet {
            val library = RuleSetChecker().check(listOf(TtrpParser.parseString(text, "$name.ttrp").document))
            library.diagnostics.map { it.render() } shouldBe emptyList()
            return library.ruleSets.getValue(name)
        }

        val overdue =
            """
            def schema invoice { open_amount: decimal(12,2) }
            rules overdue_invoice(overdue: set of invoice, tolerance: decimal(12,2)) {
                n    := count(overdue)
                owed := sum(overdue.open_amount)
                switch n; owed {
                    mode: first
                    case 0                : release because "no overdue invoice"
                    case > 0; null        : keep
                    case > 0; < tolerance : release because "owed {owed} is under the tolerance"
                    else                  : keep because "{n} overdue" set amount_owed := owed
                }
            }
            """.trimIndent()
        val candidates = RuleCandidates("orders", listOf("order_number"))
        val rows = RuleInputBinding.Rows("overdue_rows", listOf("order_number"), mapOf("open_amount" to "open_amount"))

        "a table over a set and a parameter" {
            GoldenSupport.assertMatchesGolden(
                RuleSetSql.lower(
                    ruleSet(overdue, "overdue_invoice"),
                    candidates,
                    mapOf("overdue" to rows, "tolerance" to RuleInputBinding.Value(":tolerance")),
                ),
                "rules/overdue_invoice.sql",
            )
        }

        "a context named as the statement's own names is not hidden by them" {
            for (name in listOf("s1", "S0")) {
                val from = RuleInputBinding.Rows(name, listOf("order_number"), mapOf("open_amount" to "open_amount"))
                val inputs = mapOf("overdue" to from, "tolerance" to RuleInputBinding.Value(":tolerance"))
                val sql = RuleSetSql.lower(ruleSet(overdue, "overdue_invoice"), candidates, inputs)
                sql shouldContain "$name r WHERE"
                sql shouldContain "s_1 AS MATERIALIZED"
                sql.contains(Regex("\\bs\\d+ AS MATERIALIZED")) shouldBe false
            }
        }

        "a rule set that uses another, with every row that matches" {
            val text =
                """
                rules risk(owed: int) { if owed > 100 then high because "{owed}" else low }
                rules order(owed: int) {
                    r := risk(owed: owed)
                    switch r; owed {
                        mode: all
                        case not("low"), null : ask because "{r.because}"
                        case -; [1..50)       : note
                        else                  : nothing
                    }
                }
                """.trimIndent()
            GoldenSupport.assertMatchesGolden(
                RuleSetSql.lower(ruleSet(text, "order"), candidates, mapOf("owed" to RuleInputBinding.Value(":owed"))),
                "rules/uses_another.sql",
            )
        }

        "an exclusive table counts the rows that match" {
            val text =
                """
                rules stock(missing: int) {
                    switch missing {
                        case <= 0, null : release
                        case > 0        : hand_over because "{missing} are missing"
                    }
                }
                """.trimIndent()
            val sql =
                RuleSetSql.lower(
                    ruleSet(text, "stock"),
                    candidates,
                    mapOf(
                        "missing" to RuleInputBinding.Value(":missing"),
                    ),
                )
            GoldenSupport.assertMatchesGolden(sql, "rules/exclusive.sql")
        }

        "a float is read by its 15 digits as each engine does it, and the approval of a rule set knows nothing of it" {
            val text =
                """
                rules amount(price: float, rate: float) {
                    total := round(price * rate, 2)
                    if total > 0 then yes because "{total}" else no
                }
                """.trimIndent()
            val set = ruleSet(text, "amount")
            val inputs = listOf("price", "rate").associateWith { RuleInputBinding.Value(":$it") }

            fun sql(engine: SqlDialect) = RuleSetSql.lower(set, candidates, inputs, engine)
            sql(SqlDialect.DUCKDB) shouldContain "< 1000000000000000 THEN printf('%.15g', CAST(v AS DOUBLE))"
            sql(SqlDialect.DUCKDB) shouldBe RuleSetSql.lower(set, candidates, inputs)
            sql(SqlDialect.POSTGRESQL) shouldContain "< 1000000000000000 THEN CAST("
            sql(SqlDialect.POSTGRESQL) shouldNotContain "printf"
            shouldThrow<IllegalArgumentException> { sql(SqlDialect.MSSQL) }
            set.fingerprint shouldBe
                "sha256:8ab8d16b3a8f7714f74cd79f2e08ec8f43aab29f7b63c98039c9b0b6d19bcd5a"
        }

        "a quotient keeps its step, and a statement without a float has none" {
            val text = "rules part(a: int, b: int) {\n  x := a / b\n  if x > 1 then yes because \"{x}\" else no\n}"
            val inputs = listOf("a", "b").associateWith { RuleInputBinding.Value(":$it") }
            val sql = RuleSetSql.lower(ruleSet(text, "part"), candidates, inputs)
            sql shouldContain "AS TEXT) AS DECIMAL(38,12)) AS DECIMAL("
            sql shouldNotContain "printf"
        }

        "an input connected to nothing, or to the wrong thing, is the caller's mistake" {
            val set = ruleSet(overdue, "overdue_invoice")
            shouldThrow<IllegalArgumentException> { RuleSetSql.lower(set, candidates, mapOf("overdue" to rows)) }
                .message!! shouldContain "tolerance"
            shouldThrow<IllegalArgumentException> {
                RuleSetSql.lower(
                    set,
                    candidates,
                    mapOf("overdue" to RuleInputBinding.Value("1"), "tolerance" to RuleInputBinding.Value("1")),
                )
            }.message!! shouldContain "is a set"
        }
    })
