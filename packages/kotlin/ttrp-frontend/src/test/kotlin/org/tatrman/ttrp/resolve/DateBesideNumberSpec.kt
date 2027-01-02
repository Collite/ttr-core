// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith

/** A number beside a date in a step is refused: Polars takes the date as its days since 1970, and a database ends. */
class DateBesideNumberSpec :
    StringSpec({
        val rows =
            "{ id: integer, a: integer, big: bigint, f: float, m: decimal, d: date, e: date, at: timestamp, " +
                "t: time, s: string, ok: boolean, odd: heaps }"

        fun errors(
            program: String,
            file: String = "dates.ttrp",
        ) = ResolutionFixtures
            .checker()
            .check(program, file)
            .errors
            .filter { it.id.id == "TTRP-TYP-003" }

        fun steps(
            steps: String,
            target: String = "polars",
        ) = errors(
            "container few(out rows) target $target {\n" +
                "    x = load(files.raw, schema: $rows)\n" +
                "    y = load(files.raw, schema: { k: integer, d: string, w: date })\n" +
                steps.lines().joinToString("") { "    $it\n" } + "}\nfew.rows -> display(rows)\n",
        )

        "a comparison of a date with a number is refused, on each engine" {
            for (engine in listOf("polars", "erp_pg")) {
                for (condition in listOf(
                    "d = 20455",
                    "d <> 0",
                    "d > 0",
                    "0 <= d",
                    "d < a",
                    "d >= big",
                    "d > 1.5",
                    "at = f",
                    "t < m",
                    "d = a + 1",
                    "d < -1",
                    "s = \"x\" and (ok or d = 1)",
                    "not (d = 1)",
                    "d in (20455, 1)",
                    "d not in (1)",
                    "d between 1 and 5",
                    "a between d and e",
                    "a in (d)",
                    "a = 1 or d = length(s)",
                    "coalesce(d, e) = 1",
                    "cast(s as date) = 1",
                )) {
                    withClue("$engine: $condition") { steps("rows = x -> filter($condition)", engine).size shouldBe 1 }
                }
            }
        }

        "the values of a case and of a coalesce are refused" {
            for (value in listOf(
                "case when a > 5 then d else 0 end",
                "case when a > 5 then 0 when a > 4 then null else at end",
                "case when d = 20455 then 1 else 0 end",
                "coalesce(d, a)",
                "coalesce(d, 0)",
                "coalesce(f, at)",
                "coalesce(coalesce(d, e), 0)",
                "upper(cast(coalesce(d, 0) as string))",
            )) {
                withClue(value) { steps("rows = x -> calc { z = $value }").size shouldBe 1 }
            }
        }

        "a source that the step names, a chain and an aggregate are the same" {
            steps("rows = filter(x, d = 1)").size shouldBe 1
            steps("rows = x -> distinct() -> filter(d = 1)").size shouldBe 1
            steps("rows = x -> aggregate { group by a  z = max(coalesce(d, 0)) }").size shouldBe 1
            steps("rows = x -> aggregate { group by a  z = coalesce(max(d), 0) }").size shouldBe 1
        }

        "the keys of a join are refused" {
            steps("rows = join(left: x, right: y, on: left.d = right.k, type: inner)").size shouldBe 1
            steps("rows = join(left: x, right: y, on: left.a = right.k and right.w = 1, type: left)").size shouldBe 1
            steps("rows = join(left: x, right: y, on: left.d = right.w and left.a = right.k, type: inner)")
                .shouldBeEmpty()
        }

        "a column that a step has made has the type of its value" {
            steps("k = x -> calc { first = coalesce(d, e)  n = a * 2 }\nrows = k -> filter(first = n)").size shouldBe 1
            steps("k = x -> aggregate { group by id  last = max(d) }\nrows = k -> filter(last > 0)").size shouldBe 1
            steps("k = x -> calc { d = 1 }\nrows = k -> filter(d = 1)").shouldBeEmpty()
        }

        "the types go from one container to the next, and from the program into one" {
            val next = "container next(in i, out rows) target polars {\n    rows = i -> filter(d = 1)\n}\n"
            errors(
                "container few(out found) target erp_pg {\n    found = load(files.raw, schema: $rows)\n}\n" +
                    next + "few.found -> next.i\nnext.rows -> display(rows)\n",
            ).single().location.line shouldBe 5
            errors("raw = load(files.raw, schema: $rows)\n${next}raw -> next.i\nnext.rows -> display(rows)\n")
                .single()
                .location.line shouldBe 3
        }

        "an SQL text is refused where its steps are made from it, and a database reads its own" {
            fun text(target: String) =
                errors(
                    "raw = load(files.raw, schema: $rows)\n" +
                        "container few(in o, out rows) target $target \"\"\"sql\n" +
                        "SELECT q.id FROM o q WHERE q.d = 20455\n\"\"\"\nraw -> few.o\nfew.rows -> display(rows)\n",
                )
            text("polars").size shouldBe 1
            text("erp_pg").shouldBeEmpty()
        }

        "what has an answer on one of the engines stays" {
            for (condition in listOf(
                "d = e",
                "d < at",
                "d = cast(\"2026-01-02\" as date)",
                "d = \"2026-01-02\"",
                "a = f",
                "ok = 1",
                "s = 1",
                "d - e > 3",
                "d + 1 = e",
                "odd = 1",
                "odd = d",
                "length(cast(d as string)) = 10",
                "d is null or a = 1",
                "d in (e, null)",
            )) {
                withClue(condition) { steps("rows = x -> filter($condition)").shouldBeEmpty() }
            }
            for (value in listOf(
                "case when a > 5 then d else null end",
                "case when d = e then 1 else 0 end",
                "case when a > 5 then d else \"none\" end",
                "coalesce(d, at)",
                "coalesce(a, 0)",
                "coalesce(ok, a)",
            )) {
                withClue(value) { steps("rows = x -> calc { z = $value }").shouldBeEmpty() }
            }
        }

        "what is not known is not guessed" {
            // Polars has an average of dates, and PostgreSQL a day after one.
            steps("k = x -> aggregate { group by id  mid = avg(d) }\nrows = k -> filter(mid > d)").shouldBeEmpty()
            steps("k = x -> calc { next = d + 1 }\nrows = k -> filter(next > e)").shouldBeEmpty()
            steps("k = x -> calc { next = odd + 1 }\nrows = k -> filter(next > e)").shouldBeEmpty()
            // `d` is a date on the one side and a text on the other.
            steps("k = join(left: x, right: y, on: left.a = right.k, type: inner)\nrows = k -> filter(d = 1)")
                .shouldBeEmpty()
        }

        "a name that a step gives to another column has the type of that one" {
            for (step in listOf(
                "project(id, d: a)",
                "project(id, d: a, a: d)",
                "project(id, d: a + 1)",
                "project(id, d: f) -> distinct() -> sort(id)",
                "calc { d = a }",
                "aggregate { group by id  d = count(d) }",
                "aggregate { group by id  d = max(a) }",
            )) {
                withClue(step) { steps("rows = x -> $step -> filter(d > 5)").shouldBeEmpty() }
            }
            for (step in listOf(
                "project(id, a: d)",
                "project(id, a: coalesce(d, e))",
                "calc { a = d }",
                "aggregate { group by id  a = max(d) }",
            )) {
                withClue(step) { steps("rows = x -> $step -> filter(a > 5)").size shouldBe 1 }
            }
            steps("rows = x -> project(id, z: coalesce(d, 0))").size shouldBe 1
        }

        "tables that are put together have a type where all of them have it" {
            for (op in listOf("union", "intersect", "except")) {
                withClue(op) {
                    steps("k = x -> project(d: a)\nl = x -> project(d: big)\nrows = $op(k, l) -> filter(d > 5)")
                        .shouldBeEmpty()
                    steps("k = x -> project(d)\nl = x -> project(d: e)\nrows = $op(k, l) -> filter(d > 5)")
                        .size shouldBe 1
                }
            }
        }

        "a side of a join that is not known is not read from the other one" {
            fun joined(on: String) =
                errors(
                    "raw = load(files.raw)\ncontainer few(in i, out rows) target polars {\n" +
                        "    x = load(files.raw, schema: $rows)\n" +
                        "    rows = join(left: i, right: x, on: $on, type: inner)\n}\n" +
                        "raw -> few.i\nfew.rows -> display(rows)\n",
                )
            joined("left.d = right.a").shouldBeEmpty()
            joined("left.id = right.id and right.d = 1").size shouldBe 1
            steps(
                "v = y -> project(k, d: k)\nrows = join(left: x, right: v, on: left.a = right.d, type: inner)",
            ).shouldBeEmpty()
        }

        "a name that a WITH gives to another column has the type of that one" {
            fun text(sql: String) =
                errors(
                    "raw = load(files.raw, schema: $rows)\n" +
                        "container few(in o, out rows) target polars \"\"\"sql\n$sql\n\"\"\"\n" +
                        "raw -> few.o\nfew.rows -> display(rows)\n",
                )
            text("WITH q AS (SELECT id, a AS d FROM o) SELECT q.id FROM q WHERE q.d > 5").shouldBeEmpty()
            text("WITH q AS (SELECT id, d AS a, a AS d FROM o) SELECT id FROM q WHERE d > 5").shouldBeEmpty()
            text("WITH q AS (SELECT id, d AS a FROM o) SELECT q.id FROM q WHERE q.a  >  5").single().message shouldBe
                "a whole number stands beside a date in `q.a > 5`, and a number is not a date"
        }

        "the message for an SQL text from a file of its own shows nothing of the program" {
            val folder = tempdir()
            folder.resolve("far.ttr.sql").writeText("SELECT q.id FROM o q WHERE q.d > 5\n")
            val program =
                "// the day of an order is its d\n".repeat(2) +
                    "raw = load(files.raw, schema: $rows)\n" +
                    "container few(in o, out rows) target polars from \"far.ttr.sql\"\n" +
                    "raw -> few.o\nfew.rows -> display(rows)\n"
            val found = errors(program, folder.resolve("dates.ttrp").path).single()
            found.location.file shouldEndWith "far.ttr.sql"
            found.message shouldBe "a whole number stands beside a date in `left.d > 5`, and a number is not a date"
        }

        "the message shows the piece, its place and what to write" {
            val found = steps("rows = x -> calc { z = coalesce(d, 0) }\nmore = x -> filter(at > 1.5 and d <> 7)")
            found.map { "${it.location.line}:${it.location.column}" } shouldContainExactly
                listOf("4:27", "5:23", "5:36")
            found.map { it.message } shouldContainExactly
                listOf(
                    "a whole number stands beside a date in `coalesce(d, 0)`, and a number is not a date",
                    "a number stands beside a date in `at > 1.5`, and a number is not a date",
                    "a whole number stands beside a date in `d <> 7`, and a number is not a date",
                )
            found.first().suggestedAlternative!! shouldContain "such as another column"
            steps("rows = x -> filter(t > 8)").single().message shouldBe
                "a whole number stands beside a time in `t > 8`, and a number is not a time"
        }
    })
