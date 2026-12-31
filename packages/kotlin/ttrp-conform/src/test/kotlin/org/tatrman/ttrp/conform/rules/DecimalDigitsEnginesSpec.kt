// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform.rules

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.conform.DuckDbRecipeEngine
import org.tatrman.ttrp.conform.JdbcStatements
import org.tatrman.ttrp.conform.RecipeEngine
import org.tatrman.ttrp.conform.RecipePlanted
import org.tatrman.ttrp.emit.rules.RuleCandidates
import org.tatrman.ttrp.emit.rules.RuleInputBinding
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleSetChecker
import java.sql.SQLException

/** What both engines make of the digits of a number that a rule set is given. On Postgres where there is one. */
class DecimalDigitsEnginesSpec :
    FunSpec({
        fun ruleSet(text: String): CheckedRuleSet {
            val parsed = TtrpParser.parseString(text, "digits.ttrp")
            val library = RuleSetChecker().check(listOf(parsed.document))
            return withClue((parsed.diagnostics + library.diagnostics).joinToString("\n") { it.render() }) {
                library.ruleSets.getValue("limit")
            }
        }

        /** The rule set `limit` over an [input] of a type, decided for the candidate 1 whose amount is [value]. */
        fun decided(
            engine: RecipeEngine,
            input: String,
            value: String,
        ): String? {
            val sql =
                RuleSetSql.lower(
                    ruleSet("rules limit(amount: $input) { if amount > 100 then over else under }"),
                    RuleCandidates("(SELECT 1 AS id)", listOf("id")),
                    mapOf(
                        "amount" to
                            RuleInputBinding.Rows(
                                "(SELECT 1 AS id, CAST($value AS DECIMAL(18,4)) AS amount)",
                                listOf("id"),
                                mapOf("amount" to "amount"),
                            ),
                    ),
                )
            return JdbcStatements
                .query(engine.connection, sql, emptyMap())
                .rows
                .single()[1]
                ?.toString()
        }

        /** Whether a row with the key [given] belongs to the candidate with the key [candidate]. */
        fun sameKey(
            engine: RecipeEngine,
            candidate: String,
            given: String,
        ): Boolean {
            val sql =
                RuleSetSql.lower(
                    ruleSet(
                        "def schema item { n: int }\n" +
                            "rules limit(items: set of item) {\n    total := count(items)\n" +
                            "    if total > 0 then found else none\n}",
                    ),
                    RuleCandidates("(SELECT $candidate AS id)", listOf("id")),
                    mapOf(
                        "items" to
                            RuleInputBinding.Rows("(SELECT $given AS id, 1 AS n)", listOf("id"), mapOf("n" to "n")),
                    ),
                )
            return JdbcStatements
                .query(engine.connection, sql, emptyMap())
                .rows
                .single()[1]
                .toString() == "found"
        }

        /** [check] on DuckDB, and on Postgres where there is one. */
        fun both(
            name: String,
            check: (RecipeEngine) -> Unit,
        ) {
            test("$name, on DuckDB") { DuckDbRecipeEngine(emptyList()).use(check) }
            test("$name, on Postgres").config(enabled = RecipePlanted.pgEnabled) {
                RecipePlanted.pgEngine("ttrp_digits", emptyList()).use(check)
            }
        }

        // Why a column with more digits than the input is refused by the build.
        both("the same value is on the other side of a limit where the input has fewer digits") { engine ->
            decided(engine, "decimal(12,4)", "100.0049") shouldBe "over"
            decided(engine, "decimal(12,2)", "100.0049") shouldBe "under"
            decided(engine, "decimal(12,2)", "100.0050") shouldBe "over"
        }

        both("a value with more digits before the point than the input ends the statement") { engine ->
            decided(engine, "decimal(6,2)", "9999.99") shouldBe "over"
            shouldThrow<SQLException> { decided(engine, "decimal(6,2)", "10000.00") }
        }

        // `money` is decimal(19,4), so an amount of it stands beside a `numeric` with two digits.
        both("two decimals are the same key where they are the same number, whatever their digits") { engine ->
            sameKey(engine, "CAST(12.50 AS DECIMAL(19,4))", "CAST(12.5 AS NUMERIC(12,2))") shouldBe true
            sameKey(engine, "CAST(12.50 AS NUMERIC(12,2))", "CAST(12.5 AS DECIMAL(19,4))") shouldBe true
            sameKey(engine, "CAST(12.5001 AS DECIMAL(19,4))", "CAST(12.5 AS NUMERIC(12,2))") shouldBe false
        }

        both("a whole number and a decimal are the same key where the decimal is whole") { engine ->
            sameKey(engine, "CAST(12 AS INTEGER)", "CAST(12.00 AS DECIMAL(12,2))") shouldBe true
            sameKey(engine, "CAST(12 AS INTEGER)", "CAST(12.50 AS DECIMAL(12,2))") shouldBe false
            sameKey(engine, "CAST(12.00 AS DECIMAL(12,2))", "CAST(12 AS BIGINT)") shouldBe true
            // more digits than a double has
            val big = "9007199254740993"
            sameKey(engine, "CAST($big AS BIGINT)", "CAST($big.00 AS DECIMAL(20,2))") shouldBe true
            sameKey(engine, "CAST(9007199254740992 AS BIGINT)", "CAST($big.00 AS DECIMAL(20,2))") shouldBe false
            // a whole number of 64 bits and 25 digits after the point do not go into 38 digits together
            sameKey(engine, "CAST(12 AS BIGINT)", "CAST(12 AS DECIMAL(38,25))") shouldBe true
            sameKey(engine, "CAST(12 AS BIGINT)", "CAST(12.0000000000000000000000001 AS DECIMAL(38,25))") shouldBe false
        }
    })
