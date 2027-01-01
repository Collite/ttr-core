// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttr.metadata.world.ResolvedEngine
import org.tatrman.ttr.metadata.world.ResolvedWorld
import org.tatrman.ttrp.ast.ChainElem
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.ParamDecl
import org.tatrman.ttrp.ast.ReadOtherwise
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TableInText
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.expr.Column

/**
 * The places of a program's SQL texts that its database reads otherwise than we do ([ReadOtherwise]). The engine of the
 * container decides which of them count. A name is a column where its table has one, as far as the model and the program
 * say it; of a table that they do not know nothing is said.
 */
internal class DatabaseTexts(
    private val doc: TtrpDocument,
    private val world: ResolvedWorld?,
    /** The columns of each value of the program itself, and of each table that is loaded, by its place. */
    private val values: Map<String, List<Column>?>,
    private val loaded: Map<SourceLocation, List<Column>>,
    /** The columns of a table of the model by its full name, for a table that the text reads and no step loads. */
    private val modelled: (String) -> List<Column>?,
) {
    private val parameters =
        doc.statements
            .filterIsInstance<ParamDecl>()
            .map { it.name }
            .toSet()

    fun check(): List<TtrpDiagnostic> = doc.statements.filterIsInstance<ContainerDecl>().flatMap { check(it) }

    private fun check(container: ContainerDecl): List<TtrpDiagnostic> {
        val places = (container.body as? FragmentBody)?.decomposition?.readOtherwise.orEmpty()
        val engine = EngineReading.engineOf(container, world)
        if (places.isEmpty() || engine == null) return emptyList()
        return places
            .filter { counts(it, container, engine) }
            .map { it.diagnostic }
    }

    private fun counts(
        place: ReadOtherwise,
        container: ContainerDecl,
        engine: ResolvedEngine,
    ): Boolean {
        if (place.postgresOnly && !isPostgres(engine)) return false
        if (place.parameter != null && place.parameter in parameters) return false
        val column = place.column ?: return true
        val tables = column.tables.map { columnsOf(it, container) ?: return false }
        return tables.flatten().none { it.name.equals(column.name, ignoreCase = true) }
    }

    /** An engine that names no type gets PostgreSQL's statements. */
    private fun isPostgres(engine: ResolvedEngine): Boolean =
        (engine.type ?: "postgres") in setOf("postgres", "postgresql")

    private fun columnsOf(
        table: TableInText,
        container: ContainerDecl,
    ): List<Column>? =
        loaded[table.location]
            ?: feed(container.name, table.name)?.let { columnsOf(it) }
            ?: modelled(table.name)

    private fun columnsOf(feed: ChainElem): List<Column>? =
        when (feed) {
            is DottedRef -> feed.parts.singleOrNull()?.let { values[it] }
            is OpCall -> if (feed.name == "load") loaded[feed.location] else null
            else -> null
        }

    /** What the program writes before the arrow to [port] of [container]. */
    private fun feed(
        container: String,
        port: String,
    ): ChainElem? =
        doc.statements
            .filterIsInstance<ChainStmt>()
            .flatMap { it.chain.elements.zipWithNext() }
            .firstOrNull { (_, to) -> (to as? DottedRef)?.parts == listOf(container, port) }
            ?.first
}
