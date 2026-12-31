// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.parser.TtrpParser

/** A text with a blank at its end is refused where a rule compares with it, and nowhere else. */
class PaddedTextSpec :
    StringSpec({
        val schema = "def schema line { state: text, amount: int, due: date }\n"

        fun found(
            body: String,
            before: String = "",
        ): List<String> {
            val head = "rules r(state: text, due: date, lines: set of line) {\n"
            val parsed = TtrpParser.parseString("$schema$before$head$body\n}", "x.ttrp")
            withClue(parsed.diagnostics.joinToString("\n") { it.render() }) { parsed.diagnostics.shouldBeEmpty() }
            return RuleSetChecker().check(listOf(parsed.document)).diagnostics.map {
                "${it.location.line} ${it.id.id.removePrefix("TTRP-")} ${it.message}"
            }
        }
        val said = "EXP-007 \"open \" has a blank at its end, and a text that is compared has none"
        val chosen = "if known then yes else no"

        "wherever a rule asks whether something is equal to it" {
            for (condition in listOf(
                "state = \"open \"",
                "\"open \" = state",
                "state <> \"open \"",
                "state in (\"closed\", \"open \")",
                "state not in (\"open \")",
                "due is null or not state = \"open \"",
            )) {
                withClue(condition) {
                    found("if $condition then yes else no") shouldBe listOf("3 $said")
                    found("known := $condition\n$chosen") shouldBe listOf("3 $said")
                }
            }
            found("known := exists(lines, lines.state = \"open \")\n$chosen") shouldBe listOf("3 $said")
        }

        "in the cell of a table" {
            for (cell in listOf("\"open \"", "<> \"open \"", "not(\"closed\", \"open \")", "\"closed\", \"open \"")) {
                withClue(cell) {
                    found("switch state {\nmode: first\ncase $cell : yes\nelse : no\n}") shouldBe listOf("5 $said")
                }
            }
        }

        "under a name that the rule set gives it" {
            found("wanted := \"open \"\nif state = wanted then yes else no") shouldBe listOf("4 $said")
            found("first := \"open \"\nwanted := first\nif wanted <> state then yes else no") shouldBe listOf("5 $said")
        }

        "given to a rule set that it uses, which compares with it under the name of an input" {
            val used = "rules used(state: text) {\nif state = \"open\" then yes else no\n}\n"
            for (given in listOf("w := \"open \"\nu := used(state: w)", "u := used(state: \"open \")")) {
                val body = "$given\nif u = \"yes\" then yes else no"
                withClue(given) { found(body, used).map { it.substringAfter(' ') } shouldBe listOf(said) }
            }
            found("u := used(state: \"open\")\nif u = \"yes\" then yes else no", used).shouldBeEmpty()
        }

        "a text that is only written out keeps its blanks, and a date in quotes is a date" {
            found("if state = \"open\" then yes because \"open since \" set note := \"see \" else no set note := \"\"")
                .shouldBeEmpty()
            found("switch state {\nmode: first\ncase \"open\" : yes because \"open \"\nelse : no\n}").shouldBeEmpty()
            found("if state = \" open\" then yes else no").shouldBeEmpty()
            found("if due = \"2026-01-31 \" then yes else no").shouldBeEmpty()
        }
    })
