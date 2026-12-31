// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/** The value of a `def parameter`: what the check of the project refuses, the build of one text refuses too. */
class ParameterValueSpec :
    StringSpec({
        val standing = "{ type: decimal, length: 12, precision: 2 }, value: 50.00"

        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        "a value that does not fit its type is refused by both builds, in the same words" {
            val wrong =
                listOf(
                    "int" to "\"x\"",
                    "int" to "1.5",
                    "days" to "2.5",
                    "working_days" to "\"5\"",
                    "decimal" to "\"50.00\"",
                    "bool" to "1",
                    "text" to "5",
                    "date" to "20260131",
                )
            for ((type, value) in wrong) {
                withClue("$type, $value") {
                    ModelProject.with {
                        change(ModelProject.PARAMETERS, standing, "$type, value: $value")
                        val sentence = "does not fit its type '$type'"
                        val project = build()
                        project.ends(1)
                        project.output shouldContain sentence
                        val alone = run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles")
                        alone.ends(1)
                        alone.output shouldContain sentence
                        alone.output shouldContain "invoice_tolerance"
                        built().shouldBeEmpty()
                    }
                }
            }
        }

        "a whole number is a decimal, and a number with a zero after the point is whole" {
            for (fits in listOf(standing.replace("50.00", "50"), "int, value: 50", "int, value: 50.0")) {
                withClue(fits) {
                    ModelProject.with {
                        change(ModelProject.PARAMETERS, standing, fits)
                        build().ends(0)
                        val alone = root.resolveSibling("alone")
                        run("build", "$root/${ModelProject.PAYMENT}", "--out", "$alone").ends(0)
                    }
                }
            }
        }
    })
