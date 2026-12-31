// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.world.ResolvedWorld
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.resolve.RecipePlacement

/**
 * Whether what is read can be found in the database: the entity has a binding, that names an object of the model, and the
 * object has the columns. Only a build asks this. Whoever has a bundle already takes its fingerprints and refuses nothing.
 */
internal class BoundReads(
    private val index: ModelIndex,
    private val world: ResolvedWorld?,
) {
    /** What is wrong with the entities that queries read, each query with one that it reads, in words. */
    fun wrong(readers: List<Pair<Query, Entity>>): List<String> =
        readers
            .flatMap { (query, entity) ->
                val by = "`${query.qname.name}`"
                val lost = if (held(entity)) null else index.unreachable(entity, world)
                listOfNotNull(lost?.let { "$by reads `${entity.qname.name}`, which $it" }) + columns(by, entity)
            }.distinct()

    /** The columns that [entity], which [by] reads, is bound to and its table does not have, in words. */
    fun columns(
        by: String,
        entity: Entity,
    ): List<String> =
        index.strayColumns(entity).map { (attribute, column) ->
            "$by reads `${entity.qname.name}`, whose attribute `${attribute.qname.name.substringAfterLast('.')}` is " +
                "bound to `$column`, no column of its table in the model"
        }

    /** A storage of the world holds [entity] itself, as it does the verdicts, so nobody binds it. */
    private fun held(entity: Entity): Boolean =
        index.erToDb(entity.qname).dbQname == null &&
            (world?.let { RecipePlacement.writable(entity.qname.dotted(), it) } ?: index.isAutomationStdlib(entity))
}
