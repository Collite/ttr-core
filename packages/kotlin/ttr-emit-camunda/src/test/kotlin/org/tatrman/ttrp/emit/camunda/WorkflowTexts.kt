// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest
import org.tatrman.ttrp.emit.workflow.WorkflowPieces
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** One replacement in a file of a project: the text [before] is there once. */
internal class Change(
    val file: String,
    val before: String,
    val after: String,
)

/** A project of workflows whose processes the specs read and run. */
internal class WorkflowTexts private constructor(
    private val source: Path,
    private val world: String,
    private val workflows: String,
    val names: List<String>,
) {
    fun request(
        name: String,
        vararg changes: Change,
    ): WorkflowEmitRequest {
        val dir = Files.createTempDirectory("workflows")
        try {
            source.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "[ttrp]\nworld = \"$world\"\n")
            for (c in changes) {
                val text = Files.readString(dir.resolve(c.file))
                check(text.split(c.before).size == 2) { "${c.before} is not once in ${c.file}" }
                Files.writeString(dir.resolve(c.file), text.replace(c.before, c.after))
            }
            val file = dir.resolve("$workflows/$name.ttrp")
            val plan =
                TtrpPipeline(TtrpManifest(world = world, manifestDir = dir), dir)
                    .plan(Files.readString(file), file.toString())
            check(plan.ok) { plan.diagnostics.joinToString("\n") { "${it.location.line}: ${it.message}" } }
            val index = requireNotNull(requireNotNull(plan.frontendReport).modelIndex)
            return WorkflowPieces(index) { error("a process holds no fingerprint of a recipe") }
                .process(plan.workflows.single())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    fun file(
        name: String,
        vararg changes: Change,
    ): String = emit(request(name, *changes))

    companion object {
        fun emit(request: WorkflowEmitRequest): String =
            WorkflowEnginePlugin()
                .emitWorkflow(request)
                .files.values
                .single()
                .decodeToString()

        private fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .map { it.resolve("packages/kotlin").resolve(rel) }
                .first(Files::isDirectory)

        /** The project that releases the blocks of an order. */
        val hero =
            WorkflowTexts(
                locate("ttrp-graph/src/test/resources/fixtures/recipes/hero"),
                "hartland.worlds.hero",
                "hartland/workflows",
                listOf("format_release", "release_blocked_order", "release_order"),
            )

        /** A small project with a call that waits, a loop inside a loop, and every kind of end. */
        val acme =
            WorkflowTexts(
                locate("ttr-emit-camunda/src/test/resources/workflows"),
                "acme.worlds.main",
                "acme/workflows",
                listOf("label_parcel", "ship_parcel", "ship_order"),
            )

        val goldens: Path = locate("ttr-emit-camunda/src/test/resources/goldens").resolve("workflow")

        fun golden(name: String): String = Files.readString(goldens.resolve("$name.bpmn"))
    }
}
