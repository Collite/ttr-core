// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.tatrman.ttrp.diagnostics.Severity
import java.nio.file.Files

/** A recipe takes a parameter by its name alone, so only one of the packages that it imports may define the name. */
class ParameterPackagesSpec :
    StringSpec({
        val tolerance = "invoice_tolerance"
        val asItIs = "{ type: { type: decimal, length: 12, precision: 2 }, value: 50.00 }"

        /** Another package with a parameter of the name: below `hartland`, which the recipe imports, or beside it. */
        fun ModelProject.alsoDefined(
            body: String,
            pkg: String = "hartland.other",
        ) = write(
            "${pkg.replace('.', '/')}/parameters.ttrm",
            "package $pkg\nmodel automation\n\ndef parameter $tolerance $body\n",
        )

        fun ModelProject.findings(): List<Finding> =
            ModelRepository.inDirectory { ModelRepository.open(root, "ttrp check").compile(it) }.findings

        /** What the recipe [file] is told of the parameter: one error, where it takes it, with both packages. */
        fun ModelProject.refuses(file: String) {
            val found = findings().filter { it.file.endsWith(file) && tolerance in it.message }
            withClue(found.joinToString("\n") { it.render() }) {
                val error = found.single()
                error.id shouldBe "TTRP-REC-021"
                error.severity shouldBe Severity.ERROR
                val lines = Files.readString(root.resolve(file)).lines()
                lines[error.line - 1].trim() shouldBe "parameters: [$tolerance]"
                error.message shouldContain "`$tolerance`"
                error.message shouldContain "`hartland.automation`"
                error.message shouldContain "`hartland.other`"
            }
        }

        for ((what, body) in listOf(
            "with another value" to asItIs.replace("50.00", "75.00"),
            "with another type" to "{ type: date, value: \"2026-01-31\" }",
            "with the same value" to asItIs,
        )) {
            "a parameter that two imported packages define ends the build, $what" {
                ModelProject.with {
                    alsoDefined(body)
                    refuses(ModelProject.PAYMENT)
                    val r = build()
                    withClue(r.output) { r.statusCode shouldBe 1 }
                    built().shouldBeEmpty()
                }
            }
        }

        "the check of the one document says it too" {
            ModelProject.with {
                alsoDefined(asItIs)
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                withClue(r.output) { r.statusCode shouldBe 1 }
                r.output shouldContain "TTRP-REC-021"
                r.output shouldContain "`hartland.other`"
            }
        }

        "one that no island uses is told of its two packages, and not also that it is unused" {
            val unused = "hartland/recipes/still_blocked.ttrp"
            val key = "    key: order_block.block_id\n"
            ModelProject.with {
                change(unused, key, "$key    parameters: [$tolerance]\n")
                val warning = findings().single { it.file.endsWith(unused) }
                warning.severity shouldBe Severity.WARNING
                warning.message shouldEndWith "no island uses it"
                alsoDefined(asItIs)
                refuses(unused)
            }
        }

        "a package that the recipe does not import changes nothing, whatever its parameter is" {
            fun ModelProject.recipe(): JsonElement {
                withClue(build().output) { built() shouldContain "release_payment_block.bundle" }
                val manifest = Files.readString(bundles.resolve("release_payment_block.bundle/manifest.json"))
                return Json.parseToJsonElement(manifest).jsonObject.getValue("recipe")
            }
            ModelProject.with {
                val before = recipe()
                "$before" shouldContain "50.00"
                for (body in listOf(asItIs.replace("50.00", "75.00"), "{ type: date, value: \"2026-01-31\" }")) {
                    // The packages come before and after `hartland` in the order in which files are read.
                    for (pkg in listOf("other.automation", "acme.automation")) alsoDefined(body, pkg)
                    recipe() shouldBe before
                    findings().filter { tolerance in it.message }.shouldBeEmpty()
                }
            }
        }

        "a recipe that imports the one of the two packages has no error" {
            ModelProject.with {
                alsoDefined(asItIs.replace("50.00", "75.00"))
                // `hartland` brings both packages. What the recipe needs is in the two that it imports beside it.
                change(ModelProject.PAYMENT, "import hartland.*\n", "")
                val found = findings().filter { it.file.endsWith(ModelProject.PAYMENT) }
                withClue(found.joinToString("\n") { it.render() }) { found.shouldBeEmpty() }
            }
        }
    })
