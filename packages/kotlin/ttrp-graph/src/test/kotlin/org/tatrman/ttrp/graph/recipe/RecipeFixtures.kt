// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * The recipe-checker specs' driver (AU-core-P1): the hartland model of `fixtures/recipes/model` (ttr-demo's public
 * model, with 0.16's world members, `states:` and the automation package of design 17), the shared `17` recipes of
 * ttrp-frontend's test resources, and this module's negatives.
 */
object RecipeFixtures {
    private fun locate(rel: String): Path {
        var dir: Path? = Path.of("").toAbsolutePath()
        while (dir != null) {
            val c = dir.resolve(rel)
            if (Files.isDirectory(c)) return c
            dir = dir.parent
        }
        error("could not locate $rel from ${Path.of("").toAbsolutePath()}")
    }

    val root: Path by lazy { locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes") }

    /** ttrp-frontend's shared `17` recipes (AU-core-P0 S0.1). */
    val shared: Path by lazy { locate("packages/kotlin/ttrp-frontend/src/test/resources/recipes") }

    val SEVENTEEN = listOf("release_order.ttrp", "decide_return.ttrp", "monitor_inbound.ttrp", "settle.ttrp")

    private val pipeline by lazy {
        TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = root), root.resolve("model"))
    }

    /**
     * The model with the programs and their deployments of `programs/`. Grammar 0.23 removed both, but they load, so
     * the checks that read a program still answer beside the refusal.
     */
    private val programs by lazy {
        val dir = Files.createTempDirectory("recipes-with-programs")
        val model = root.resolve("model")
        Files.walk(model).use { paths ->
            paths.forEach { p ->
                val to = dir.resolve("model").resolve(model.relativize(p).toString())
                if (Files.isDirectory(p)) Files.createDirectories(to) else Files.copy(p, to)
            }
        }
        Files.copy(root.resolve("programs/programs.ttrm"), dir.resolve("model/hartland/automation/programs.ttrm"))
        val demo = dir.resolve("model/hartland/worlds/demo.ttrm")
        val world = Files.readString(demo)
        val deployments = Files.readString(root.resolve("programs/deployments.txt"))
        Files.writeString(demo, world.substring(0, world.lastIndexOf('}')) + deployments + "}\n")
        TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
    }

    /** The model with the queries and schemas of `shared/` in it. */
    private val sharedPipeline by lazy { sharedPipeline() }

    /** The model with the shared contexts: [change] writes each text of theirs, and [orders] that of the orders. */
    fun sharedPipeline(
        orders: (String) -> String = { it },
        change: (String) -> String = { it },
    ): TtrpPipeline {
        val dir = Files.createTempDirectory("recipes-with-shared-contexts")
        root.resolve("model").toFile().copyRecursively(dir.resolve("model").toFile())
        root.resolve("shared").toFile().copyRecursively(dir.resolve("model/hartland/shared").toFile())
        Files.copy(root.resolve("rule_sets.ttrp"), dir.resolve("rule_sets.ttrp"))
        Files.copy(root.resolve("shared/typing_rules.ttrp"), dir.resolve("typing_rules.ttrp"))
        dir.resolve("model/hartland/er/orders.ttrm").let { Files.writeString(it, orders(Files.readString(it))) }
        Files.list(dir.resolve("model/hartland/shared")).use { all ->
            all.filter { "$it".endsWith(".ttrm") }.forEach { Files.writeString(it, change(Files.readString(it))) }
        }
        return TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
    }

    fun planShared(
        source: String,
        fileName: String,
    ): TtrpPipeline.PlanResult = sharedPipeline.plan(source, fileName)

    fun plan(
        source: String,
        fileName: String,
    ): TtrpPipeline.PlanResult = pipeline.plan(source, fileName)

    /** What the checker says of a recipe that a program runs, but the refusal of the programs themselves. */
    fun findingsWithPrograms(
        source: String,
        fileName: String,
    ): List<TtrpDiagnostic> {
        val r = programs.plan(source, fileName)
        check(!r.ok && r.diagnostics.any { it.id == TtrpDiagnosticId.CUT_019 }) { "a program must refuse the recipe" }
        return findings(r).filter { it.id !in setOf(TtrpDiagnosticId.CUT_019, TtrpDiagnosticId.CUT_020) }
    }

    fun negativeWithPrograms(name: String): List<TtrpDiagnostic> =
        findingsWithPrograms(Files.readString(root.resolve("negative/$name")), "negative/$name")

    fun sharedRecipe(name: String): TtrpPipeline.PlanResult = plan(Files.readString(shared.resolve(name)), name)

    fun fixture(name: String): TtrpPipeline.PlanResult = plan(Files.readString(root.resolve(name)), name)

    fun negative(name: String): TtrpPipeline.PlanResult = fixture("negative/$name")

    /** Everything the checker said, but the P2 guard rail (a recipe does not compile to a bundle until AU-core-P2). */
    fun findings(r: TtrpPipeline.PlanResult): List<TtrpDiagnostic> =
        r.diagnostics.filter {
            it.id !=
                TtrpDiagnosticId.REC_099
        }

    /** A recipe written inline: the imports + the world of the fixture, then [body] inside `recipe { }`. */
    fun inline(
        body: String,
        name: String = "inline.ttrp",
    ): TtrpPipeline.PlanResult =
        plan(
            """
            |uses world "hartland.worlds.demo"
            |import hartland.*
            |import hartland.automation.*
            |
            |recipe {
            |${body.trimIndent()}
            |}
            |
            """.trimMargin(),
            name,
        )
}
