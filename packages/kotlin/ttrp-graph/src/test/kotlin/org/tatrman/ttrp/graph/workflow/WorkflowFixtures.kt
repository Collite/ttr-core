// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** The project that releases a blocked order, with the operations of `fixtures/workflows` beside its own. */
object WorkflowFixtures {
    private fun locate(rel: String): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("packages/kotlin/ttrp-graph/src/test/resources/fixtures").resolve(rel) }
            .first(Files::isDirectory)

    val hero: Path by lazy { locate("recipes/hero") }

    /** A copy of the project; [files] are written over it. */
    fun project(vararg files: Pair<String, String>): Path {
        val dir = Files.createTempDirectory("workflows")
        hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
        locate("workflows").toFile().copyRecursively(dir.resolve("hartland/automation").toFile(), overwrite = true)
        Files.writeString(dir.resolve("modeler.toml"), "")
        for ((name, text) in files) {
            Files.createDirectories(dir.resolve(name).parent)
            Files.writeString(dir.resolve(name), text)
        }
        return dir
    }

    fun plan(
        dir: Path,
        file: String,
    ): TtrpPipeline.PlanResult {
        val path = dir.resolve(file)
        return TtrpPipeline(TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir), dir)
            .plan(Files.readString(path), path.toString())
    }

    const val CASE = "hartland/workflows/case.ttrp"

    /** A document with the workflow `case` of [steps]; [llm] is its header, [more] what stands beside it. */
    fun text(
        steps: String,
        llm: String? = null,
        more: String = "",
    ): String =
        """
        |uses world "hartland.worlds.hero"
        |import hartland.*
        |import hartland.automation.*
        |
        |def schema ask    { order: int, block: int, note: text }
        |def schema answer { outcome: text }
        |
        |workflow case_under_test {
        |    request: ask
        |    result: answer
        |    ${llm?.let { "llm: $it" } ?: ""}
        |${steps.trimIndent()}
        |}
        |${more.trimIndent()}
        """.trimMargin()

    /** What the checks say of it: each finding as its number, line of [steps] and message. */
    fun findings(
        steps: String,
        llm: String? = null,
        more: String = "",
        files: List<Pair<String, String>> = emptyList(),
    ): List<String> {
        val dir = project(CASE to text(steps, llm, more), *files.toTypedArray())
        return plan(dir, CASE).diagnostics.map { "${it.id.id} ${it.message}".replace("$dir/", "") }
    }

    fun checked(
        steps: String,
        llm: String? = null,
        more: String = "",
    ): CheckedWorkflow {
        val dir = project(CASE to text(steps, llm, more))
        val p = plan(dir, CASE)
        check(p.ok) { p.diagnostics.joinToString("\n") { "${it.id.id} ${it.location.line}: ${it.message}" } }
        return p.workflows.first()
    }
}
