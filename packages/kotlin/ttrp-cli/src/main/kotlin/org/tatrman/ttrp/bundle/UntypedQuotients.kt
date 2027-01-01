// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.sql.SqlGraphEmitter
import org.tatrman.ttrp.graph.TtrpPipeline

/**
 * The divisions in the steps of a program on PostgreSQL where the type of a column is not known. The build, `ttrp
 * check` and the editor ask here. The types are those that the statements are written with. One is told for each
 * container. A recipe has its own check, TTRP-EXP-008.
 */
object UntypedQuotients {
    fun of(plan: TtrpPipeline.PlanResult): List<TtrpDiagnostic> {
        val graph = plan.graph ?: return emptyList()
        val bound = plan.bound ?: return emptyList()
        val islands = plan.exec?.islands.orEmpty()
        if (plan.recipe != null) return emptyList()
        val parameters = plan.params.associate { it.name to it.type.substringBefore('(').trim() }
        val found =
            islands
                .mapNotNull { island -> graph.containers[island.id]?.let { it to island } }
                .filter { (container, _) -> container.verbatimFragment == null }
                .mapNotNull { (container, island) ->
                    try {
                        val sqlText = island.invocation == BundleAssembler.SQL_TEXT
                        SqlGraphEmitter(graph, bound, sqlText = sqlText, parameters = parameters)
                            .plansByOutput(container)
                        null
                    } catch (e: TtrpEmitException) {
                        // What else a statement cannot be made for is told by the build.
                        val at = e.location.takeIf { e.id == EmitDiagnosticId.UNTYPED_QUOTIENT }
                        at?.let { TtrpDiagnostic(TtrpDiagnosticId.EXP_010, Severity.ERROR, e.detail, it) }
                    }
                }
        return plan.frontendReport?.barePlaces?.of(found) ?: found
    }
}
