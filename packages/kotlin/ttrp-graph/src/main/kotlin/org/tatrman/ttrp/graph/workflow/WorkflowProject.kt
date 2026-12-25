// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.RecipeDecl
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
import java.nio.file.Files
import java.nio.file.Path

/**
 * The workflows of a project and the recipes they name. A project is the directory of its `modeler.toml` and everything
 * below it, as it is for rule sets ([RuleProject]). A recipe is compiled when a workflow first names it.
 */
class WorkflowProject(
    private val root: Path,
    private val index: ModelIndex,
    private val compile: (source: String, file: String) -> TtrpPipeline.PlanResult,
) {
    private val recipes = mutableMapOf<String, RecipeLookup?>()
    private val files: Map<String, Path> by lazy {
        RuleProject
            .sources(root, "recipe")
            .mapNotNull { s ->
                s.document.statements
                    .filterIsInstance<RecipeDecl>()
                    .firstOrNull()
                    ?.let { RecipeCatalog.recipeName(it, s.path.toString()) to s.path }
            }.distinctBy { it.first }
            .toMap()
    }

    /** The workflows of [open], the text of [openFile], and of every document of the project they run. */
    fun check(
        open: TtrpDocument,
        openFile: String,
    ): WorkflowLibrary {
        val own = Path.of(openFile.removePrefix("file://")).toAbsolutePath().normalize()
        val others = RuleProject.sources(root, WORD).filter { it.path != own }.map { it.document }
        val names = open.statements.filterIsInstance<WorkflowDecl>().map { it.name }
        val library = WorkflowChecker(index, ::recipe).check(listOf(open) + others, names.toSet())
        return library.copy(diagnostics = library.diagnosticsOf(openFile) + foreign(open))
    }

    private fun recipe(name: String): RecipeLookup? =
        recipes.getOrPut(name) {
            files[name]?.let { path ->
                val plan = compile(Files.readString(path), path.toString())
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
            .filterNot { it is WorkflowDecl || it is SchemaDecl || it is ImportDecl || it is UsesWorld }
            .map {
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
