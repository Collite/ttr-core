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

    /** A recipe that is handed a set, `notes`, and a query that has such a set; a table of `mode: all` decides. */
    val shop: List<Pair<String, String>> by lazy { listOf(shopRecipe, shopRules, shopSchema) }

    private val shopRecipe =
        "hartland/recipes/shop_says.ttrp" to
            """
            uses world "hartland.worlds.hero"
            import hartland.*
            import hartland.automation.*
            import hartland.model.*
            recipe {
                key: order_block.block_id
                candidates blocks(out blocks) target erp ${"\"\"\""}sql
                    SELECT b.block_id, b.state FROM er.entity.order_block b
                ${"\"\"\""}
                context notes given schema handed_notes
                decision verdict(in blocks, in notes) { rules shop_agrees(notes: notes) }
            }
            """.trimIndent()
    private val shopRules =
        "hartland/rules/shop_agrees.ttrp" to
            """
            def schema shop_note { note: text }
            rules shop_agrees(notes: set of shop_note) {
                stop := exists(notes, note = "stop")
                n    := count(notes)
                switch stop; n {
                    mode: all
                    case true; -  : keep    because "the shop says stop"
                    case -; > 0   : release because "{n} notes"
                }
            }
            """.trimIndent()
    private val shopSchema =
        "hartland/automation/handed.ttrm" to
            """
            package hartland.automation
            model automation
            def schema handed_notes { columns: [def column block_id { type: int }, def column note { type: text }] }
            def operation read_notes { kind: query, write: false, request: block_key, response: block_notes, query: order_block_type }
            def operation find_notes { kind: query, write: false, request: remark_in, response: block_notes, query: order_block_type }
            def llm_call note_changes {
                model: "typing-small", prompt: "What does the shop want changed? {remark}", params: { remark: text },
                returns: rows { note: template_list.order_changes }
            }
            def operation type_notes { kind: llm, write: false, request: remark_in, response: block_notes, llm_call: note_changes }
            """.trimIndent()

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

    /** The same, only the errors: for texts that are warned about something else. */
    fun errors(
        steps: String,
        llm: String? = null,
        files: List<Pair<String, String>> = emptyList(),
    ): List<String> {
        val dir = project(CASE to text(steps, llm), *files.toTypedArray())
        return plan(dir, CASE)
            .diagnostics
            .filter { it.severity == org.tatrman.ttrp.diagnostics.Severity.ERROR }
            .map { "${it.id.id} ${it.message}".replace("$dir/", "") }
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
