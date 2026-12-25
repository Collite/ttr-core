// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

/** The commands over a project give the same answers when its pieces are written in YAML, all of them or some. */
class YamlProjectCommandsSpec :
    StringSpec({
        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        /** Every file of the bundles, with the file each was built from in the form of TTR. */
        fun ModelProject.files(): Map<String, String> =
            Files.walk(bundles).use { all ->
                all.filter(Files::isRegularFile).toList().associate {
                    "${bundles.relativize(it)}" to Files.readString(it).replace(".ttrp.yaml\"", ".ttrp\"")
                }
            }

        val expected by lazy {
            ModelProject.with {
                build().ends(0)
                files()
            }
        }

        val forms =
            mapOf<String, (String) -> Boolean>(
                "all in YAML" to { true },
                "the workflows in YAML" to { "workflows/" in it },
                "the recipes in YAML" to { "recipes/" in it },
                "the rule sets in YAML" to { "rules/" in it },
            )
        for ((what, which) in forms) {
            "$what: build, check, test, impact and the cases of an impact" {
                ModelProject.with {
                    fun answers() =
                        listOf(
                            listOf("check", "$root"),
                            listOf("test", "$root"),
                            listOf("test", "$root", "--impact-of", "block_state"),
                            listOf("impact", "block_state", "--project", "$root"),
                            listOf("impact", "order_remark_types", "--project", "$root", "--json"),
                        ).map { args ->
                            run(*args.toTypedArray()).also { it.ends(0) }.output.replace(".ttrp.yaml", ".ttrp")
                        }
                    val before = answers()
                    before[1] shouldContain "21 passed"
                    val written = yaml(which)
                    withClue("$written") { written.isNotEmpty() shouldBe true }
                    answers() shouldBe before
                    build().ends(0)
                    files() shouldBe expected
                }
            }
        }

        "a slip in a piece in YAML: no bundle at all, and the place is named" {
            ModelProject.with {
                yaml()
                change("hartland/rules/block_state.ttrp.yaml", "switch: [state]", "switch: [stat]")
                val r = build()
                r.ends(1)
                r.output shouldContain "hartland/rules/block_state.ttrp.yaml:"
                built().shouldBeEmpty()
                run("test", "$root/hartland/rules/block_state.ttrp.yaml").ends(1)
            }
        }

        "the golden cases of one document in YAML" {
            ModelProject.with {
                yaml()
                val r = run("test", "$root/hartland/rules/block_state.ttrp.yaml")
                r.ends(0)
                r.output shouldContain "passed, 0 failed"
            }
        }

        "a recipe derived from a text in two languages is no recipe written twice; one written by hand beside it is" {
            ModelProject.with {
                val recipe = "hartland/recipes/still_blocked.ttrp"
                val text = Files.readString(root.resolve(recipe))
                Files.delete(root.resolve(recipe))
                for (language in listOf("en", "cs")) {
                    write("text/$language/still_blocked.ttrp", text)
                    write("text/$language/still_blocked.ttrd", "{}")
                }
                run(
                    "check",
                    "$root/text/en/still_blocked.ttrp",
                ).also { withClue(it.output) { it.statusCode shouldBe 0 } }
                write(recipe, text)
                run("check", "$root/text/en/still_blocked.ttrp").also { it.ends(1) }.output shouldContain "TTRP-PRS-010"
            }
        }

        "a rule set in YAML that has no golden file: `ttrp test` says what is wrong with it" {
            ModelProject.with {
                write("alone/lonely.ttrp.yaml", "rules lonely:\n  inputs:\n    a: nothing_known\n")
                for (path in listOf("$root/alone", "$root/alone/lonely.ttrp.yaml")) {
                    val r = run("test", path)
                    r.ends(1)
                    r.output shouldContain "alone/lonely.ttrp.yaml:"
                }
            }
        }

        "`ttrp print` of a .ttrp.yml says how the name ends" {
            ModelProject.with {
                write("alone/lonely.ttrp.yml", "rules lonely: {}\n")
                val r = run("print", "$root/alone/lonely.ttrp.yml")
                r.ends(2)
                r.output shouldContain "a file whose name ends with `.ttrp.yaml`"
            }
        }

        "a name that ends with .ttrp.yml gets one finding that says how it ends" {
            ModelProject.with {
                yaml()
                val right = root.resolve("hartland/recipes/still_blocked.ttrp.yaml")
                val wrong = right.resolveSibling("again.ttrp.yml")
                Files.copy(right, wrong)
                for (args in listOf(listOf("check", "$root"), listOf("check", "$wrong"), listOf("build", "$wrong"))) {
                    val r = run(*args.toTypedArray())
                    val said = r.output.lines().filter { "again.ttrp.yml" in it }
                    withClue(r.output) {
                        said.size shouldBe 1
                        said.single() shouldContain "`.ttrp.yaml`"
                    }
                }
                run("check", "$wrong").ends(1)
                val printed = run("print", "$wrong")
                printed.ends(2)
                printed.output shouldContain ".ttrp.yaml"
            }
        }

        "what a check passes over is said of a document in YAML too" {
            ModelProject.with {
                val text = "rules nobody_reads: {inputs: {a: int}, if: [{if: a > 0, then: x}], else: {then: y}}\n"
                val far = Files.createDirectories(root.resolveSibling("far")).resolve("linked.ttrp.yaml")
                Files.writeString(far, text)
                Files.createSymbolicLink(root.resolve("hartland/rules/linked.ttrp.yaml"), far)
                write("hartland/rules/CAPITALS.TTRP.YAML", text)
                write("out/of_a_build.ttrp.yaml", text)
                val r = run("check", "$root")
                r.ends(0)
                for (path in listOf("rules/linked.ttrp.yaml:", "rules/CAPITALS.TTRP.YAML:", "/out:")) {
                    withClue("$path in ${r.output}") {
                        r.output.lines().count { path in it && "not read" in it } shouldBe 1
                    }
                }
            }
        }

        val twice =
            listOf(
                "rules/block_state" to "TTRP-RUL-001",
                "recipes/still_blocked" to "TTRP-PRS-010",
                "workflows/format_release" to "TTRP-WF-001",
            )
        for ((piece, id) in twice) {
            for ((first, second) in listOf("ttrp" to "ttrp", "ttrp" to "ttrp.yaml", "ttrp.yaml" to "ttrp.yaml")) {
                "$piece.$first is written again as .$second in another folder: an error at both" {
                    ModelProject.with {
                        fun print(form: String): String =
                            run(
                                "print",
                                "$root/hartland/$piece.ttrp",
                                *if (form ==
                                    "ttrp"
                                ) {
                                    emptyArray()
                                } else {
                                    arrayOf("--yaml")
                                },
                            ).also { it.ends(0) }
                                .stdout
                        val (here, there) = print(first) to print(second)
                        Files.delete(root.resolve("hartland/$piece.ttrp"))
                        write("hartland/$piece.$first", here)
                        run("check", "$root").ends(0)
                        write("hartland/old/${piece.substringAfterLast('/')}.$second", there)
                        val r = run("check", "$root")
                        r.ends(1)
                        for (file in listOf("$piece.$first", "old/${piece.substringAfterLast('/')}.$second")) {
                            withClue("$file in ${r.output}") {
                                r.output.lines().count {
                                    "hartland/$file:" in
                                        it.substringBefore(
                                            " ",
                                        ) &&
                                        id in it
                                } shouldBe
                                    1
                                run("check", "$root/hartland/$file").output shouldContain id
                            }
                        }
                        built().shouldBeEmpty()
                    }
                }
            }
        }

        // ---- a shared context and the model text that writes its query ----

        "the query of a shared context is written twice in one model text: said at the text" {
            ModelProject.with {
                val file = shared(root)
                write(
                    file,
                    Files.readString(root.resolve(file)) +
                        "\ndef query open_invoices { sourceText: \"SELECT i.customer, i.invoice_id, i.paid AS open_amount FROM er.entity.invoice i\" }\n",
                )
                val r = run("check", "$root")
                r.ends(1)
                r.output shouldContain "the query `open_invoices` is written 2 times in this text"
                r.output shouldContain file
            }
        }

        "a model text of a shared context has an error: no bundle, and the text is named" {
            ModelProject.with {
                val file = shared(root)
                write(file, Files.readString(root.resolve(file)) + "\ndef entity broken { attributes: [ def \n")
                run("check", "$root").also { it.ends(1) }.output shouldContain file
                build().ends(1)
                built().shouldBeEmpty()
            }
        }
    })

/** The model text with the query of the hero's shared context. */
private fun shared(root: Path): String =
    Files.walk(root).use { all ->
        all
            .filter { "$it".endsWith(".ttrm") && "def query open_invoices" in Files.readString(it) }
            .toList()
            .single()
            .let { "${root.relativize(it)}" }
    }
