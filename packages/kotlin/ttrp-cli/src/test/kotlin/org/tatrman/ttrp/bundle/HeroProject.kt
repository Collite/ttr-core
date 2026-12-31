// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** The project of `fixtures/recipes/hero`, copied for each build and built with the changes that a test makes. */
internal object HeroProject {
    private val hero: Path by lazy {
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero") }
            .first(Files::exists)
    }

    /** A file of the project as it stands in the fixtures. */
    fun file(name: String): Path = hero.resolve(name)

    /** The file [text]. A change is a file, what stands there once, and what then; of nothing it is a new file. */
    fun build(
        text: String,
        vararg changes: Triple<String, String, String>,
    ): BundleAssembler.BundleResult {
        val dir = Files.createTempDirectory("types")
        hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
        Files.writeString(dir.resolve("modeler.toml"), "")
        for ((file, before, after) in changes) {
            if (before.isEmpty()) {
                Files.createDirectories(dir.resolve(file).parent)
                Files.writeString(dir.resolve(file), after)
                continue
            }
            val was = Files.readString(dir.resolve(file))
            check(was.split(before).size == 2) { "$before is not once in $file" }
            Files.writeString(dir.resolve(file), was.replace(before, after))
        }
        val source = dir.resolve("hartland/$text.ttrp")
        return BundleAssembler("1.0.0").build(
            source = Files.readString(source),
            fileName = source.toString(),
            recipeDir = source.parent,
            pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
            modelsRoot = dir,
            outDir = Files.createTempDirectory("types-bundle"),
        )
    }
}
