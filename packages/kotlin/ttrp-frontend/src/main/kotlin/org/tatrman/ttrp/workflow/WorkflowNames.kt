// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.workflow

import org.tatrman.ttr.metadata.model.GrantObject
import org.tatrman.ttr.metadata.model.World
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.RuleProject
import java.nio.file.Files
import java.nio.file.Path

/**
 * The workflows of a project by name. A model file cannot say whether `workflow: release_order` of a deployment or a
 * grant exists, for a workflow is written in a `.ttrp` document; whoever reads the whole project can, and does.
 */
object WorkflowNames {
    private const val WORD = "workflow"

    /** The names written below [root], and in [open], a document as an editor has it. */
    fun of(
        root: Path,
        open: TtrpDocument? = null,
    ): Set<String> =
        (RuleProject.sources(root, WORD).map { it.document } + listOfNotNull(open))
            .flatMap { it.statements.filterIsInstance<WorkflowDecl>() }
            .map { it.name }
            .toSet()

    /** An error for each deployment and each grant of a workflow that the project of [root] does not write. */
    fun check(
        root: Path,
        index: ModelIndex,
        open: TtrpDocument? = null,
    ): List<TtrpDiagnostic> {
        // Without its `modeler.toml` a directory is no project, and what it does not hold may be elsewhere.
        if (!Files.isRegularFile(root.resolve("modeler.toml"))) return emptyList()
        val named =
            index.objectsByQname.values.filterIsInstance<World>().sortedBy { it.qname.name }.flatMap { w ->
                w.workflowDeployments.map {
                    Triple(it.workflow, "deployment `${it.qname.name}`", it.sourceLocation ?: w.sourceLocation)
                } +
                    w.workflowGrants.filter { it.on == GrantObject.WORKFLOW }.mapNotNull { g ->
                        g.name?.let { Triple(it, "a grant of `${w.qname.name}`", g.sourceLocation ?: w.sourceLocation) }
                    }
            }
        if (named.isEmpty()) return emptyList()
        val known = of(root, open)
        return named.filter { it.first !in known }.map { (name, what, at) ->
            TtrpDiagnostic(
                TtrpDiagnosticId.WF_027,
                Severity.ERROR,
                "$what names the workflow `$name`, and no document of this project writes it",
                at?.let {
                    SourceLocation(it.file, it.line, it.column, it.endLine, it.endColumn, it.offsetStart, it.offsetEnd)
                } ?: SourceLocation.UNKNOWN,
            )
        }
    }
}
