// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.rules.RuleType

/** Which column a rule set's input takes: a whole number of any width, and a decimal only where no digit is lost. */
class DecisionRulesFitsSpec :
    StringSpec({
        fun fits(
            column: String,
            input: RuleType,
        ) = DecisionRules.fits(TtrpType.parse(column), input)

        "a whole number of any width fits where `int` does" {
            for (type in listOf("int", "bigint", "long", "smallint", "tinyint")) {
                withClue(type) {
                    fits(type, RuleType.INT) shouldBe true
                    fits(type, RuleType.decimal(2)) shouldBe true
                    fits(type, RuleType.FLOAT) shouldBe true
                    fits(type, RuleType.TEXT) shouldBe false
                    fits(type, RuleType.BOOL) shouldBe false
                }
            }
        }

        "money has four digits after the point" {
            for (type in listOf("money", "smallmoney")) {
                withClue(type) {
                    fits(type, RuleType.decimal(4)) shouldBe true
                    fits(type, RuleType.decimal(6)) shouldBe true
                    fits(type, RuleType.decimal(2)) shouldBe false
                    fits(type, RuleType.INT) shouldBe false
                }
            }
        }

        "the other names a model can write" {
            fits("real", RuleType.FLOAT) shouldBe true
            fits("real", RuleType.decimal(4)) shouldBe false
            fits("bit", RuleType.BOOL) shouldBe true
            fits("datetime2", RuleType.TIMESTAMP) shouldBe true
            fits("smalldatetime", RuleType.TIMESTAMP) shouldBe true
            fits("nvarchar", RuleType.TEXT) shouldBe true
        }

        "a numeric fits nowhere, for its name does not say how many digits it has; a decimal is taken at its word" {
            for (input in listOf(RuleType.INT, RuleType.decimal(2), RuleType.decimal(10), RuleType.FLOAT)) {
                withClue("$input") { fits("numeric", input) shouldBe false }
            }
            fits("decimal", RuleType.decimal(2)) shouldBe true
        }

        "a type that no column has fits nowhere" {
            for (type in listOf("time", "object", "geography")) {
                for (input in listOf(RuleType.TEXT, RuleType.INT, RuleType.FLOAT, RuleType.TIMESTAMP)) {
                    withClue("$type, $input") { fits(type, input) shouldBe false }
                }
            }
        }
    })
