// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** The hero recipes with the package `hartland.model` in front in every binding: the bundles are the reviewed ones. */
class PackagedBindingBundleSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val hero = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero")
        val golden = locate("packages/kotlin/ttrp-cli/src/test/resources/fixtures/hero")
        val names = listOf("release_comment_block", "release_payment_block", "release_stock_block", "still_blocked")

        fun build(name: String): BundleAssembler.BundleResult {
            val dir = Files.createTempDirectory("hero")
            hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "")
            val binding = dir.resolve("hartland/model/er2db.ttrm")
            val before = Files.readString(binding)
            val after = before.replace(Regex("(entity|attribute): er\\."), "$1: hartland.model.er.")
            check(after != before && ": er.entity." !in after)
            Files.writeString(binding, after)
            val source = dir.resolve("hartland/recipes/$name.ttrp")
            return try {
                BundleAssembler("1.0.0").build(
                    source = Files.readString(source),
                    fileName = source.toString(),
                    recipeDir = source.parent,
                    pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                    modelsRoot = dir,
                    outDir = Files.createTempDirectory("hero-bundle"),
                )
            } catch (e: BundleAssembler.BundleRefused) {
                error("$name: " + e.diagnostics.joinToString("\n") { "${it.id.id} ${it.location.line}: ${it.message}" })
            }
        }

        for (name in names) {
            "$name: the same manifest" {
                Files.readString(build(name).dir.resolve("manifest.json")) shouldBe
                    Files.readString(golden.resolve("$name.json"))
            }
        }
    })
