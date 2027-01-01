// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ChainToPort
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.recipe.RecipeContainers

/**
 * A step without a name whose rows no output takes (`TTRP-CTL-009`), in a container, in a part of a recipe and in its
 * decision. Nobody can read it, so the script would leave it out without a word.
 *
 * The one that an output takes is the last step, where the container has one output and nothing gives it a value by
 * name. This is the rule of the graph builder, and a `display` or a `store` behind the step takes its place there. The
 * two are no such step themselves, for they do their work without a reader.
 */
object UnnamedSteps {
    private val EFFECTS = setOf("display", "store")
    private const val REJECTS = "rejects"

    fun check(document: TtrpDocument): List<TtrpDiagnostic> =
        document.statements
            .flatMap {
                when (it) {
                    is ContainerDecl -> listOf(it)
                    is RecipeDecl -> RecipeContainers.of(it)
                    else -> emptyList()
                }
            }.flatMap(::lost)

    private fun lost(container: ContainerDecl): List<TtrpDiagnostic> {
        // A text in another language has a rule of its own (`TTRP-B-113`, `TTRP-PD-008`).
        val body = container.body as? FlowBody ?: return emptyList()
        val written = container.ports.mapNotNull { port -> port.name.takeIf { port.kind != PortKind.IN } }.toSet()
        val steps =
            body.statements
                .map { step -> (step as? ChainStmt)?.let { ChainToPort.asAssignment(it, written) } ?: step }
                .filter { it is Assignment || it is ChainStmt }
        val given = steps.mapNotNull { (it as? Assignment)?.target }.filter { it in written }.toSet()
        val output =
            container.ports
                .filter { it.kind == PortKind.OUT && it.name != REJECTS }
                .singleOrNull()
                ?.takeIf { it.name !in given }
        val taken = steps.lastOrNull().takeIf { output != null }
        return steps
            .filterIsInstance<ChainStmt>()
            .filter { it !== taken && !it.hasReader() && it.nameAlone() !in given }
            .map {
                TtrpDiagnostic(
                    TtrpDiagnosticId.CTL_009,
                    Severity.ERROR,
                    "nobody gets the rows of this step: it has no name, and no output takes them",
                    it.location,
                )
            }
    }

    /** The name that is the whole step: `rows` once more, behind `rows = …`, loses nothing. */
    private fun ChainStmt.nameAlone(): String? = (chain.elements.singleOrNull() as? DottedRef)?.parts?.singleOrNull()

    /** It ends in a `display` or a `store`, or in the input of another step. */
    private fun ChainStmt.hasReader(): Boolean =
        when (val end = chain.elements.lastOrNull()) {
            is OpCall -> end.name in EFFECTS
            is DottedRef -> chain.elements.size > 1
            else -> true
        }
}
