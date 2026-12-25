// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
            val missing =
                "WARNING 024 no row of `r` takes a = 0 when `t` is missing: test `t` for `null`, or write an `else`"
            table("a: int, t: int", "a", "case < t : low", "case >= t : high", "case null : none") shouldContainExactly
                listOf(missing)
            table("a: int, t: int", "a", "case < t : low", "case > t : high", "case null : none") shouldContainExactly
                listOf("ERROR 020 no row of `r` takes a = t")
            table("a: int, t: int", "a", "case <= t : low", "case >= t : high", "case null : none") shouldContainExactly
                listOf("ERROR 021 rows 1 and 2 of `r` both take a = t", missing)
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

        // ---- tables too large to look at whole ----

        "too many inputs, and too many columns and rows, are a warning and not silence" {
            val inputs = List(8) { "i$it" }
            table(
                "a: int, " + inputs.joinToString(", ") { "$it: int" },
                "a",
                *inputs.mapIndexed { n, i -> "case (${n * 10}..$i) : r$n" }.toTypedArray(),
                "else : other",
            ) shouldContainExactly
                listOf("WARNING 024 `r` tests against too many inputs to check it for gaps and overlaps")

            val columns = List(18) { "c$it" }
            val rows =
                // Every choice in the columns before the last leaves another set of rows, and the last decides them all.
                columns.dropLast(1).indices.map { c ->
                    "case " +
                        columns.indices.joinToString("; ") {
                            if (it ==
                                c
                            ) {
                                "< 0"
                            } else if (it == 17) {
                                "1"
                            } else {
                                "-"
                            }
                        } +
                        " : a"
                } + listOf("< 5", ">= 5", "null", "-").map { "case " + "-; ".repeat(17) + it + " : b" }
            table(
                columns.joinToString(", ") { "$it: int" },
                columns.joinToString("; "),
                "mode: first",
                *rows.toTypedArray(),
                "else : other",
            ).last() shouldBe "WARNING 024 `r` has too many columns and rows to check it whole"
        }

        "comparing the rows in pairs is work too, and a table that is too large for it is said so soon" {
            val columns = List(12) { "c$it" }
            val rows =
                (0 until 60).map { n ->
                    val cells =
                        columns.indices.map { c ->
                            when {
                                c < 11 -> "(${n + c}..${n + c + 90})"
                                n == 58 -> "< low"
                                n == 59 -> ">= high"
                                else -> "$n"
                            }
                        }
                    "case ${cells.joinToString("; ")} : r$n"
                }
            val started = System.nanoTime()
            table(
                (columns + listOf("low", "high")).joinToString(", ") { "$it: int" },
                columns.joinToString("; "),
                *rows.toTypedArray(),
                "else : other",
            ).last() shouldBe "WARNING 024 `r` has too many columns and rows to check it whole"
            ((System.nanoTime() - started) / 1_000_000_000 < 5) shouldBe true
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

        // ---- limits that hang together, and limits between two values ----

        val someGap = "WARNING 024 whether every case has a row in `r` depends on the inputs"

        "a limit that is also a column, tested against another input" {
            table("x: int, p: int, q: int", "x; p", "case < p; q : a", "case >= p; q : b", "case null; q : c")
                .single { someGap in it } shouldContain "rows 1, 2 and 3 test against"
            table(
                "x: int, p: int, q: int",
                "x; p",
                "case [q..p]; - : a",
                "case -; 2 : b",
                "else : c",
            ) shouldContainExactly
                listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
            table(
                "x: int, p: int, q: int",
                "x; p",
                "case < p; <= q : a",
                "case < p; >= q : b",
                "else : c",
            ) shouldContainExactly
                listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
            table(
                "x: int, p: int, q: int",
                "x; p",
                "case < p; <= q : a",
                "case >= p; >= q : b",
                "case < p; > q : c",
                "case null; - : d",
            ).let { found ->
                found.filter { "022" in it }.shouldBeEmpty()
                found.count { someGap in it } shouldBe 1
            }
        }

        for (
        (column, limit, low, high) in listOf(
            listOf("int", "decimal(12,2)", "5", "6"),
            listOf("float", "float", "5", "5.5"),
            listOf("date", "datetime", "\"2026-01-05\"", "\"2026-01-06\""),
        )
        ) {
            "a limit between two neighbours: $column against $limit" {
                table(
                    "n: $column, m: $column, lim: $limit",
                    "n; m",
                    "case [$low..lim); (lim..$high] : a",
                    "case $low; $high : b",
                    "else : c",
                ) shouldContainExactly
                    listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
            }
        }

        "three limits with a value between each two" {
            table(
                "x: int, y: int, a: int, b: int, c: int",
                "x; y",
                "case (a..c); (a..c) : one",
                "case (a..b), null; (b..c), null : two",
                "else : three",
            ) shouldContainExactly
                listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
        }

        "a gap that opens only when two limits are missing together" {
            table(
                "a: int, p: int, q: int",
                "a",
                "case null, <= p, > p : one",
                "case <= q, > q : two",
            ).filter { "no row" in it } shouldContainExactly
                listOf(
                    "WARNING 024 no row of `r` takes a = 0 when `p` and `q` are missing: " +
                        "test `p` and `q` for `null`, or write an `else`",
                )
        }

        "a float limit that can equal a whole one, whichever of the two is met first" {
            for (columns in listOf("x; y" to listOf("q; > s", "s; 0"), "y; x" to listOf("> s; q", "0; s"))) {
                table(
                    "x: decimal(12,1), y: decimal(12,1), q: float, s: int",
                    columns.first,
                    "case ${columns.second[0]} : one",
                    "case ${columns.second[1]} : two",
                    "else : three",
                ) shouldContainExactly
                    listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
            }
        }

        "a gap that opens only when a column and a limit are missing together" {
            table("x: int, p: int", "x; p", "case >= p, not(null); null : one", "case -; not(null) : two")
                .filter { "no row" in it } shouldContainExactly
                listOf(
                    "WARNING 024 no row of `r` takes a missing `x` when `p` is missing: " +
                        "test `p` for `null`, or write an `else`",
                )
        }

        "a chain of limits that are columns, with a constant at its far end" {
            table(
                "x: int, q: int, p: int, s: int",
                "x; q; p; s",
                "case p; s; q; 5 : one",
                "case -; -; -; 5 : two",
                "else : three",
            ) shouldContainExactly
                listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
        }

        "a limit is only what its type can be, and a text can be a route that no cell names" {
            table("d: decimal(12,1), p: int", "d", "case p : a", "case 2.5 : b", "else : c").shouldBeEmpty()
            found(
                "rules inn(a: int) { if a > 0 then yes else no }\n" +
                    "rules r(a: int, w: text) { i := inn(a: a)\nswitch i { case w : one case - : two else : three } }",
            ) shouldContainExactly
                listOf("WARNING 024 whether rows 1 and 2 of `r` overlap depends on the inputs they test against")
        }

        "whole numbers between two limits with decimal places" {
            table("n: int, a: decimal(12,2), b: decimal(12,2)", "n", "mode: first", "case (a..b) : in", "else : out")
                .shouldBeEmpty()
        }

        "a text input beside the route of a used rule set can be any text" {
            found(
                "rules inn(a: int) { if a > 0 then yes else no }\n" +
                    "rules r(a: int, w: text) { i := inn(a: a)\nswitch i; w {\n" +
                    "case not(w); \"yes\" : one\ncase not(w); \"no\" : two\ncase w; - : three\n} }",
            ).count { someGap in it } shouldBe 1
        }

        "an input that is missing as a limit takes a case past every row" {
            val missing =
                "WARNING 024 no row of `r` takes a = 0 when `t` is missing: test `t` for `null`, or write an `else`"
            table("a: int, t: int", "a", "case < t : low", "case >= t : high", "case null : none") shouldContainExactly
                listOf(missing)
            table(
                "a: bool, t: bool",
                "a",
                "case t : same",
                "case not(t) : other",
                "case null : none",
            ) shouldContainExactly
                listOf(missing.replace("a = 0", "a = true"))
            table("a: int, t: int", "a", "case < t : low", "case >= t : high", "case null : none", "else : no_limit")
                .shouldBeEmpty()
            table(
                "a: int, t: int",
                "a; t",
                "case < t : low",
                "case >= t : high",
                "case null : none",
                "case not(null); null : no_limit",
            ).shouldBeEmpty()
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
