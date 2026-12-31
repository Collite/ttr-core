// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.cli.ModelProject
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** What the line `package <name>` moves in a bundle, and what a blank at a text's end means in a statement. */
class RecipePackageSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val fixtures = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val recipes = locate("packages/kotlin/ttrp-frontend/src/test/resources/recipes")

        fun build(
            text: String,
            file: String = "monitor_inbound.ttrp",
        ) = BundleAssembler("1.0.0").build(
            source = text,
            fileName = file,
            recipeDir = Files.createTempDirectory("package-recipe"),
            pipelineManifest = TtrpManifest(world = "hartland.worlds.demo", manifestDir = fixtures),
            modelsRoot = fixtures.resolve("model"),
            outDir = Files.createTempDirectory("package-bundle"),
        )
        val source = Files.readString(recipes.resolve("monitor_inbound.ttrp"))

        fun BundleAssembler.BundleResult.packages(): List<String> =
            Files.list(dir.resolve("catalog")).use { all ->
                all
                    .sorted()
                    .map { file -> Files.readAllLines(file).single { it.startsWith("package ") } }
                    .toList()
            }

        "the line gives the package of the generated catalog, and moves nothing else" {
            val before = build(source)
            val after = build("package hartland.returns\n$source")
            before.packages().toSet() shouldBe setOf("package automation.generated")
            after.packages().toSet() shouldBe setOf("package hartland.returns.generated")
            val (was, now) = before.manifest.recipe!! to after.manifest.recipe!!
            now.fingerprints shouldBe was.fingerprints
            now.copy(verdictSchema = was.verdictSchema) shouldBe was
            after.manifest.uses shouldBe before.manifest.uses
            val (old, new) = before.manifest.files to after.manifest.files
            new.keys shouldBe old.keys
            new.keys.filter { new[it] != old[it] } shouldBe
                listOf("catalog/monitor_inbound.ttrm", "catalog/monitor_inbound_verdict.ttrm")
        }

        "a project's build writes it too" {
            val file = "hartland/recipes/still_blocked.ttrp"
            ModelProject.with {
                val text = Files.readString(root.resolve(file))
                write(file, "package hartland.orders\n$text")
                val built = build()
                withClue(built.output) { built.statusCode shouldBe 0 }
                val verdicts = bundles.resolve("still_blocked.bundle/catalog/still_blocked_verdict.ttrm")
                Files.readString(verdicts) shouldContain "\npackage hartland.orders.generated\n"
            }
        }

        "a recipe's name is one in a project, whatever the packages" {
            ModelProject.with {
                val text = Files.readString(root.resolve("hartland/recipes/still_blocked.ttrp"))
                write("hartland/billing/still_blocked.ttrp", "package hartland.billing\n$text")
                val built = build()
                withClue(built.output) { built.statusCode shouldBe 1 }
                built.output shouldContain "hartland/recipes/still_blocked.ttrp` is a recipe of this name too; keep one"
            }
        }

        "a wrong line is an error of the build and names its place" {
            val first = "import hartland.*\n"
            val refused =
                shouldThrow<BundleAssembler.BundleRefused> { build(source.replace(first, "${first}package a.b\n")) }
            refused.diagnostics.map { "${it.location.line} ${it.id.id} ${it.message}" } shouldBe
                listOf("6 TTRP-PRS-012 the line `package a.b` stands after another line")
            val noColon =
                shouldThrow<BundleAssembler.BundleRefused> { build("package a.b\n${source.replace("key: ", "key =")}") }
            noColon.diagnostics.map { it.id.id }.contains("TTRP-PRS-012") shouldBe false
        }

        "a word that a model cannot have in a package is refused, and one that it can have is not" {
            for ((name, word) in listOf("hartland.staging" to "staging", "search.orders" to "search")) {
                withClue(name) {
                    val refused = shouldThrow<BundleAssembler.BundleRefused> { build("package $name\n$source") }
                    refused.diagnostics.map { "${it.location.line} ${it.id.id} ${it.message}" } shouldBe
                        listOf(
                            "1 TTRP-PRS-012 `$word` in `package $name` is a word of the model's own language, " +
                                "which no package can have",
                        )
                }
            }
            build("package hartland.query.schema\n$source").packages().toSet() shouldBe
                setOf("package hartland.query.schema.generated")
        }

        val asked = "v.route = 'remind'"

        "a statement over two databases that the service computes compares with no text that has a blank at its end" {
            source.split(asked).size shouldBe 2
            val conditions = listOf("v.route = 'remind '", "v.route IN ('remind', 'damaged ')", "v.route <> 'remind '")
            for (condition in conditions) {
                withClue(condition) {
                    val refused = shouldThrow<BundleAssembler.BundleRefused> { build(source.replace(asked, condition)) }
                    val padded = Regex("'([a-z]+ )'").find(condition)!!.groupValues[1]
                    refused.diagnostics.map { "${it.id.id} ${it.message}" } shouldBe
                        listOf(
                            "TTRP-EXP-007 in `reminded`: \"$padded\" has a blank at its end, " +
                                "and a text that is compared has none",
                        )
                    val line = source.lines().indexOfFirst { asked in it } + 1
                    refused.diagnostics.map { it.location.line } shouldBe listOf(line)
                }
            }
        }

        "one that a database runs keeps such a text, as every SQL text does" {
            val pushed = "l.state = 'awaiting_goods'"
            source.split(pushed).size shouldBe 2
            val built = build(source.replace(pushed, "l.state = 'awaiting_goods '"))
            built.manifest.recipe!!.name shouldBe "monitor_inbound"
        }

        "a reason keeps the blanks at its end" {
            val reason = "because: \"returned in full\""
            source.split(reason).size shouldBe 2
            val built = build(source.replace(reason, "because: \"returned in full \""))
            Files.readString(built.dir.resolve("manifest.json")) shouldContain "\"returned in full \""
        }
    })
