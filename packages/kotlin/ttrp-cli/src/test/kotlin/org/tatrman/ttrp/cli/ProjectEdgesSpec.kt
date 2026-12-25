// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * What a command over a project does where the directory is not as expected: links, texts it does not read, a disk that
 * refuses. Every case works in a temporary directory of its own.
 */
class ProjectEdgesSpec :
    StringSpec({
        fun stacked(on: String) =
            """
            package hartland.model
            model er

            def query large_invoices { description: "Large open invoices.", sourceText: ${"\"".repeat(3)}sql
            SELECT i.customer, i.invoice_id, i.open_amount FROM $on i WHERE i.open_amount > 100
            ${"\"".repeat(3)} }
            def entity large_invoice {
                description: "A large open invoice.",
                binding: { target: { query: er.query.large_invoices } },
                attributes: [
                    def attribute customer { type: int, isKey: true },
                    def attribute invoice_id { type: int },
                    def attribute open_amount { type: { type: decimal, length: 12, precision: 2 } }
                ]
            }
            """.trimIndent()

        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        /** A directory beside the project that no build may touch. */
        fun ModelProject.precious(): Path {
            val dir = Files.createDirectories(root.resolveSibling("precious/inner")).parent
            Files.writeString(dir.resolve("manifest.json"), "mine")
            Files.writeString(dir.resolve("inner/keep.txt"), "mine")
            return dir
        }

        fun Path.untouched() {
            Files.readString(resolve("manifest.json")) shouldBe "mine"
            Files.readString(resolve("inner/keep.txt")) shouldBe "mine"
        }

        fun ModelProject.withoutRights(
            path: Path,
            action: () -> Unit,
        ) {
            val before = Files.getPosixFilePermissions(path)
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"))
            try {
                action()
            } finally {
                Files.setPosixFilePermissions(path, before)
            }
        }

        // ---- a build deletes nothing but bundles ----

        "the place of a bundle is a link: the build is refused, and what the link names stays" {
            ModelProject.with {
                val precious = precious()
                Files.createDirectories(bundles)
                Files.createSymbolicLink(bundles.resolve("still_blocked.bundle"), precious)
                val r = build()
                r.ends(2)
                r.output shouldContain "still_blocked.bundle"
                r.output shouldContain "link"
                precious.untouched()
                built() shouldContainExactly listOf("still_blocked.bundle")
                Files.isSymbolicLink(bundles.resolve("still_blocked.bundle")) shouldBe true
            }
        }

        "a link inside an earlier bundle leaves with it, and what it names stays" {
            ModelProject.with {
                val precious = precious()
                build().ends(0)
                val old = bundles.resolve("still_blocked.bundle")
                Files.createSymbolicLink(old.resolve("extra"), precious)
                Files.createSymbolicLink(old.resolve("islands/file.txt"), precious.resolve("inner/keep.txt"))
                build().ends(0)
                precious.untouched()
                Files.exists(old.resolve("extra")) shouldBe false
            }
        }

        "what stands at the place of a bundle and is none is not replaced" {
            ModelProject.with {
                Files.createDirectories(bundles.resolve("still_blocked.bundle"))
                val mine = Files.writeString(bundles.resolve("still_blocked.bundle/notes.txt"), "mine")
                val r = build()
                r.ends(2)
                r.output shouldContain "still_blocked.bundle"
                Files.readString(mine) shouldBe "mine"
                built() shouldContainExactly listOf("still_blocked.bundle")
                Files.delete(mine)
                Files.delete(mine.parent)
                Files.writeString(mine.parent, "mine")
                build().ends(2)
                Files.readString(mine.parent) shouldBe "mine"
            }
        }

        "a directory with a manifest of something else is no bundle" {
            ModelProject.with {
                val place = Files.createDirectories(bundles.resolve("still_blocked.bundle"))
                for (text in listOf("{ \"name\": \"a web app\" }", "[]", "no json")) {
                    Files.writeString(place.resolve("manifest.json"), text)
                    build().ends(2)
                    Files.readString(place.resolve("manifest.json")) shouldBe text
                }
            }
        }

        "a link in the work of a build that fails half way: what it names stays" {
            ModelProject.with {
                val precious = precious()
                build().ends(0)
                Files.createSymbolicLink(bundles.resolve("format_release.bundle/extra"), precious)
                val held = bundles.resolve("still_blocked.bundle")
                // A directory without its rights cannot be moved into another one.
                withoutRights(held) { build().ends(3) }
                precious.untouched()
                Files.isSymbolicLink(bundles.resolve("format_release.bundle/extra")) shouldBe true
            }
        }

        // ---- a check rests on what was read ----

        for (command in listOf("check", "build")) {
            "$command: an empty directory of a model beside the one with the texts is nothing read" {
                ModelProject.with {
                    val other = Files.createDirectories(root.resolveSibling("elsewhere"))
                    Files.writeString(other.resolve("modeler.toml"), "")
                    Files.createDirectories(other.resolve("models"))
                    Files.createDirectories(other.resolve("model"))
                    Files.writeString(other.resolve("model/a.ttrm"), "model er\ndef entity item { broken")
                    val r = run(command, "$other")
                    r.ends(2)
                    r.output shouldContain "extra-model-roots"
                }
            }
        }

        "a project given through a link is read like the project itself" {
            ModelProject.with {
                val link = Files.createSymbolicLink(root.resolveSibling("link"), root)
                run("check", "$link").ends(0)
                run("check", "$link/").ends(0)
                write("hartland/recipes/broken.ttrp", "recipe {")
                val direct = run("check", "$root")
                direct.ends(1)
                val linked = run("check", "$link")
                linked.ends(1)
                linked.output.lines().last { "error" in it } shouldBe direct.output.lines().last { "error" in it }
            }
        }

        "the last line says how much was read" {
            ModelProject.with {
                val r = run("check", "$root")
                r.ends(0)
                r.output
                    .trim()
                    .lines()
                    .last() shouldBe "7 pieces; read 11 documents and 9 model texts, 0 errors"
            }
        }

        "a named directory of a model that is not there is an error" {
            ModelProject.with {
                change("modeler.toml", "[\".\"]", "[\".\", \"automaton\"]")
                val r = run("check", "$root")
                r.ends(1)
                r.output shouldContain "automaton"
            }
        }

        "what a check passes over is said" {
            ModelProject.with {
                val text = "rules nobody_reads(a: int) { if a > 0 then x else y }"
                val far = Files.createDirectories(root.resolveSibling("far"))
                Files.writeString(far.resolve("linked.ttrp"), text)
                Files.writeString(far.resolve("model.ttrm"), "model er")
                Files.createSymbolicLink(root.resolve("hartland/rules/linked.ttrp"), far.resolve("linked.ttrp"))
                Files.createSymbolicLink(root.resolve("hartland/linked"), far)
                write("out/of_a_build.ttrp", text)
                write("hartland/rules/CAPITALS.TTRP", text)
                write("hartland/model/CAPITALS.TTRM", "model er")
                val r = run("check", "$root")
                r.ends(0)
                for (
                path in listOf(
                    "hartland/rules/linked.ttrp",
                    "hartland/linked",
                    "out",
                    "hartland/rules/CAPITALS.TTRP",
                    "hartland/model/CAPITALS.TTRM",
                )
                ) {
                    withClue(path) { r.output.lines().count { "$path:" in it && "not read" in it } shouldBe 1 }
                }
            }
        }

        "a linked directory of the model: its texts are read, and only documents in it are passed over" {
            ModelProject.with {
                val far = Files.createDirectories(root.resolveSibling("far"))
                Files.move(root.resolve("hartland/model"), far.resolve("model"))
                Files.createDirectories(root.resolve("hartland/own"))
                Files.move(root.resolve("hartland/automation"), root.resolve("hartland/own/automation"))
                Files.createSymbolicLink(root.resolve("linked"), far.resolve("model"))
                Files.createSymbolicLink(root.resolve("inside"), root.resolve("hartland/own"))
                change("modeler.toml", "[\".\"]", "[\"linked\", \"inside\", \"hartland\"]")
                val sound = run("check", "$root")
                withClue(sound.output) { sound.output shouldNotContain "not read" }
                Files.writeString(far.resolve("model/more.ttrp"), "rules a(n: int) { if n > 0 then x else y }")
                val r = run("check", "$root")
                r.output shouldContain "linked:1:0 not-read it is a link, and its documents are not read"
            }
        }

        "a project in which nothing is read says what it passed over" {
            ModelProject.with {
                val other = Files.createDirectories(root.resolveSibling("elsewhere"))
                Files.writeString(other.resolve("modeler.toml"), "")
                Files.createDirectories(other.resolve("models"))
                Files.writeString(other.resolve("models/A.TTRM"), "model er")
                Files.createDirectories(other.resolve("out"))
                Files.writeString(other.resolve("out/a.ttrp"), "recipe { }")
                val r = run("check", "$other")
                r.ends(2)
                r.output shouldContain "A.TTRM"
                r.output shouldContain "/out"
            }
        }

        "a clean project passes nothing over" {
            ModelProject.with { run("check", "$root").output shouldNotContain "not read" }
        }

        "a directory or a document that cannot be read is an error and not left out" {
            ModelProject.with {
                write("hartland/more/a.ttrp", "rules a(n: int) { if n > 0 then x else y }")
                withoutRights(root.resolve("hartland/more")) {
                    val r = run("check", "$root")
                    r.ends(1)
                    r.output shouldContain "hartland/more"
                }
                withoutRights(root.resolve("hartland/more/a.ttrp")) {
                    val r = run("check", "$root")
                    r.ends(1)
                    r.output shouldContain "hartland/more/a.ttrp"
                }
            }
        }

        // ---- the impact is whole ----

        "the impact of a closed list has the rule sets typed by it, and the call that answers it" {
            ModelProject.with {
                write(
                    "hartland/rules/alone.ttrp",
                    "import hartland.automation.*\n" +
                        "rules alone(kind: closed_list.order_remark_types) { if kind = \"unknown\" then x else y }",
                )
                val r = run("impact", "order_remark_types", "--project", "$root")
                r.ends(0)
                r.output shouldContain "  rule_set alone\n"
                r.output shouldContain "  rule_set comment_block\n"
                r.output shouldContain "  llm_call order_remark_type\n"
                r.output shouldContain "recipe release_comment_block"
            }
        }

        "the golden cases of a rule set typed by a closed list are in the list's impact" {
            ModelProject.with {
                val r = run("test", "$root", "--impact-of", "order_remark_types")
                r.ends(0)
                r.output shouldContain "rule_set comment_block: its cases run"
            }
        }

        "the impact of an LLM call has the operation that calls it" {
            ModelProject.with {
                val r = run("impact", "order_remark_type", "--project", "$root")
                r.ends(0)
                r.output shouldContain "  operation type_order_remark\n"
            }
        }

        "the impact of a shared query has what reads its entity in another way, and says how" {
            ModelProject.with {
                write(
                    "hartland/rules/owes.ttrp",
                    "rules owes(amount: decimal(12, 2)) { if amount > 0 then ask else leave }",
                )
                write(
                    "hartland/recipes/owed.ttrp",
                    """
                    uses world "hartland.worlds.hero"
                    import hartland.*
                    import hartland.automation.*
                    import hartland.model.*

                    recipe {
                        key: open_invoice.customer

                        candidates owed(out owed) target erp ${"\"".repeat(3)}sql
                            SELECT i.customer, i.open_amount
                            FROM   er.entity.open_invoice i
                        ${"\"".repeat(3)}

                        decision verdict(in owed) {
                            rules owes(amount: owed.open_amount)
                        }
                    }
                    """.trimIndent(),
                )
                val r = run("impact", "open_invoices", "--project", "$root")
                r.ends(0)
                r.output shouldContain "  recipe owed  reads its entity open_invoice\n"
                r.output shouldContain "  recipe release_payment_block\n"
                val json = run("impact", "open_invoices", "--project", "$root", "--json")
                json.ends(0)
                json.output shouldContain "\"readsEntity\": \"open_invoice\""
                run("test", "$root", "--impact-of", "open_invoices").output shouldContain "recipe owed"
                run("impact", "owes", "--project", "$root").output shouldNotContain "reads its entity"
            }
        }

        // ---- queries on queries ----

        "an entity over a query on an entity over a query: the recipe reads both" {
            ModelProject.with {
                write("hartland/model/more.ttrm", stacked("er.entity.open_invoice"))
                change(ModelProject.PAYMENT, "open_invoices", "large_invoices")
                val r = build()
                r.ends(0)
                val manifest = Files.readString(bundles.resolve("release_payment_block.bundle/manifest.json"))
                for (e in listOf("large_invoice", "open_invoice", "invoice")) manifest shouldContain "\"er.entity.$e\""
            }
        }

        "queries that read each other are refused, once and in words" {
            ModelProject.with {
                write("hartland/model/more.ttrm", stacked("er.entity.open_invoice"))
                change(ModelProject.PAYMENT, "open_invoices", "large_invoices")
                change(ModelProject.MODEL, "FROM er.entity.invoice i", "FROM er.entity.large_invoice i")
                change(ModelProject.MODEL, "i.amount - i.paid AS open_amount", "i.open_amount")
                change(ModelProject.MODEL, "WHERE i.status = 'open'", "")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "TTRP-REC-105"
                r.output shouldContain "Cycle expanding entity"
            }
        }

        "a saved query that reads itself is refused, once and in words" {
            ModelProject.with {
                write("hartland/model/more.ttrm", stacked("obj.query.large_invoices"))
                change(ModelProject.PAYMENT, "open_invoices", "large_invoices")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "TTRP-REC-105"
                r.output.split("cyclic saved query").size shouldBe 2
                r.output shouldNotContain "validation_failed"
            }
        }

        "a query that cannot be read is an error behind another query too" {
            ModelProject.with {
                write("hartland/model/more.ttrm", stacked("er.entity.open_invoice"))
                change(ModelProject.PAYMENT, "open_invoices", "large_invoices")
                change(ModelProject.MODEL, "i.amount - i.paid", "i.amounts - i.paid")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "TTRP-REC-105"
                r.output shouldContain "the query `open_invoices` behind `open_invoice`"
                r.output shouldContain "amounts"
                run("build", "$root/${ModelProject.PAYMENT}", "--out", "$bundles").ends(1)
            }
        }

        // ---- what is said, and the exit codes ----

        "a parameter with a larger scale than the input is refused in words" {
            ModelProject.with {
                change(ModelProject.PARAMETERS, "precision: 2 }, value: 50.00", "precision: 3 }, value: 50.00")
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "TTRP-REC-103"
                r.output shouldContain "invoice_tolerance"
                r.output shouldContain "scale"
                r.output shouldNotContain "Decimal("
            }
        }

        "the hint under an error is about that error" {
            ModelProject.with {
                change(
                    ModelProject.PARAMETERS,
                    "type: { type: decimal, length: 12, precision: 2 }, value: 50.00",
                    "type: decimal, value: 50.00",
                )
                val r = run("check", "$root/${ModelProject.PAYMENT}")
                r.ends(1)
                r.output shouldContain "without a scale"
                r.output shouldNotContain "columns of its schema"
            }
        }

        "a disk that refuses has a message and an exit code of its own" {
            ModelProject.with {
                val file = Files.writeString(root.resolveSibling("file"), "")
                for (out in listOf("$file", "$file/below")) {
                    val r = run("build", "$root", "--out", out)
                    r.ends(3)
                    r.output shouldContain "file"
                    val json = run("build", "$root", "--out", out, "--json")
                    json.ends(3)
                    json.stdout shouldContain "\"disk\""
                }
                val closed = Files.createDirectories(root.resolveSibling("closed"))
                withoutRights(closed) { run("build", "$root", "--out", "$closed").ends(3) }
            }
        }
    })
