// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import java.nio.file.Files
import java.nio.file.Path

/**
 * The programs and their deployments that the recipe fixtures had until grammar 0.23 removed both. They still load, so
 * a spec that reads the loaded shapes adds them to its own copy of a model.
 */
object ProgramFixtures {
    private fun locate(rel: String): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve(rel) }
            .first { Files.isDirectory(it) }

    val core: Path by lazy { locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/programs") }

    val engine: Path by lazy {
        locate(
            "packages/kotlin/ttrp-frontend/src/test/resources/recipes/hartland-engine-programs",
        )
    }

    /** Adds [from]'s programs and deployments to the model whose `hartland` package directory is [hartland]. */
    fun addTo(
        hartland: Path,
        from: Path,
    ) {
        Files.copy(from.resolve("programs.ttrm"), hartland.resolve("automation/programs.ttrm"))
        val demo = hartland.resolve("worlds/demo.ttrm")
        val world = Files.readString(demo)
        val deployments = Files.readString(from.resolve("deployments.txt"))
        Files.writeString(demo, world.substring(0, world.lastIndexOf('}')) + deployments + "}\n")
    }

    /** A copy of the model root [model] with [from]'s programs and deployments. */
    fun copyWith(
        model: Path,
        to: Path,
        from: Path,
    ): Path {
        Files.walk(model).use { paths ->
            paths.forEach { p ->
                val target = to.resolve(model.relativize(p).toString())
                if (Files.isDirectory(p)) Files.createDirectories(target) else Files.copy(p, target)
            }
        }
        addTo(to.resolve("hartland"), from)
        return to
    }
}
