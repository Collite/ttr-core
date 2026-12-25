// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import java.nio.file.Path

/** `ttrp test` over a text it cannot read: a finding that names the file and the exit code of an error, and no trace. */
class TestUnreadableSpec :
    StringSpec({
        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        val commands =
            listOf<(ModelProject, Path) -> List<String>>(
                { p, _ -> listOf("test", "${p.root}") },
                { p, file -> listOf("test", "${p.root.relativize(file).let(p.root::resolve)}") },
            )

        "a rule set in YAML that cannot be read, with no golden file" {
            for (text in listOf(
                "rules lonely:\n  inputs: [\n",
                "rules lonely:\n  inputs:\n    a: int\n    a: int\n",
                "rules lonely:\n\tinputs: {}\n",
                "  rules lonely:\n    inputs: [\n",
                "# Alone.\n---\n{rules lonely: {inputs: [}\n",
                "{ \"rules lonely\": {inputs: [}\n",
            )) {
                ModelProject.with {
                    write("alone/lonely.ttrp.yaml", text)
                    for (args in commands) {
                        val r = run(*args(this, root.resolve("alone/lonely.ttrp.yaml")).toTypedArray())
                        r.ends(1)
                        r.output shouldContain "alone/lonely.ttrp.yaml:"
                    }
                }
            }
        }

        "a rule set in YAML that cannot be read, after thousands of lines that say nothing" {
            for (line in listOf("# Nothing.\n", "\n", "  \n")) {
                ModelProject.with {
                    write("alone/lonely.ttrp.yaml", line.repeat(20_000) + "  rules lonely:\n    inputs: [\n")
                    val r = run("test", "$root")
                    r.ends(1)
                    r.output shouldContain "alone/lonely.ttrp.yaml:"
                }
            }
        }

        "a document in YAML that cannot be read and holds no rule set is not what the command looks for" {
            ModelProject.with {
                for (text in listOf(
                    "# It has no rules.\nworkflow lonely:\n  steps: [\n",
                    "recipe lonely:\n  decision:\n    rules block_state: [\n",
                )) {
                    write("alone/lonely.ttrp.yaml", text)
                    run("test", "$root").ends(0)
                }
            }
        }

        val latin = byteArrayOf(0x72, 0x75, 0x6c, 0x65, 0x73, 0x20, 0xe9.toByte(), 0x0a)

        "a document and a golden file that are no UTF-8" {
            for (file in listOf(
                "hartland/rules/latin.ttrp",
                "hartland/rules/latin.ttrp.yaml",
                "hartland/rules/tests/latin.yaml",
            )) {
                ModelProject.with {
                    Files.write(root.resolve(file), latin)
                    for (args in commands) {
                        val r = run(*args(this, root.resolve(file)).toTypedArray())
                        r.ends(1)
                        r.output shouldContain file
                        r.output shouldContain "no UTF-8"
                        r.output shouldNotContain "Input length"
                    }
                    if ("tests" !in file) run("test", "$root", "--impact-of", "block_state").output shouldContain file
                }
            }
        }

        "a document, a golden file and a folder that may not be read" {
            for (file in listOf(
                "hartland/rules/block_state.ttrp",
                "hartland/rules/tests/block_state.yaml",
                "hartland/rules",
            )) {
                ModelProject.with {
                    val place = root.resolve(file)
                    val before = Files.getPosixFilePermissions(place)
                    Files.setPosixFilePermissions(place, emptySet())
                    try {
                        if (Files.isReadable(place)) return@with
                        for (args in commands) {
                            val r = run(*args(this, place).toTypedArray())
                            r.ends(1)
                            r.output shouldContain file
                            r.output shouldContain "cannot be read"
                        }
                    } finally {
                        Files.setPosixFilePermissions(place, before)
                    }
                }
            }
        }

        "the other commands name the file too" {
            ModelProject.with {
                val file = "hartland/rules/latin.ttrp"
                Files.write(root.resolve(file), latin)
                for (args in listOf(
                    listOf("check", "$root"),
                    listOf("check", "$root/$file"),
                    listOf("build", "$root", "--out", "$bundles"),
                    listOf("impact", "block_state", "--project", "$root"),
                )) {
                    val r = run(*args.toTypedArray())
                    withClue("$args: ${r.output}") {
                        // A text of the project that cannot be read is an error of the project; one given alone is the disk's.
                        r.statusCode shouldBe (if (args[1].endsWith(file)) 3 else 1)
                        r.output shouldContain "latin.ttrp"
                        r.output shouldNotContain "Input length"
                    }
                }
            }
        }

        "a model text that is no UTF-8 is named" {
            ModelProject.with {
                val file = "hartland/model/latin.ttrm"
                Files.write(root.resolve(file), latin)
                for ((args, code) in listOf(
                    listOf("check", "$root") to 1,
                    listOf("build", "$root", "--out", "$bundles") to 1,
                    listOf("impact", "block_state", "--project", "$root") to 1,
                    listOf("build", "$root", "--check") to 1,
                )) {
                    val r = run(*args.toTypedArray())
                    withClue("$args: ${r.output}") {
                        r.statusCode shouldBe code
                        r.output shouldContain "latin.ttrm"
                        // Not what follows from a model that is not there.
                        r.output shouldNotContain "TTRP-RES"
                        r.output shouldContain "no UTF-8"
                    }
                }
            }
        }

        "a project given through a link has its golden cases" {
            ModelProject.with {
                val link = Files.createSymbolicLink(root.resolveSibling("link"), root)
                for (path in listOf("", "/hartland/rules", "/hartland/rules/block_state.ttrp")) {
                    val direct = run("test", "$root$path")
                    direct.ends(0)
                    val linked = run("test", "$link$path")
                    linked.ends(0)
                    linked.output shouldBe direct.output
                }
            }
        }
    })
