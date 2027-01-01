// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.conform.rules.RuleGoldenTests
import java.nio.file.Files
import java.nio.file.Path

/** `ttrp test`: the golden cases of the fixtures pass, and a wrong one fails the command with what was expected. */
class TtrpTestCliSpec :
    StringSpec({

        val fixtures: Path =
            run {
                val rel = Path.of("packages/kotlin/ttrp-graph/src/test/resources/fixtures")
                generateSequence(
                    Path.of("").toAbsolutePath(),
                ) { it.parent }.map { it.resolve(rel) }.first { Files.isDirectory(it) }
            }

        fun run(path: Path): Pair<Int, String> {
            val lines = mutableListOf<String>()
            val code = RuleGoldenTests { lines += it }.run(path)
            return code to lines.joinToString("\n")
        }

        /** A rule set and one golden file, in a directory of their own. */
        fun project(
            golden: String,
            rules: String = "rules r(a: int) { if a > 0 then yes because \"{a}\" set twice := a * 2 else no }",
            block: (Path) -> Unit,
        ) {
            val dir = Files.createTempDirectory("golden")
            try {
                Files.writeString(dir.resolve("r.ttrp"), rules)
                Files.createDirectories(dir.resolve("tests"))
                Files.writeString(dir.resolve("tests/r.yaml"), golden)
                block(dir)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        fun case(
            inputs: String,
            expect: String,
        ) = "rules: r\ncases:\n  - name: the case\n    inputs: $inputs\n    expect: $expect\n"

        "the sample's rule sets pass their golden cases" {
            val (code, out) = run(fixtures.resolve("recipes/hero/hartland/rules"))
            withClue(out) { code shouldBe 0 }
            out shouldBe "21 cases: 21 passed, 0 failed"
        }

        "a deployment and a grant of what nobody writes fail the command, though every case passes" {
            for ((before, after) in listOf(
                "        workflow: release_blocked_order,\n" to "        workflow: release_blocks,\n",
                "        workflow: release_blocked_order,\n" to "        recipe: release_blocks,\n",
                "workflow: release_blocked_order, as:" to "workflow: release_blocks, as:",
            )) {
                val dir = Files.createTempDirectory("golden-names")
                try {
                    fixtures
                        .resolve(
                            "recipes/hero",
                        ).toFile()
                        .copyRecursively(dir.resolve("models").toFile(), overwrite = true)
                    Files.writeString(dir.resolve("modeler.toml"), "")
                    Files.delete(dir.resolve("models/hartland/worlds/hero.yaml"))
                    val (clean, said) = run(dir.resolve("models/hartland/rules"))
                    withClue(said) { clean shouldBe 0 }
                    val world = dir.resolve("models/hartland/worlds/hero.ttrm")
                    val text = Files.readString(world)
                    text.split(before).size shouldBe 2
                    Files.writeString(world, text.replace(before, after))
                    val (code, out) = run(dir.resolve("models/hartland/rules"))
                    withClue(out) { code shouldBe 1 }
                    out shouldContain "TTRP-WF-027"
                    out shouldContain "21 passed, 0 failed"
                    // Without a golden case beside them the rule sets are checked, and so are the names.
                    dir.resolve("models/hartland/rules/tests").toFile().deleteRecursively()
                    val (untested, still) = run(dir.resolve("models/hartland/rules"))
                    withClue(still) { untested shouldBe 1 }
                    still shouldContain "TTRP-WF-027"
                } finally {
                    dir.toFile().deleteRecursively()
                }
            }
        }

        "what a rule set means at its edges" {
            val (code, out) = run(fixtures.resolve("rules/meaning"))
            withClue(out) { code shouldBe 0 }
            out shouldEndWith "69 cases: 69 passed, 0 failed"
            // Two of its rule sets are written to have such rows and limits; the checks say so and the cases still run.
            out shouldContain "TTRP-RUL-022 row 3 of `null_in_a_cell` can never fire"
            out shouldContain
                "TTRP-RUL-024 whether rows 1 and 2 of `two_limits` overlap depends on the inputs they test against"
        }

        "a wrong part of the explanation fails the command, and a failing case prints the explanation" {
            val fired = "{ route: yes, explain: { tables: [{ rows: [{ row: 1, fired: %s }] }] } }"
            project(case("{ a: 1 }", fired.format("true"))) { dir -> run(dir).first shouldBe 0 }
            project(case("{ a: 1 }", fired.format("false"))) { dir ->
                val (code, out) = run(dir)
                code shouldBe 1
                out shouldContain "the explanation has not every part expected"
                out shouldContain "explained: {\"bindings\":[],\"tables\":[{\"table\":\"r\",\"mode\":\"first\""
            }
            project(case("{ a: 1 }", "{ route: no }")) { dir -> run(dir).second shouldContain "explained: {" }
        }

        "an expected part of the explanation is found by its value, not by its place" {
            val rules = "rules r(a: decimal(12,2)) {\n x := a\n y := a + 1\n if a > 5 then yes else no\n}"

            fun passes(explain: String) =
                run {
                    var code = -1
                    project(case("{ a: 1.5 }", "{ route: no, explain: $explain }"), rules) { dir ->
                        code =
                            run(dir).first
                    }
                    code == 0
                }
            passes("{ bindings: [{ name: y, value: 2.500 }] }") shouldBe true
            passes("{ bindings: [{ name: y, value: 1.5 }] }") shouldBe false
            passes("{ bindings: [{ name: y, value: null }] }") shouldBe false
            passes("{ tables: [{ rows: [{ failed: { column: a > 5, actual: false } }] }] }") shouldBe true
            passes("{ tables: { rows: [] } }") shouldBe false
            passes("{ bindings: [{ name: x, valu: 1.5 }] }") shouldBe false
            passes("{ table: [] }") shouldBe false
        }

        "a gap in a table fails the command before any case runs" {
            val rules = "rules r(a: int) {\n switch a {\n case < 3, null : low\n case > 3 : high\n }\n}"
            project(case("{ a: 1 }", "{ route: low }"), rules) { dir ->
                val (code, out) = run(dir)
                code shouldBe 1
                out shouldContain "TTRP-RUL-020 no row of `r` takes a = 3"
                out shouldContain "0 cases: 0 passed"
            }
        }

        "what is wrong with a rule set without golden cases is said" {
            val dir = Files.createTempDirectory("golden")
            try {
                val below = Files.createDirectories(dir.resolve("desk"))
                Files.writeString(below.resolve("r.ttrp"), "rules r(a: int) { if b > 0 then yes else no }")
                for (path in listOf(dir, below, below.resolve("r.ttrp"))) {
                    val (code, out) = run(path)
                    code shouldBe 1
                    out shouldContain "TTRP-RUL-003"
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        "a document runs the cases of its own rule sets, a golden file only its own" {
            val dir = fixtures.resolve("recipes/hero/hartland/rules")
            run(dir.resolve("overdue_invoice.ttrp")) shouldBe (0 to "6 cases: 6 passed, 0 failed")
            run(dir.resolve("tests/block_state.yaml")) shouldBe (0 to "5 cases: 5 passed, 0 failed")
        }

        "a wrong route fails the command and names expected and actual" {
            project(case("{ a: 1 }", "{ route: no }")) { dir ->
                val (code, out) = run(dir)
                code shouldBe 1
                out shouldContain "FAILED r: the case"
                out shouldContain "expected route: no"
                out shouldContain "actual   route: yes because \"1\""
                out shouldContain "1 cases: 0 passed, 1 failed"
            }
        }

        for (
        (what, expect, message) in listOf(
            Triple("reason", "{ route: yes, because: \"2\" }", "expected because: 2"),
            Triple("reason expected to be missing", "{ route: yes, because: null }", "expected because: null"),
            Triple("value", "{ route: yes, values: { twice: 3 } }", "actual   twice: 2"),
            Triple("refusal", "{ refused: missing_input }", "expected refused: missing_input"),
            Triple("number of verdicts", "[{ route: yes }, { route: no }]", "expected 2 verdicts"),
        )
        ) {
            "a wrong $what fails the command" {
                project(case("{ a: 1 }", expect)) { dir ->
                    val (code, out) = run(dir)
                    code shouldBe 1
                    out shouldContain message
                }
            }
        }

        for (
        (type, value, other) in listOf(
            Triple("decimal(18,2)", "12345678901234.57", "12345678901234.56"),
            Triple("decimal(18,2)", "10000000000.01", "10000000000.00"),
            Triple("int", "5000000000001", "5000000000000"),
        )
        ) {
            "a large $type is compared to its last digit" {
                val rules = "rules r(a: $type) { if a > 0 then yes set same := a else no }"
                project(case("{ a: $value }", "{ route: yes, values: { same: $value } }"), rules) { dir ->
                    run(dir).first shouldBe 0
                }
                project(case("{ a: $value }", "{ route: yes, values: { same: $other } }"), rules) { dir ->
                    run(dir).first shouldBe 1
                }
            }
        }

        "a computed float is compared without its last digits" {
            val rules = "rules r(a: float) { if a > 0 then yes set sum := a + 0.2 else no }"
            project(case("{ a: 0.1 }", "{ route: yes, values: { sum: 0.3 } }"), rules) { dir ->
                run(dir).first shouldBe 0
            }
        }

        "a refusal the case did not expect, and one that names another input" {
            project(case("{}", "{ route: no }")) { dir ->
                run(dir).second shouldContain
                    "actual   refused: missing_input (a)"
            }
            project(case("{}", "{ refused: missing_input, names: b }")) { dir -> run(dir).first shouldBe 1 }
        }

        "a case that does not fit the rule set fails, and says why" {
            project(case("{ a: 1, b: 2 }", "{ route: yes }")) { dir ->
                run(dir).second shouldContain
                    "`r` has no input `b`"
            }
            project(
                case("{ a: many }", "{ route: yes }"),
            ) { dir -> run(dir).second shouldContain "`many` is not an int" }
            project(case("{ a: 1.5 }", "{ route: yes }")) { dir ->
                run(dir).second shouldContain "`a`: `1.5` is not an int"
            }
            project(case("{ a: { b: 1 } }", "{ route: yes }")) { dir ->
                run(dir).second shouldContain "the input `a` is one value or a list of rows, not a mapping"
            }
            project(case("{ a: [{ b: [1] }] }", "{ route: yes }")) { dir ->
                run(dir).second shouldContain "`a.b` is one value"
            }
            project(case("{ a: 1, a: 2 }", "{ route: yes }")) { dir -> run(dir).first shouldBe 1 }
            project(case("{ a: 1 }", "{ route: yes, values: { thrice: 3 } }")) { dir ->
                run(dir).second shouldContain "no row of `r` sets `thrice`"
            }
        }

        "a statement the engine refuses fails its own case only" {
            val golden =
                "rules: r\ncases:\n" +
                    "  - { name: too big, inputs: { a: 9000000000000000000 }, expect: { route: yes } }\n" +
                    "  - { name: small, inputs: { a: 1 }, expect: { route: yes } }\n"
            project(golden) { dir ->
                val (code, out) = run(dir)
                code shouldBe 1
                out shouldContain "FAILED r: too big"
                out shouldNotContain "FAILED r: small"
            }
        }

        "a rule set that does not pass its checks fails the command with the diagnostic" {
            project(
                case("{ a: 1 }", "{ route: yes }"),
                rules = "rules r(a: int) { if b > 0 then yes else no }",
            ) { dir ->
                val (code, out) = run(dir)
                code shouldBe 1
                out shouldContain "TTRP-RUL-003"
            }
        }

        "a golden file for no rule set, or one that cannot be read, fails the command" {
            project("rules: other\ncases: []\n") { dir -> run(dir).first shouldBe 1 }
            project(case("{ a: 1 }", "{ rout: yes }")) { dir ->
                val (code, out) = run(dir)
                code shouldBe 1
                out shouldContain "line 5: `expect:` has no `rout:`"
            }
        }

        "nothing to run is not a pass" {
            val dir = Files.createTempDirectory("golden")
            try {
                run(dir).first shouldBe 2
                run(dir.resolve("nowhere")).first shouldBe 2
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
