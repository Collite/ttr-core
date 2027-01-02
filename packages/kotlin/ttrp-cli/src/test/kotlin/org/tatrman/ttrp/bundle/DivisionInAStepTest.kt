// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.math.BigDecimal
import java.nio.file.Files

/**
 * Two whole numbers divided in a step are a number with a point, whichever engine runs the step: 5 / 2 is 2.5.
 * PostgreSQL gives 2 for it where it is left alone, and then a condition on the quotient takes other rows.
 *
 * A case runs where its engine is: Polars with `python3`, `polars` and `pyarrow`, PostgreSQL with `TTRP_CONFORM_PG=1`
 * and `TTR_CONN_ERP_PG`. Without them it prints a SKIP line, and its program is built alone.
 */
class DivisionInAStepTest :
    FunSpec({
        /** The environment for the scripts of [engine], or null where it is not there. */
        fun environment(engine: String): Map<String, String>? {
            if (engine == "polars") {
                val why = IslandRun.polarsMissing() ?: return emptyMap()
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                return null
            }
            if (System.getenv("TTRP_CONFORM_PG") == "1") {
                val name = "TTR_CONN_ERP_PG"
                return mapOf(name to checkNotNull(System.getenv(name)) { "TTRP_CONFORM_PG=1 without $name" })
            }
            System.err.println("SKIP: TTRP_CONFORM_PG != 1, the quotients on PostgreSQL were not compared.")
            return null
        }

        /** A number without the zeros that only its type gives it, and null as it is. */
        fun plain(value: String?) = value?.let { BigDecimal(it).stripTrailingZeros().toPlainString() }

        /**
         * The columns [shown] of the rows that [steps] bind to `r`, in the order of their keys. They read `w`, whose
         * whole numbers `a` and `b` are 5 and 2, -5 and 2, 1 and 2, 7 and 7, and none and 2; `amount` is a float.
         * With [next] a container on Polars gets the rows as `t` and has the last word.
         */
        fun run(
            engine: String,
            steps: String,
            shown: String,
            next: String? = null,
        ): List<List<String?>>? {
            val bundle =
                HandOverPrograms.build(
                    "container few(out rows) target $engine {\n    s = load(files.sales_2026, schema: sales_csv)\n" +
                        "    w = s -> calc { a = cast(customer as int)  b = cast(region as int) }\n" +
                        steps.lines().joinToString("") { "    $it\n" } + "    rows = r\n}\n" +
                        if (next == null) {
                            "few.rows -> display(rows)"
                        } else {
                            "container two(in t, out found) target polars {\n    found = $next\n}\n" +
                                "few.rows -> two.t\ntwo.found -> display(rows)"
                        },
                )
            val file = bundle.dir.resolve("files/sales_2026.csv")
            Files.write(file, listOf("customer,region,amount", "5,2,1.5", "-5,2,2.5", "1,2,4.5", "7,7,2", ",2,3"))
            val needed = environment(engine) ?: return null
            if (next != null && environment("polars") == null) return null
            for (script in listOfNotNull("few", "two".takeIf { next != null })) {
                val ran = IslandRun.run(bundle.dir, "islands/$script.py", needed)
                withClue(ran.output) { ran.exitCode shouldBe 0 }
            }
            val columns = shown.split(" ")
            return IslandRun
                .read(bundle.dir, listOf("out/rows.arrow"))
                .getValue("out/rows.arrow")
                .rows
                .map { row -> columns.map { plain(row[it]) } }
                .sortedBy { it.toString() }
        }

        fun rows(vararg rows: String) =
            rows.map { row -> row.split(" ").map { it.takeIf { it != "-" } } }.sortedBy { it.toString() }

        /** A quotient in a `calc`, with what it is in the rows 5 and 2, -5 and 2, 1 and 2, 7 and 7, none and 2. */
        val quotients =
            mapOf(
                // By what the two sides are.
                "a / b" to "2.5 -2.5 0.5 1 -",
                "a / 2" to "2.5 -2.5 0.5 3.5 -",
                "7 / b" to "3.5 3.5 3.5 1 3.5",
                "5 / 2" to "2.5 2.5 2.5 2.5 2.5",
                "-a / 2" to "-2.5 2.5 -0.5 -3.5 -",
                "(a + b) / 2" to "3.5 -1.5 1.5 7 -",
                "a * b / 4" to "2.5 -2.5 0.5 12.25 -",
                "a / b / 2" to "1.25 -1.25 0.25 0.5 -",
                "abs(a) / 2" to "2.5 2.5 0.5 3.5 -",
                "coalesce(a, 3) / 2" to "2.5 -2.5 0.5 3.5 1.5",
                "length(region) / 2" to "0.5 0.5 0.5 0.5 0.5",
                "cast(a as bigint) / b" to "2.5 -2.5 0.5 1 -",
                "(case when a > 2 then a else 1 end) / 2" to "2.5 0.5 0.5 3.5 0.5",
                // A side with a point has given the same number until now.
                "a / 2.0" to "2.5 -2.5 0.5 3.5 -",
                "a * 1.0 / 2" to "2.5 -2.5 0.5 3.5 -",
                "cast(a as decimal(19, 2)) / b" to "2.5 -2.5 0.5 1 -",
                "amount / 2" to "0.75 1.25 2.25 1 1.5",
                // By what stands around the quotient.
                "a / 2 * 1.0" to "2.5 -2.5 0.5 3.5 -",
                "case when a / 2 > 2 then 1 else 0 end" to "1 0 0 1 0",
                "cast(a / 2 as decimal(10, 2))" to "2.5 -2.5 0.5 3.5 -",
                "round(a / 4, 1)" to "1.3 -1.3 0.3 1.8 -",
                "round(a / 2)" to "3 -3 1 4 -",
                "ceil(a / 2)" to "3 -2 1 4 -",
                "cast(a / 4 as int)" to "1 -1 0 2 -",
            )

        for (engine in listOf("polars", "erp_pg")) {
            for ((quotient, expected) in quotients) {
                test("$engine: $quotient") {
                    val keyed = listOf("1.5", "2.5", "4.5", "2", "3").zip(expected.split(" ")) { k, v -> "$k $v" }
                    run(engine, "r = w -> calc { z = $quotient }", "amount z")?.let {
                        it shouldBe rows(*keyed.toTypedArray())
                    }
                }
            }

            test("$engine: a half of a quotient becomes the whole number that a float's half becomes") {
                run(engine, "r = w -> calc { z = cast(a / 2 as int) }", "amount z")?.let {
                    // 2.5, -2.5, 0.5 and 3.5 go to the even one.
                    it shouldBe rows("1.5 2", "2.5 -2", "4.5 0", "2 4", "3 -")
                }
            }

            test("$engine: a float is rounded to its digits, and a half goes away from zero") {
                // The amounts are 1.5, 2.5, 4.5, 2 and 3.
                for ((rounded, expected) in mapOf(
                    "round(amount)" to "2 3 5 2 3",
                    "round(amount, 0)" to "2 3 5 2 3",
                    "round(0 - amount)" to "-2 -3 -5 -2 -3",
                    "round(amount / 4, 1)" to "0.4 0.6 1.1 0.5 0.8",
                    "round(amount / 4, 2)" to "0.38 0.63 1.13 0.5 0.75",
                    "round(amount) / 2" to "1 1.5 2.5 1 1.5",
                    "round(amount * 2)" to "3 5 9 4 6",
                    // 130.325 as a float is a little less, and as a decimal it is the half itself.
                    "round(cast(130.325 as float), 2)" to "130.32 130.32 130.32 130.32 130.32",
                    "round(cast(130.325 as decimal(19, 3)), 2)" to "130.33 130.33 130.33 130.33 130.33",
                )) {
                    val keyed = listOf("1.5", "2.5", "4.5", "2", "3").zip(expected.split(" ")) { k, v -> "$k $v" }
                    withClue(rounded) {
                        run(engine, "r = w -> calc { z = $rounded }", "amount z")?.let {
                            it shouldBe rows(*keyed.toTypedArray())
                        }
                    }
                }
            }

            test("$engine: a condition on a rounded float takes the same rows") {
                run(engine, "r = filter(w, round(amount) = 3)", "amount")?.let { it shouldBe rows("2.5", "3") }
            }

            test("$engine: a count, a sum and a greatest of whole numbers divided") {
                for ((made, expected) in mapOf(
                    "count(a)" to arrayOf("2 1.5", "7 0.5"),
                    "sum(a)" to arrayOf("2 0.5", "7 3.5"),
                    "max(a)" to arrayOf("2 2.5", "7 3.5"),
                )) {
                    val steps = "g = w -> aggregate {\n  group by b\n  n = $made\n}\nr = g -> calc { z = n / 2 }"
                    withClue(made) { run(engine, steps, "b z")?.let { it shouldBe rows(*expected) } }
                }
            }

            test("$engine: a condition on a quotient takes the same rows") {
                for ((steps, expected) in mapOf(
                    "r = filter(w, a / 2 > 2)" to arrayOf("5", "7"),
                    "k = w -> calc { z = a / 2 }\nr = filter(k, z > 2)" to arrayOf("5", "7"),
                    "k = w -> calc { z = a / 2 }\nr = filter(k, z = 2.5)" to arrayOf("5"),
                )) {
                    withClue(steps) { run(engine, steps, "a")?.let { it shouldBe rows(*expected) } }
                }
            }

            test("$engine: a later step computes with the quotient and not with a whole number") {
                for ((later, expected) in mapOf(
                    "z * 2" to "5 -5 1 7 -",
                    "z / 2" to "1.25 -1.25 0.25 1.75 -",
                    "7 / z" to "2.8 -2.8 14 2 -",
                    "round(z)" to "3 -3 1 4 -",
                    "ceil(z)" to "3 -2 1 4 -",
                    "coalesce(z, 0.5)" to "2.5 -2.5 0.5 3.5 0.5",
                )) {
                    val keyed = listOf("1.5", "2.5", "4.5", "2", "3").zip(expected.split(" ")) { k, v -> "$k $v" }
                    withClue(later) {
                        run(engine, "k = w -> calc { z = a / 2 }\nr = k -> calc { y = $later }", "amount y")?.let {
                            it shouldBe rows(*keyed.toTypedArray())
                        }
                    }
                }
            }

            test("$engine: a sum and an average over quotients") {
                val steps = "r = w -> aggregate {\n  group by b\n  x = sum(a / 2)\n  y = avg(a / 2 * 3)\n}"
                run(engine, steps, "b x y")?.let { it shouldBe rows("2 0.5 0.5", "7 3.5 10.5") }
            }

            test("$engine: a join finds the row whose number the quotient is") {
                val steps =
                    "q = w -> calc { h = a / 2 } -> select(h)\n" +
                        "r = join(left: w, right: q, on: left.amount = right.h, type: inner) -> select(a, amount)"
                run(engine, steps, "a amount")?.let { it shouldBe rows("-5 2.5") }
            }
        }

        test("a quotient that PostgreSQL hands over is the same number on Polars") {
            val half = "r = w -> calc { z = a / 2 } -> select(a, z)"
            run("erp_pg", half, "a y", next = "filter(t, z > 2) -> calc { y = z * 2 }")?.let {
                it shouldBe rows("5 5", "7 7")
            }
        }
    })
