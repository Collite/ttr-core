// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.tatrman.ttrp.parser.TtrpParser

/** What the checker says about a table's rows together: a case no row takes, a case two take, a row nothing reaches. */
class RuleCoverageSpec :
    StringSpec({

        fun found(text: String): List<String> {
            val parsed = TtrpParser.parseString(text, "x.ttrp")
            withClue(parsed.diagnostics.joinToString("\n") { it.render() }) { parsed.diagnostics.shouldBeEmpty() }
            return RuleSetChecker()
                .check(listOf(parsed.document))
                .diagnostics
                .map { "${it.severity} ${it.id.id.removePrefix("TTRP-RUL-")} ${it.message}" }
        }

        fun table(
            inputs: String,
            switch: String,
            vararg rows: String,
        ) = found("rules r($inputs) {\n  switch $switch {\n${rows.joinToString("\n") { "    $it" }}\n  }\n}")

        // ---- gaps ----

        for (
        (type, rows, gap) in listOf(
            Triple("int", listOf("< 3", "> 3"), "a = 3"),
            Triple("int", listOf("<= 3", ">= 5"), "a = 4"),
            Triple("decimal(12,2)", listOf("<= 3", ">= 4"), "a = 3.01"),
            Triple("float", listOf("<= 3", ">= 4"), "a = 3.5"),
            Triple("int", listOf("> -2"), "a = -2"),
            Triple("date", listOf("<= \"2026-01-31\"", "> \"2026-02-01\""), "a = 2026-02-01"),
            Triple("bool", listOf("true"), "a = false"),
            Triple("text", listOf("\"x\"", "\"y\""), "a = any other text"),
            Triple("int", listOf("[1..5]", "> 5", "< 1, not(1, 2, 3, 4, 5, 6, 0), 6"), "a = 0"),
        )
        ) {
            "a gap: $type with ${rows.joinToString(" | ")}" {
                val cases = rows.mapIndexed { i, r -> "case $r : r$i" } + "case null : none"
                if (gap == "a = 0") {
                    table(
                        "a: $type",
                        "a",
                        "case [1..5] : in",
                        "case > 5 : over",
                        "case < 0 : under",
                        "case null : none",
                    )
                } else {
                    table("a: $type", "a", *cases.toTypedArray())
                } shouldContainExactly listOf("ERROR 020 no row of `r` takes $gap")
            }
        }

        "a gap in two columns names one value of each" {
            table(
                "a: int, b: bool",
                "a; b",
                "case <= 0; -   : one",
                "case > 0; true : two",
                "case -; null   : three",
                "case null; not(null) : four",
            ).filter { "020" in it } shouldContainExactly listOf("ERROR 020 no row of `r` takes a = 1, b = false")
        }

        for (
        (type, rows) in listOf(
            "int" to listOf("<= 3", ">= 4"),
            "decimal(12,2)" to listOf("<= 3.00", ">= 3.01"),
            "date" to listOf("<= \"2026-01-31\"", ">= \"2026-02-01\""),
            "datetime" to listOf("< \"2026-01-31T08:00:00\"", ">= \"2026-01-31T08:00:00\""),
            "bool" to listOf("true", "false"),
            "text" to listOf("\"x\", \"y\"", "not(\"x\", \"y\")"),
            "int" to listOf("not([1..5])", "1, 2, [3..5]"),
        )
        ) {
            "no gap and no overlap: $type with ${rows.joinToString(" | ")}" {
                val cases = rows.mapIndexed { i, r -> "case $r : r$i" } + "case null : none"
                table("a: $type", "a", *cases.toTypedArray()).shouldBeEmpty()
            }
        }

        "an else takes what no row matches" {
            table("a: int", "a", "case 1 : one", "else : other").shouldBeEmpty()
        }

        "a count is never negative and never missing, and a used rule set gives only its own routes" {
            found(
                "def schema item { amount: int }\nrules r(s: set of item) { n := count(s)\n" +
                    "switch n { case 0 : none case > 0 : some } }",
            ).shouldBeEmpty()
            found(
                "rules inner(a: int) { if a > 0 then yes else no }\nrules r(a: int) { i := inner(a: a)\n" +
                    "switch i { case \"yes\" : up case \"no\" : down } }",
            ).shouldBeEmpty()
        }

        "a missing value without a row is a warning: only the data knows whether it can be missing" {
            table("a: int", "a", "case <= 0 : low", "case > 0 : high") shouldContainExactly
                listOf("WARNING 024 no row of `r` takes a missing `a`: write `null` for a missing value, or an `else`")
        }

        // ---- overlaps ----

        "an overlap names both rows and a case" {
            table("a: int", "a", "case [1..5] : in", "case >= 5 : over", "case < 1, null : rest") shouldContainExactly
                listOf("ERROR 021 rows 1 and 2 of `r` both take a = 5")
        }

        "rows that differ in one column do not overlap" {
            table(
                "a: int, b: bool",
                "a; b",
                "case > 0; true : one",
                "case > 0; false, null : two",
                "case <= 0, null : three",
            ).shouldBeEmpty()
        }

        "two rows for a missing value overlap there" {
            table("a: bool", "a", "case true, null : one", "case false : two", "case null : three") shouldContainExactly
                listOf("ERROR 021 rows 1 and 3 of `r` both take a missing `a`")
        }

        // ---- inputs as limits ----

        "one input is one unknown constant" {
            table("a: int, t: int", "a", "case < t : low", "case >= t : high", "case null : none").shouldBeEmpty()
            table("a: int, t: int", "a", "case < t : low", "case > t : high", "case null : none") shouldContainExactly
                listOf("ERROR 020 no row of `r` takes a = t")
            table("a: int, t: int", "a", "case <= t : low", "case >= t : high", "case null : none") shouldContainExactly
                listOf("ERROR 021 rows 1 and 2 of `r` both take a = t")
        }

        "an input beside a constant, or a second input, cannot be decided" {
            table("a: int, t: int", "a", "case < 10 : low", "case >= t : high", "case null : none") shouldContainExactly
                listOf(
                    "WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against",
                    "WARNING 024 whether every case has a row in `r` depends on the inputs row 2 tests against",
                )
            table("a: int, t: int, u: int", "a", "case < t : low", "case > u : high", "case null : none").size.let {
                withClue("two warnings, an overlap and a gap") { listOf(it) shouldContainExactly listOf(2) }
            }
        }

        // ---- rows that never fire ----

        "first: rows above cover a row, one of them alone or several together" {
            table("a: int", "a", "mode: first", "case > 0 : up", "case > 10 : far", "else : other") shouldContainExactly
                listOf("WARNING 022 row 2 of `r` can never fire: the rows above it take every case it matches")
            table(
                "a: int",
                "a",
                "mode: first",
                "case <= 5 : low",
                "case > 3 : high",
                "case [4..6] : mid",
            ) shouldContainExactly
                listOf("WARNING 022 row 3 of `r` can never fire: the rows above it take every case it matches")
            table("a: int", "a", "mode: first", "case <= 5 : low", "case > 5 : high", "case - : none").shouldBeEmpty()
        }

        "a row that no value passes" {
            table("a: int", "a", "mode: all", "case not(null, not(null)) : never", "else : other") shouldContainExactly
                listOf("WARNING 022 row 1 of `r` can never fire: no value passes its cells")
        }

        "a missing value does not pass a not, however deep it stands" {
            table("a: int", "a", "mode: first", "case not(not(null)) : never", "else : other") shouldContainExactly
                listOf("WARNING 022 row 1 of `r` can never fire: no value passes its cells")
        }

        "a computed limit can be missing, and then no comparison with it holds" {
            found(
                "rules r(a: int, t: int) { x := t / 2\nswitch a { mode: first case < x : low case >= x : high " +
                    "case null : none case - : no_limit } }",
            ).shouldBeEmpty()
        }

        "whether a set has a row is always known" {
            found(
                "def schema item { amount: int }\nrules r(s: set of item) { any := exists(s)\n" +
                    "switch any { case true : some case false : none } }",
            ).shouldBeEmpty()
        }

        "first: an input above does not cover for certain" {
            table(
                "a: int, t: int",
                "a",
                "mode: first",
                "case > t : over",
                "case > 10 : far",
                "else : other",
            ).shouldBeEmpty()
        }
    })
