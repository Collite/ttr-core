// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import java.nio.file.Files
import java.nio.file.Path

/**
 * `ttrp check` CLI component test (T1.3.7) — no process spawn; the same entry
 * function [TtrpCli.runCheck] is called directly. The shared erp-project models are
 * injected via [MetadataFixtures]; the `.ttrp` programs live in ttrp-frontend's test
 * resources (located by walk-up).
 */
class TtrpCheckCliSpec :
    StringSpec({

        val resolutionRoot: Path =
            run {
                val rel = Path.of("packages/kotlin/ttrp-frontend/src/test/resources/resolution")
                var dir: Path? = Path.of("").toAbsolutePath()
                while (dir != null) {
                    if (Files.isDirectory(dir.resolve(rel))) return@run dir.resolve(rel)
                    dir = dir.parent
                }
                error("could not locate resolution fixtures")
            }
        val models = MetadataFixtures.erpModelsRoot()

        fun run(rel: String): Pair<Int, String> {
            val lines = mutableListOf<String>()
            val code = TtrpCli.runCheck(resolutionRoot.resolve(rel), { lines += it }, modelsRootOverride = models)
            return code to lines.joinToString("\n")
        }

        "check hero.ttrp exits 0 with zero ERROR diagnostics" {
            val (code, out) = run("project/programs/hero.ttrp")
            withClue(out) { code shouldBe 0 }
        }

        "check hero_er.ttrp exits 0" {
            val (code, out) = run("project/programs/hero_er.ttrp")
            withClue(out) { code shouldBe 0 }
        }

        "check a negative fixture exits 1 and prints the expected id" {
            val (code, out) = run("negative/res-006-dangling-import.ttrp")
            code shouldBe 1
            out shouldContain "TTRP-RES-006"
        }

        "check prints a suggested-alternative line" {
            val (_, out) = run("negative/res-001-bare-miss.ttrp")
            out shouldContain "↳ suggested:"
        }

        "check of one file refuses an arrow for which nobody hands the rows over, once and at its place" {
            val program =
                """
                uses world "acme.worlds.dev"

                container one(out part) target polars {
                    part = load(files.sales_2026, schema: sales_csv)
                }

                container two(in t, out found) target polars {
                    found = filter(t, amount > 0)
                }

                one.part -> two.t
                two.found -> display(found)
                """.trimIndent()
            val project = Files.createTempDirectory("ttrp-check")
            Files.writeString(project.resolve("modeler.toml"), "[ttrp]\nworld = \"acme.worlds.dev\"\n")
            val file = Files.writeString(project.resolve("between.ttrp"), program)
            val lines = mutableListOf<String>()
            val code = TtrpCli.runCheck(file, { lines += it }, modelsRootOverride = models)
            withClue(lines.joinToString("\n")) {
                code shouldBe 1
                lines.count { "TTRP-MOV-005" in it } shouldBe 1
                lines.single { "TTRP-MOV-005" in it } shouldContain "between.ttrp:11:"
            }
        }

        /** What the check of one file says of [program], with two lines above it. */
        fun check(program: String): Pair<Int, List<String>> {
            val project = Files.createTempDirectory("ttrp-check")
            Files.writeString(project.resolve("modeler.toml"), "[ttrp]\nworld = \"acme.worlds.dev\"\n")
            val file = project.resolve("outputs.ttrp")
            Files.writeString(file, "uses world \"acme.worlds.dev\"\n\n$program")
            val lines = mutableListOf<String>()
            return TtrpCli.runCheck(file, { lines += it }, modelsRootOverride = models) to lines
        }

        val sales = "load(files.sales_2026, schema: sales_csv)"

        "check of one file refuses what a display would never get, once and at its place" {
            val several =
                "container few(out a, out b) target polars {\n    s = $sales\n    %s = filter(s, amount > 0)\n}\n" +
                    "few.a -> display(a)\nfew.b -> display(b)\n"
            val refused =
                listOf(
                    several.replace("%s", "a") to ("TTRP-CTL-008" to "`few.b`"),
                    several.replace("%s", "b") to ("TTRP-CTL-008" to "`few.a`"),
                    "container few(out a) target polars { $sales -> filter(amount > 9)\n    a = $sales\n}\n" to
                        ("TTRP-CTL-009" to "nobody gets the rows of this step"),
                    "$sales -> display(shown)\n" to ("TTRP-MOV-005" to "`display(shown)` gets no rows"),
                    "store(files.kept)\n" to ("TTRP-MOV-005" to "`store(files.kept)` gets no rows"),
                )
            for ((program, finding) in refused) {
                val (id, words) = finding
                val (code, lines) = check(program)
                withClue("$program\n---\n" + lines.joinToString("\n")) {
                    code shouldBe 1
                    lines.count { id in it } shouldBe 1
                    lines.single { id in it } shouldContain "outputs.ttrp:3:"
                    lines.single { id in it } shouldContain words
                }
            }
        }

        "check of one file says what the build says on rejected rows" {
            fun few(
                step: String,
                rejects: String,
            ) = "container few(out rows, err rejects) target polars {\n    s = $sales\n    k = s -> $step\n" +
                "    rows = k -> filter(region = \"north\")\n    $rejects\n}\nfew.rows -> display(shown)\n" +
                "few.rejects -> display(bad)\n"
            val given = "rejects = k.rejects"
            for ((program, finding) in listOf(
                few("calc { twice = amount * 2 }", given) to ("TTRP-RJ-101" to 0),
                few("calc { day = cast(customer as date) }", given) to ("TTRP-RJ-107" to 1),
            )) {
                val (id, code) = finding
                val (found, lines) = check(program)
                withClue("$program\n---\n" + lines.joinToString("\n")) {
                    found shouldBe code
                    lines.single { "TTRP-" in it && "suggested" !in it } shouldContain id
                    lines.single { id in it } shouldContain "outputs.ttrp:5:"
                }
            }
            val (code, lines) = check(few("calc { n = cast(customer as int) }", given))
            withClue(lines.joinToString("\n")) { (code to lines.size) shouldBe (0 to 0) }
        }

        "dispatch rejects a non-check subcommand" {
            val lines = mutableListOf<String>()
            TtrpCli.dispatch(arrayOf("build"), { lines += it }) shouldBe 2
        }
    })
