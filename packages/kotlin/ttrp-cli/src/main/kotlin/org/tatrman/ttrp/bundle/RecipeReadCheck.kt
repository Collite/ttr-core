// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.resolve.ModelIndex

/**
 * The queries behind the entities a recipe reads: one that cannot be read, for the manifest could not say what the recipe
 * reads and nobody could run it; and a shared one that does not return a column its entity has.
 */
internal object RecipeReadCheck {
    fun check(
        graph: TtrpGraph,
        model: RecipeModel,
        index: ModelIndex,
    ): List<TtrpDiagnostic> {
        val reads = RecipeReads(index)
        val shared = model.contexts.mapNotNull { it.shared }.associateBy { it.entity }
        return loads(graph).flatMap { (name, at) ->
            index.objectsByQname.values.filterIsInstance<Entity>().filter { it.qname.name == name }.flatMap { entity ->
                val target = index.bindingTarget(entity) as? Query
                val query = target?.qname?.name
                val context = shared[name]
                try {
                    ModelReads(index.snapshot.model).checkBound(entity)
                } catch (e: IllegalArgumentException) {
                    return@flatMap listOf(error(e.message.orEmpty(), context?.location ?: at))
                }
                try {
                    reads.behind(entity)
                    target?.let { ModelReads(index.snapshot.model).of(it) }
                    if (context == null) {
                        emptyList()
                    } else {
                        reads.missing(entity).map { (attribute, column) ->
                            error(
                                "the query `$query` returns no column `$column`, which `$attribute` of the entity " +
                                    "`$name` is",
                                context.location,
                            )
                        }
                    }
                } catch (e: IllegalArgumentException) {
                    val behind = if (context == null) ", which the entity `$name` is," else ""
                    listOf(error("the query `$query`$behind cannot be read: ${e.message}", context?.location ?: at))
                }
            }
        }
    }

    /** Every entity the graph loads, with the first place that does. */
    private fun loads(graph: TtrpGraph): Map<String, SourceLocation> =
        graph.nodes.values
            .filterIsInstance<Load>()
            .mapNotNull { load ->
                val name = graph.loadSources[load.id]?.objectQname ?: return@mapNotNull null
                if (name.startsWith("er.")) name.substringAfterLast('.') to load.location else null
            }.groupBy({ it.first }, { it.second })
            .mapValues { it.value.first() }

    private fun error(
        message: String,
        at: SourceLocation,
    ) = TtrpDiagnostic(TtrpDiagnosticId.REC_105, Severity.ERROR, message, at, suggestedAlternative = null)
}
