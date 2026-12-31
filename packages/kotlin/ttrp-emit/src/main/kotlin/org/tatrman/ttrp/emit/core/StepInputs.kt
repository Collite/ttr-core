// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.core

import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Except
import org.tatrman.ttrp.graph.model.Intersect
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortKind
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.Store
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.model.Union

/**
 * Each step of a container has its tables, and they are steps or inputs of the same container. The graph refuses a
 * name that is no table where it reads the text. This is the last look before a statement or a script is made, so that
 * a step that comes here without a table is told with its operation and its place, on every engine.
 */
object StepInputs {
    /** Checks the [steps] of [container] that something is made from. */
    fun check(
        graph: TtrpGraph,
        container: Container,
        steps: List<Node>,
    ) {
        val own = container.memberIds.toSet() + container.id
        val edges = graph.edges.filter { it.kind == EdgeKind.DATA }.groupBy { it.to.nodeId }
        for (step in steps) {
            val fed = edges[step.id].orEmpty()
            val other = fed.map { it.from.nodeId }.firstOrNull { it !in own && graph.nodes[it] !is Load }
            if (other != null) {
                val name = graph.nodes[other]?.label ?: other
                refuse(step, container, "reads `$name`, which is no step and no input of `${container.label}`")
            }
            // A SELECT without a FROM is told by the engine that cannot run it.
            if (countsItsOwn(step) || (step is Project && fed.isEmpty())) continue
            val missing =
                step
                    .ports()
                    .filter { it.direction == PortDirection.IN && it.kind == PortKind.DATA }
                    .firstOrNull { port -> fed.none { it.to.port == port.name } }
            if (missing != null) {
                val side = if (missing.name == PortNames.IN) "" else "${missing.name} "
                refuse(step, container, "has no ${side}table in `${container.label}`")
            }
        }
    }

    /** A union has as many tables as it was given, and a sink may be left without rows. */
    private fun countsItsOwn(step: Node): Boolean =
        step is Union || step is Intersect || step is Except || step is Store || step is Display

    private fun refuse(
        step: Node,
        container: Container,
        what: String,
    ): Nothing =
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail = "`${step::class.simpleName?.lowercase()}` ('${step.label}') $what",
            location = step.location,
        )
}
