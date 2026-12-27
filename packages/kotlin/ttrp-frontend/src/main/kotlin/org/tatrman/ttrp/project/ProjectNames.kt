// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.project

import org.tatrman.ttr.metadata.WrittenNames
import org.tatrman.ttr.metadata.model.GrantObject
import org.tatrman.ttr.metadata.model.World
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.RuleProject
import java.nio.file.Files
import java.nio.file.Path

/**
 * The workflows and the recipes of a project by name. A model file cannot say whether the one that a deployment or a
 * grant names exists, for both are written in documents; whoever reads the whole project can, and does.
 *
 * A command over a project hands [of] to the model's own checks. [check] is for whoever has one document open, an editor
 * or a command over that document: its model was loaded without the names.
 */
object ProjectNames {
    /** The names written below [root], and in [open], the text of [openFile] as an editor has it. */
    fun of(
        root: Path,
        open: TtrpDocument? = null,
        openFile: String = "",
    ): WrittenNames {
        val sources =
            (RuleProject.sources(root, "workflow") + RuleProject.sources(root, "recipe"))
                .distinctBy { it.path }
                .map { it.path.toString() to it.document } + listOfNotNull(open?.let { openFile to it })
        return WrittenNames(
            workflows =
                sources
                    .flatMap { (_, d) -> d.statements.filterIsInstance<WorkflowDecl>() }
                    .map { it.name }
                    .toSet(),
            recipes =
                sources
                    .flatMap { (file, d) ->
                        d.statements.filterIsInstance<RecipeDecl>().map { RecipeCatalog.recipeName(it, file) }
                    }.toSet(),
        )
    }

    private class Named(
        val kind: String,
        val name: String,
        val by: String,
        val at: org.tatrman.ttr.parser.model.SourceLocation?,
    )

    /** An error for each deployment and each grant of a workflow or a recipe that the project of [root] does not write. */
    fun check(
        root: Path,
        index: ModelIndex,
        open: TtrpDocument? = null,
        openFile: String = "",
    ): List<TtrpDiagnostic> {
        // Without its `modeler.toml` a directory is no project, and what it does not hold may be elsewhere.
        if (!Files.isRegularFile(root.resolve("modeler.toml"))) return emptyList()
        val named =
            index.objectsByQname.values.filterIsInstance<World>().sortedBy { it.qname.name }.flatMap { w ->
                w.workflowDeployments.mapNotNull { d ->
                    val by = "deployment `${d.qname.name}`"
                    val at = d.sourceLocation ?: w.sourceLocation
                    d.workflow?.let { Named("workflow", it, by, at) } ?: d.recipe?.let { Named("recipe", it, by, at) }
                } +
                    w.workflowGrants.mapNotNull { g ->
                        val kind = if (g.on == GrantObject.WORKFLOW) "workflow" else "recipe"
                        g.name?.let {
                            Named(kind, it, "a grant of `${w.qname.name}`", g.sourceLocation ?: w.sourceLocation)
                        }
                    }
            }
        if (named.isEmpty()) return emptyList()
        val written = of(root, open, openFile)
        // A recipe of the catalog is a model object too.
        val catalog = index.automationAll().filter { it.kind == "recipe" }.map { it.qname.name }
        val known = mapOf("workflow" to written.workflows, "recipe" to written.recipes + catalog)
        return named.filter { it.name !in known.getValue(it.kind) }.map { n ->
            TtrpDiagnostic(
                TtrpDiagnosticId.WF_027,
                Severity.ERROR,
                "${n.by} names the ${n.kind} `${n.name}`, and no document of this project writes it",
                n.at?.let {
                    SourceLocation(it.file, it.line, it.column, it.endLine, it.endColumn, it.offsetStart, it.offsetEnd)
                } ?: SourceLocation.UNKNOWN,
            )
        }
    }
}
