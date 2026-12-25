// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.cli

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

class PrintCommandSpec :
    StringSpec({
        class Printed(
            val code: Int,
            val out: String,
            val err: List<String>,
        )

        fun print(
            name: String,
            text: String,
            yaml: Boolean,
        ): Printed {
            val file = Files.createTempDirectory("print").resolve(name)
            Files.writeString(file, text)
            val out = StringBuilder()
            val err = mutableListOf<String>()
            val code = PrintCommand.print(file, yaml, { out.append(it) }, { err += it })
            return Printed(code, out.toString(), err)
        }

        val ttr = "rules r(a: int) {\n    if a > 1 then high because \"over one\"\n    else low\n}\n"
        val yaml =
            "rules r:\n  inputs:\n    a: int\n  if:\n    - if: a > 1\n      then: high\n      because: over one\n" +
                "  else:\n    then: low\n"

        "each form prints as TTR and as YAML, and its own print is itself" {
            for ((name, text) in listOf("r.ttrp" to "// a rule\n$ttr", "r.ttrp" to ttr, "r.ttrp.yaml" to yaml)) {
                for (asYaml in listOf(false, true)) {
                    val printed = print(name, text, asYaml)
                    printed.err.shouldBeEmpty()
                    printed.code shouldBe 0
                    printed.out shouldBe if (asYaml) yaml else ttr
                }
            }
        }

        "a file with an error is not printed; the finding is" {
            val printed = print("r.ttrp.yaml", yaml.replace("a > 1", "a >"), false)
            printed.code shouldBe 1
            printed.out shouldBe ""
            printed.err.single().contains("r.ttrp.yaml:5:") shouldBe true
        }

        "a program has no canonical print" {
            val printed = print("p.ttrp", "x = load(a.b)\n", true)
            printed.code shouldBe 1
            printed.err shouldBe listOf("ttrp print: the file holds no workflow, recipe or rule set")
        }

        "a file of another kind, or none" {
            print("r.yaml", yaml, false).code shouldBe 2
            PrintCommand.print(Path.of("no-such.ttrp"), false, {}, {}) shouldBe 2
        }
    })
