// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.expr

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.parser.TtrpParser

/**
 * Table-driven typing: every `golden.exprs` line types to exactly its annotated S23
 * type against the hand-declared [TestSchema], with zero diagnostics. Comparison
 * operators return `bool` for any well-typed operands (a join key `integer = string`
 * is legal); arithmetic widens `integer -> decimal` only.
 */
class TtrpExpressionTypingSpec :
    StringSpec({
        val typechecker = ExpressionTypechecker()

        for ((source, expected) in ExprFixtures.goldenExprs()) {
            "types `$source` :: $expected" {
                val expr = TtrpParser.parseExpression(source).expression
                val result = typechecker.check(expr, TestSchema.schema)
                result.diagnostics.shouldBeEmpty()
                result.type?.canonical shouldBe expected
            }
        }

        // The numbers of a model: by names that only a model writes, and `number` with digits and without.
        val model =
            listOf(
                Column("wide", TtrpType.parse("bigint")),
                Column("coins", TtrpType.parse("money")),
                Column("place", TtrpType.parse("geography")),
                Column("number_four", TtrpType.parse("number", 14, 4)),
                Column("number_bare", TtrpType.parse("number")),
                Column("four", TtrpType.parse("decimal", 14, 4)),
            )

        fun said(source: String) =
            typechecker
                .check(TtrpParser.parseExpression(source).expression, mapOf("" to model))
                .diagnostics
                .map { it.id }

        "a cast takes a number by any name that a model writes" {
            for (from in listOf("wide", "coins")) {
                for (to in listOf("numeric(12,2)", "decimal(12,2)", "numeric", "int", "bigint", "string")) {
                    withClue("$from as $to") { said("cast($from as $to)").shouldBeEmpty() }
                }
            }
            said("cast(place as numeric(12,2))") shouldBe listOf(TtrpDiagnosticId.TYP_002)
        }

        "`number` is `decimal`: with digits it has them, and one goes beside the other" {
            TtrpType.parse("number", 14, 4) shouldBe TtrpType.Decimal(14, 4)
            TtrpType.parse("number") shouldBe TtrpType.Number
            for (value in listOf("number_four + number_bare", "number_bare * four", "number_four - four", "four + 1")) {
                withClue(value) { said(value).shouldBeEmpty() }
            }
            said("case when four > 0 then number_four else number_bare end").shouldBeEmpty()
        }
    })
