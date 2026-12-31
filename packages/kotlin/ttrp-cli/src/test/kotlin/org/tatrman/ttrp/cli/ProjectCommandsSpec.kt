// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files

/** The commands over a whole model repository: `build`, `check`, `impact` and `test --impact-of`. */
class ProjectCommandsSpec :
    StringSpec({
        val pieces =
            listOf(
                "format_release",
                "release_blocked_order",
                "release_comment_block",
                "release_order",
                "release_payment_block",
                "release_stock_block",
                "still_blocked",
            ).map { "$it.bundle" }

        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        "a project is built: one folder per piece, each the bundle the document alone gives" {
            ModelProject.with {
                build().ends(0)
                built() shouldContainExactly pieces
                for (w in listOf("format_release", "release_blocked_order", "release_order")) {
                    Files
                        .readString(bundles.resolve("$w.bundle/manifest.json"))
                        .replace("org.tatrman:ttrp:${ToolchainVersion.current}", "org.tatrman:ttrp:1.0.0") shouldBe
                        ModelProject.golden(w)
                }
                val alone = root.resolveSibling("alone")
                run("build", "$root/${ModelProject.PAYMENT}", "--out", "$alone").ends(0)
                val path = "release_payment_block.bundle/manifest.json"
                Files.readString(bundles.resolve(path)) shouldBe Files.readString(alone.resolve(path))
            }
        }

        // The client is read by no piece, so every document by itself still builds.
        "an error in a model text: no bundle at all, and the text is named" {
            ModelProject.with {
                change(ModelProject.WORLD, "callback_format: camunda7_message", "callback_format: by_pigeon")
                val r = build()
                r.ends(1)
                r.output shouldContain "hero.ttrm:16"
                r.output shouldContain "by_pigeon"
                built().shouldBeEmpty()
                run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles").ends(0)
            }
        }

        "an error in one document: no bundle at all, and what an earlier build left stands as it was" {
            ModelProject.with {
                build().ends(0)
                val old = Files.readString(bundles.resolve("still_blocked.bundle/manifest.json"))
                change(ModelProject.PAYMENT, "tolerance: :invoice_tolerance", "tolerance: :invoice_allowance")
                change("hartland/recipes/still_blocked.ttrp", "b.order_number, b.state", "b.state")
                val r = build()
                r.ends(1)
                r.output shouldContain "invoice_allowance"
                built() shouldContainExactly pieces
                Files.readString(bundles.resolve("still_blocked.bundle/manifest.json")) shouldBe old
            }
        }

        "a rule set that no recipe uses is a text of the project too" {
            ModelProject.with {
                write("hartland/rules/unused.ttrp", "rules unused(a: int) {\n    if a > 5 then yes else b\n}\n")
                write("hartland/rules/broken.ttrp", "rules broken(a: int) {\n    if missing > 5 then yes else no\n}\n")
                val r = build()
                r.ends(1)
                r.output shouldContain "broken.ttrp"
                built().shouldBeEmpty()
            }
        }

        "the bundles do not go where the project would read their texts as its own" {
            ModelProject.with {
                for (out in listOf("$root", "$root/bundles/new", "$root/../project/bundles")) {
                    val r = run("build", "$root", "--out", out)
                    r.ends(2)
                    r.output shouldContain "--out"
                }
                Files.exists(root.resolve("bundles")) shouldBe false
            }
        }

        "two documents with a piece of one name, also when only the capitals differ: no bundle at all" {
            for (name in listOf("still_blocked", "Still_Blocked")) {
                ModelProject.with {
                    val text = Files.readString(root.resolve("hartland/recipes/still_blocked.ttrp"))
                    write("hartland/again/$name.ttrp", text)
                    val r = build()
                    r.ends(1)
                    r.output shouldContain "hartland/again/$name.ttrp"
                    r.output shouldContain "hartland/recipes/still_blocked.ttrp"
                    built().shouldBeEmpty()
                }
            }
        }

        "a bundle whose piece is gone is named, and stays" {
            ModelProject.with {
                build().ends(0)
                Files.createDirectories(bundles.resolve("release_all.bundle"))
                val r = build()
                r.ends(0)
                r.stderr shouldContain "release_all.bundle"
                built() shouldContainExactly (pieces + "release_all.bundle").sorted()
            }
        }

        "the build as JSON: every bundle with its manifest, and none when a text has an error" {
            ModelProject.with {
                fun json(r: CliktCommandTestResult) = Json.parseToJsonElement(r.stdout).jsonObject
                val good = json(run("build", "$root", "--out", "$bundles", "--json"))
                good.getValue("bundles").jsonArray.map {
                    it.jsonObject
                        .getValue("bundle")
                        .jsonPrimitive.content
                        .substringAfterLast('/')
                } shouldContainExactly pieces
                change(ModelProject.WORLD, "callback_format: camunda7_message", "callback_format: by_pigeon")
                val bad = json(run("build", "$root", "--out", "$bundles", "--json"))
                bad.getValue("bundles").jsonArray.shouldBeEmpty()
                bad
                    .getValue("diagnostics")
                    .jsonArray
                    .map {
                        it.jsonObject
                            .getValue("severity")
                            .jsonPrimitive.content
                    }.toSet() shouldBe setOf("ERROR", "WARNING")
            }
        }

        for (command in listOf("build", "check")) {
            "$command over a project whose texts are not where it looks is an error and not an empty success" {
                ModelProject.with {
                    val other = Files.createDirectories(root.resolveSibling("elsewhere"))
                    Files.writeString(other.resolve("modeler.toml"), "")
                    Files.createDirectories(other.resolve("model"))
                    Files.writeString(other.resolve("model/a.ttrm"), "model er\ndef entity item { broken")
                    val r = run(command, "$other")
                    r.ends(2)
                    r.output shouldContain "extra-model-roots"
                }
            }

            "$command over a directory that no modeler.toml marks says so and fails" {
                ModelProject.with {
                    Files.delete(root.resolve("modeler.toml"))
                    val r = run(command, "$root")
                    r.ends(2)
                    r.output shouldContain "modeler.toml"
                    r.output shouldContain "$root"
                }
            }
            "$command over a part of a project names the project's root" {
                ModelProject.with {
                    val r = run(command, "$root/hartland/recipes")
                    r.ends(2)
                    r.output shouldContain "modeler.toml"
                    r.output shouldContain "the project is ${root.toRealPath()}"
                }
            }
        }

        "a clean project passes its check, and nothing is written" {
            ModelProject.with {
                val r = run("check", "$root")
                r.ends(0)
                r.output shouldContain "7 pieces"
                built().shouldBeEmpty()
            }
        }

        "a grant of a recipe that nobody writes is an error, as one of a workflow is" {
            for ((kind, name) in listOf("recipe" to "still_locked", "workflow" to "release_blocks")) {
                ModelProject.with {
                    change(ModelProject.WORLD, "workflow: release_blocked_order, as:", "$kind: $name, as:")
                    val r = run("check", "$root")
                    r.ends(1)
                    r.output shouldContain name
                    withClue(r.output) { r.output.lines().count { name in it } shouldBe 1 }
                    build().ends(1)
                    built().shouldBeEmpty()
                }
            }
        }

        "the check of one document finds the grant too" {
            ModelProject.with {
                change(ModelProject.WORLD, "workflow: release_blocked_order, as:", "recipe: still_locked, as:")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "still_locked"
            }
        }

        "a grant of a recipe of the project, and one of every recipe, are fine" {
            for (name in listOf("still_blocked", "*")) {
                ModelProject.with {
                    change(ModelProject.WORLD, "workflow: release_blocked_order, as:", "recipe: $name, as:")
                    run("check", "$root").ends(0)
                }
            }
        }

        // block_state: the rule of still_blocked, and through comment_block of release_comment_block, which a workflow uses.
        "the impact of a rule set: the pieces that name it, and those that name them" {
            ModelProject.with {
                val r = run("impact", "block_state", "--project", "$root")
                r.ends(0)
                r.output.trim().lines() shouldContainExactly
                    listOf(
                        "rule_set block_state is used by 5 pieces",
                        "  rule_set comment_block",
                        "  recipe release_comment_block",
                        "  recipe still_blocked",
                        "  workflow release_blocked_order  through recipe release_comment_block",
                        "  workflow release_order  through workflow release_blocked_order",
                    )
            }
        }

        "the impact as JSON" {
            ModelProject.with {
                val r = run("impact", "rule_set:block_state", "--project", "$root", "--json")
                r.ends(0)
                val json = Json.parseToJsonElement(r.stdout).jsonObject
                json
                    .getValue("piece")
                    .jsonObject
                    .getValue("name")
                    .jsonPrimitive.content shouldBe "block_state"
                json.getValue("usedBy").jsonArray.map {
                    val o = it.jsonObject
                    listOf("kind", "name", "direct").map { k -> o.getValue(k).jsonPrimitive.content }
                } shouldContainExactly
                    listOf(
                        listOf("rule_set", "comment_block", "true"),
                        listOf("recipe", "release_comment_block", "true"),
                        listOf("recipe", "still_blocked", "true"),
                        listOf("workflow", "release_blocked_order", "false"),
                        listOf("workflow", "release_order", "false"),
                    )
            }
        }

        "a shared context, an LLM call and an operation have an impact too, and an unused workflow has none" {
            ModelProject.with {
                fun users(piece: String): String = run("impact", piece, "--project", "$root").also { it.ends(0) }.output
                users("context:open_invoices") shouldContain "recipe release_payment_block"
                users("order_remark_type") shouldContain "recipe release_comment_block"
                users("read_order_block") shouldContain "workflow release_blocked_order"
                users("release_order") shouldContain "workflow release_order is used by no piece"
            }
        }

        "a parameter that an input takes by its name alone is refused like one that is written" {
            ModelProject.with {
                val recipe = "hartland/recipes/release_payment_block.ttrp"
                change(recipe, "parameters: [invoice_tolerance]", "parameters: [tolerance]")
                change(recipe, "(overdue: overdue, tolerance: :invoice_tolerance)", "()")
                val operations = root.resolve("hartland/automation/operations.ttrm")
                Files.writeString(
                    operations,
                    Files.readString(operations) + "\ndef parameter tolerance { type: decimal, value: 50.00 }\n",
                )
                val r = run("check", "$root")
                r.ends(1)
                r.output shouldContain "TTRP-REC-103"
                r.output shouldContain "without a scale"
            }
        }

        "a parameter of a type that no parameter has: the project names its text, and one document names the recipe" {
            ModelProject.with {
                val decimal = "{ type: decimal, length: 12, precision: 2 }, value: 50.00"
                change(ModelProject.PARAMETERS, decimal, "bigint, value: 50")
                val r = build()
                r.ends(1)
                r.output shouldContain "operations.ttrm:67:"
                r.output shouldContain "parameter 'invoice_tolerance': type 'bigint' is not one of decimal, int, text"
                built().shouldBeEmpty()
                val alone = run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles")
                alone.ends(1)
                alone.output shouldContain "release_payment_block.ttrp:10:"
                alone.output shouldContain "TTRP-REC-021"
                alone.output shouldContain "`bigint`"
                built().shouldBeEmpty()
            }
        }

        "a parameter of such a type that nobody uses is an error of the project alone" {
            ModelProject.with {
                val text = Files.readString(root.resolve(ModelProject.PARAMETERS))
                write(ModelProject.PARAMETERS, "$text\ndef parameter spare { type: money, value: 5 }\n")
                val r = build()
                r.ends(1)
                r.output shouldContain "parameter 'spare': type 'money' is not one of"
                built().shouldBeEmpty()
                run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles").ends(0)
            }
        }

        "the digits of a decimal behind its word are no type: the text does not load" {
            ModelProject.with {
                change(ModelProject.PARAMETERS, "{ type: decimal, length: 12, precision: 2 }", "decimal(12,2)")
                val r = build()
                r.ends(1)
                r.output shouldContain "operations.ttrm:67:"
                built().shouldBeEmpty()
                run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles").ends(1)
            }
        }

        "a piece that the project does not have" {
            ModelProject.with {
                val r = run("impact", "block_stat", "--project", "$root")
                r.ends(2)
                r.output shouldContain "block_stat"
            }
        }

        "the golden cases of a rule set's impact run, and no others" {
            ModelProject.with {
                val r = run("test", "$root", "--impact-of", "block_state")
                r.ends(0)
                r.output shouldContain "rule_set block_state"
                r.output shouldContain "rule_set comment_block"
                r.output shouldNotContain "overdue_invoice"
                // What has no golden cases that this command can run is named, not passed over.
                r.output shouldContain "workflow release_blocked_order"
                val all = run("test", "$root/hartland/rules").output.lines().last { "passed" in it }
                r.output shouldNotContain all
                r.output shouldContain "0 failed"
            }
        }

        "a golden case of the impact that fails fails the command" {
            ModelProject.with {
                change(
                    "hartland/rules/block_state.ttrp",
                    "case \"active\"             : active",
                    "case \"active\"             : gone",
                )
                val r = run("test", "$root", "--impact-of", "block_state")
                r.ends(1)
                r.output shouldContain "FAILED block_state"
            }
        }

        // ---- what a shared query and its entity have to say ----

        "two packages with a query of one name are an error, for the project and for the recipe that names it" {
            ModelProject.with {
                write(
                    "other/invoices.ttrm",
                    "package other\nmodel er\n\ndef query open_invoices { sourceText: " +
                        "\"SELECT i.customer, i.invoice_id, i.paid AS open_amount FROM er.entity.invoice i\" }\n",
                )
                for (args in listOf(listOf("check", "$root"), listOf("check", "$root/${ModelProject.PAYMENT}"))) {
                    val r = run(*args.toTypedArray())
                    r.ends(1)
                    r.output shouldContain "open_invoices"
                    r.output shouldContain "hartland.model"
                    r.output shouldContain "other"
                }
            }
        }

        "a decimal parameter without a scale is refused where a rule set has one, not rounded" {
            ModelProject.with {
                change(
                    ModelProject.PARAMETERS,
                    "type: { type: decimal, length: 12, precision: 2 }, value: 50.00",
                    "type: decimal, value: 50.005",
                )
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "invoice_tolerance"
                r.output shouldContain "scale"
            }
        }

        "a decimal parameter whose value has more digits than its type is refused too" {
            ModelProject.with {
                change(ModelProject.PARAMETERS, "precision: 2 }, value: 50.00", "precision: 2 }, value: 50.005")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "50.005"
                r.output shouldContain "scale"
            }
        }

        "an attribute that the shared query does not return is an error" {
            ModelProject.with {
                change(ModelProject.MODEL, "i.amount - i.paid AS open_amount", "i.amount - i.paid AS open_total")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "open_amount"
                r.output shouldContain "open_invoices"
                run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles").ends(1)
            }
        }

        // The entity is not a shared context here: a recipe reads it as it reads any other.
        "a query behind an entity that cannot be read is named" {
            ModelProject.with {
                change(ModelProject.MODEL, "FROM er.entity.invoice i", "FROM er.entity.invoices i")
                change(
                    "hartland/recipes/still_blocked.ttrp",
                    "FROM   er.entity.order_block b",
                    "FROM   er.entity.order_block b JOIN er.entity.open_invoice i ON i.invoice_id = b.block_id",
                )
                val r = run("check", "$root/hartland/recipes/still_blocked.ttrp")
                r.ends(1)
                r.output shouldContain "open_invoices"
            }
        }
    })
