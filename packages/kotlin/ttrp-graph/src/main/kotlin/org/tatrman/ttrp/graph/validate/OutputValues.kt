// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.validate

import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.model.outputs

/**
 * An output of a container that somebody reads has a value (`TTRP-CTL-008`). The last step is the value of a
 * container's only output. Where there are several, each is given its value by name, for nothing says which of them the
 * last step is. An output that nobody reads may stay without one.
 */
object OutputValues {
    /**
     * The outputs without a value that an arrow of [graph] reads, each once and at its container. In a recipe
     * ([ofRecipe]) an island without steps runs outside the graph, as a call or a model's turn does: it is not judged.
     */
    fun missing(
        graph: TtrpGraph,
        ofRecipe: Boolean = false,
    ): List<TtrpDiagnostic> =
        graph.edges
            .filter { it.kind == EdgeKind.DATA }
            .map { it.from }
            .distinct()
            .mapNotNull { output ->
                val container = graph.containers[output.nodeId] ?: return@mapNotNull null
                if (ofRecipe && container.memberIds.isEmpty()) return@mapNotNull null
                if (isOpaque(container) || isInput(container, output.port)) return@mapNotNull null
                if (output.port in container.portMapping) return@mapNotNull null
                TtrpDiagnostic(
                    TtrpDiagnosticId.CTL_008,
                    Severity.ERROR,
                    lack(container, output.port),
                    container.location,
                )
            }

    private fun lack(
        container: Container,
        port: String,
    ): String {
        val read = "`${container.label}.$port` is read and"
        return when {
            container.declaredPorts.any { it.name == port } -> "$read has no value"
            container.declaredPorts.outputs().isEmpty() -> "`${container.label}` is read and has no output"
            else -> "$read `${container.label}` has no output of this name"
        }
    }

    /** A text that was not taken apart: what its outputs are is not known here. */
    private fun isOpaque(container: Container) =
        container.fragment != null && container.memberIds.isEmpty() && container.portMapping.isEmpty()

    /** The steps of a container read its inputs by arrows of the same graph. */
    private fun isInput(
        container: Container,
        port: String,
    ) = container.declaredPorts.any { it.name == port && it.direction == PortDirection.IN }
}
