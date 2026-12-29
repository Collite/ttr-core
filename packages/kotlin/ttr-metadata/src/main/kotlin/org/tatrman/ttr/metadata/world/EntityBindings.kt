// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query

/**
 * Which bindings of [model] are those of an entity and of an attribute. A binding may write the package of what it names,
 * `shop.er.entity.order`, and the entity is held without one; the file it is defined in says of which package it is. A
 * binding of an entity counts for the one of its package, that of an attribute for every one of the name.
 */
class EntityBindings(
    private val model: Model,
) {
    private val entities =
        model.schemas.values
            .filterIsInstance<ErSchema>()
            .flatMap { it.entities.values }
    private val byEntity = model.mappings.filterIsInstance<Er2DbEntityMapping>().groupBy { bare(it.entity) }
    private val byAttribute = model.mappings.filterIsInstance<Er2DbAttributeMapping>().groupBy { bare(it.attribute) }
    private val entityNames = entities.map { it.qname }.toSet()
    private val attributeNames = entities.flatMap { it.attributes }.map { it.qname }.toSet()
    private val packages = model.packages.values.toSet()

    fun of(entity: Entity): List<Er2DbEntityMapping> {
        val own = model.packages[entity.sourceFile]
        return byEntity[entity.qname].orEmpty().filter {
            it.entity.`package`.isEmpty() || own == null || it.entity.`package` == own
        }
    }

    fun of(attribute: Attribute): List<Er2DbAttributeMapping> = byAttribute[attribute.qname].orEmpty()

    /** The query that [entity] is bound to, or every one of its name; none for an entity on a table or a view. */
    fun queriesOf(entity: Entity): List<Query> =
        of(entity)
            .mapNotNull { (it.target as? MappingTarget.SqlQuery)?.qname }
            .flatMap { target ->
                // A binding may say `db.query` of a query that is loaded under its own schema.
                model.queries[target]?.let(::listOf) ?: model.queries.values.filter { it.qname.name == target.name }
            }.distinct()

    /** An error if a binding means [entity] or an attribute of it, and is written so that it is the binding of nothing. */
    fun check(entity: Entity) {
        val found = of(entity)
        val name = entity.qname.name
        for (b in byEntity.values.flatten()) {
            val other =
                bare(b.entity) in entityNames && (b.entity.`package`.isEmpty() || b.entity.`package` in packages)
            if (b in found || other || !last(b.entity, 1).equals(name, ignoreCase = true)) continue
            lost(b.qname, "entity '$name'", entity.qname)
        }
        for (b in byAttribute.filterKeys { it !in attributeNames }.values.flatten()) {
            val meant = entity.attributes.firstOrNull { last(b.attribute, 2).equals(it.qname.name, ignoreCase = true) }
            if (meant != null) lost(b.qname, "attribute '${meant.qname.name}'", meant.qname)
        }
    }

    private fun lost(
        binding: QualifiedName,
        what: String,
        name: QualifiedName,
    ): Nothing =
        throw IllegalArgumentException(
            "the binding '${binding.name}' does not lead to the $what; write `${name.dotted()}`",
        )

    private companion object {
        fun bare(q: QualifiedName) = if (q.`package`.isEmpty()) q else q.copy(`package` = "")

        /** The last [count] parts of a name as it was written. */
        fun last(
            q: QualifiedName,
            count: Int,
        ) = "${q.namespace}.${q.name}".split('.').takeLast(count).joinToString(".")
    }
}
