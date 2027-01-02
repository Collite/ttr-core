// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttr.metadata.world.ResolvedEngine
import org.tatrman.ttr.metadata.world.ResolvedWorld
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic

/**
 * How the text of a program's container is read depends on the engine that the container names. A database runs an SQL
 * text as it is written, so its reading may leave something out. A Polars script is made from the reading, like a
 * recipe's statement, so there the text is read as a recipe's is: what the steps do not hold is an error, and the
 * rest is in them.
 */
internal object EngineReading {
    class Result(
        val document: TtrpDocument,
        val diagnostics: List<TtrpDiagnostic>,
    )

    /** [doc] with the reading for its engine in each container; the diagnostics are those that this reading adds. */
    fun of(
        doc: TtrpDocument,
        world: ResolvedWorld?,
    ): Result {
        val added = mutableListOf<TtrpDiagnostic>()
        val statements =
            doc.statements.map { statement ->
                val container = statement as? ContainerDecl ?: return@map statement
                val body = container.body as? FragmentBody ?: return@map statement
                val engine = engineOf(container, world)
                val steps = body.decomposition?.asSteps
                if (engine == null || steps == null || !runsSteps(engine)) return@map statement
                added += steps.diagnostics
                container.copy(body = body.copy(decomposition = steps))
            }
        return Result(doc.copy(statements = statements), added)
    }

    /** The engine that [container] names, or null where the world has none of that name. */
    fun engineOf(
        container: ContainerDecl,
        world: ResolvedWorld?,
    ): ResolvedEngine? {
        val target = container.target.parts.last()
        return world?.engines?.firstOrNull { it.qname.name == target }
    }

    /** Whether a program of [engine] is made from the steps of a text, for the engine runs no text of ours. */
    fun runsSteps(engine: ResolvedEngine): Boolean = engine.type == POLARS || engine.extendsRef == POLARS

    /**
     * Whether [engine] is known to end a run where a column of texts stands beside a date. SQL Server casts the texts by
     * itself, so there such a step has an answer.
     */
    fun endsOnTextBesideDate(engine: ResolvedEngine): Boolean =
        runsSteps(engine) || listOfNotNull(engine.type, engine.extendsRef).any { it.startsWith(POSTGRES) }

    private const val POLARS = "polars"
    private const val POSTGRES = "postgres"
}
