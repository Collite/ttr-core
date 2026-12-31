// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.PackageDecl
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.UsesWorld
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PieceForms
import java.nio.file.Path

/**
 * The workflows of a project and the recipes they name. A project is the directory of its `modeler.toml` and everything
 * below it, as it is for rule sets ([RuleProject]). A recipe is compiled when a workflow first names it.
 */
class WorkflowProject(
    private val root: Path,
    private val index: ModelIndex,
    /** What the checks before these ones find in a document. */
    private val findings: (source: String, file: String) -> List<TtrpDiagnostic>,
    private val compile: (source: String, file: String) -> TtrpPipeline.PlanResult,
) {
    private val recipes = mutableMapOf<String, RecipeLookup?>()
    private val files: Map<String, List<Path>> by lazy {
        RuleProject
            .sources(root, "recipe")
            .mapNotNull { s ->
                s.document.statements
                    .filterIsInstance<RecipeDecl>()
                    .firstOrNull()
                    ?.let { RecipeCatalog.recipeName(it, s.path.toString()) to s.path }
            }.groupBy({ it.first }, { it.second })
    }

    /** The documents with an error that begin a recipe and hold none, by the name of their file. */
    private val misread: Map<String, List<Path>> by lazy {
        val head = Regex("^\\x{FEFF}?[\"']?recipe\\b", RegexOption.MULTILINE)
        RuleProject
            .sources(root, "recipe")
            .filter { RuleProject.isMisread(it) && it.document.statements.none { s -> s is RecipeDecl } }
            .filter { head.containsMatchIn(PieceFiles.read(it.path)) }
            .groupBy({ PieceFiles.nameOf(it.path.toString()) }, { it.path })
    }

    /** The workflows of [open], the text of [openFile], and of every document of the project they run. */
    fun check(
        open: TtrpDocument,
        openFile: String,
    ): WorkflowLibrary {
        val own = RuleProject.pathOf(openFile)
        val others = RuleProject.sources(root, WORD).filterNot { RuleProject.isSame(it.path, own) }
        val declared = open.statements.filterIsInstance<WorkflowDecl>()
        val library =
            WorkflowChecker(index, ::recipe) { PieceForms.unread(root) }.check(
                listOf(open) + others.map { it.document },
                declared.map { it.name }.toSet(),
                { name, file -> RuleProject.begunIn(others, WORD, name, file) },
            ) { file -> others.firstOrNull { it.path.toString() == file }?.let(::isBroken) ?: false }
        return library.ownOf(openFile, declared, foreign(open))
    }

    /** Whether [source] has an error of its own; one that lies in another file, a model's, is not its. */
    private fun isBroken(source: RuleProject.Source): Boolean {
        val file = source.path.toString()
        return (foreign(source.document) + findings(PieceFiles.read(source.path), file))
            .any { it.severity == Severity.ERROR && it.location.file == file }
    }

    private fun recipe(name: String): RecipeLookup? =
        recipes.getOrPut(name) {
            val written = files[name]?.let { (it + misread[name].orEmpty()).sorted() }.orEmpty()
            if (written.size > 1 && !PieceForms.areDerived(written)) {
                return@getOrPut RecipeLookup.Doubled(written.map { it.toString() })
            }
            written.firstOrNull()?.let { path ->
                val plan = compile(PieceFiles.read(path), path.toString())
                if (plan.ok &&
                    plan.recipe != null
                ) {
                    RecipeLookup.Compiled(plan)
                } else {
                    RecipeLookup.Broken(path.toString())
                }
            }
        }

    /** A document of workflows holds nothing that runs by itself. */
    private fun foreign(doc: TtrpDocument): List<TtrpDiagnostic> =
        doc.statements
            // The parser has refused a `package` line.
            .filterNot {
                it is WorkflowDecl || it is SchemaDecl || it is ImportDecl || it is UsesWorld || it is PackageDecl
            }.map {
                TtrpDiagnostic(
                    TtrpDiagnosticId.WF_001,
                    Severity.ERROR,
                    "a document of workflows holds its world, its imports and its schemas beside them, and nothing else",
                    it.location,
                )
            }

    companion object {
        const val WORD = "workflow"
    }
}
