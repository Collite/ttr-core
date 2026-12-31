// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.DbColumn
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelObject
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.WhereFilter

/**
 * Which bindings of [model] are those of an entity and of an attribute, and what they lead to. A binding may write the
 * package of what it names, `shop.er.entity.order`, and the entity is held without one; the file it is defined in says of
 * which package it is. A binding of an entity counts for the one of its package, that of an attribute for every one of the
 * name. The target may be written with its package and with its kind, `shop.db.dbo.table.orders`. Then it is that
 * package's object and no other's: the name alone would lead to the table of the name that another package has.
 *
 * This is the one place that compares the names of a binding; whoever wants a binding asks here.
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
    private val files = entities.associate { it.qname to it.sourceFile }
    private val objects by lazy { model.objectByQname() }

    fun of(entity: Entity): List<Er2DbEntityMapping> = ofEntity(entity.qname, model.packages[entity.sourceFile])

    fun of(attribute: Attribute): List<Er2DbAttributeMapping> = ofAttribute(attribute.qname)

    /** Whether [attribute] is bound to an expression, `target: { expression: "…" }`. */
    fun isExpression(attribute: Attribute): Boolean =
        of(attribute).any { it.target is AttributeMappingTarget.Expression }

    /** The bindings of the entity [name], which may have its package. */
    fun ofEntity(name: QualifiedName): List<Er2DbEntityMapping> =
        ofEntity(name, name.`package`.ifEmpty { files[name]?.let(model.packages::get) })

    private fun ofEntity(
        name: QualifiedName,
        own: String?,
    ) = byEntity[bare(name)].orEmpty().filter {
        it.entity.`package`.isEmpty() || own == null || it.entity.`package` == own
    }

    /** The bindings of the attribute [name], which may have its package. */
    fun ofAttribute(name: QualifiedName): List<Er2DbAttributeMapping> = byAttribute[bare(name)].orEmpty()

    /**
     * The name of the object of the model that a binding's target [written] leads to; [written] if there is none, or if
     * the object of the name is that of another package.
     */
    fun target(written: QualifiedName): QualifiedName =
        readings(written).firstOrNull { name -> objects[name]?.let { inPackage(written, it) } ?: false } ?: written

    /**
     * Whether [found], an object of the name that [written] has, is of the package that [written] has too. It is when
     * one of the two has none: a file at the root has none, and so has a model that was not loaded from files. But one
     * without a package is not meant where the package that [written] has defines the name as well.
     */
    fun inPackage(
        written: QualifiedName,
        found: ModelObject,
    ): Boolean {
        val own = packageOf(found)
        return when (written.`package`) {
            "", own -> true
            else -> own.isEmpty() && written.`package` !in sharers(found)
        }
    }

    /** The packages that define the name of [found], if several do; of a column that is the name of its table. */
    private fun sharers(found: ModelObject) = model.sharedNames[(found as? DbColumn)?.table ?: found.qname].orEmpty()

    private fun packageOf(found: ModelObject) =
        found.qname.`package`.ifEmpty { model.packages[found.sourceFile].orEmpty() }

    /** The query that [entity] is bound to, or every one of its name; none for an entity on a table or a view. */
    fun queriesOf(entity: Entity): List<Query> =
        of(entity)
            .mapNotNull { (it.target as? MappingTarget.SqlQuery)?.qname }
            .flatMap(::queries)
            .distinct()

    /** A binding may say `db.query` of a query that is loaded under its own schema. */
    private fun queries(target: QualifiedName): List<Query> = named(target).filter { inPackage(target, it) }

    /** The queries of the name [target], whatever its package. */
    private fun named(target: QualifiedName): List<Query> =
        model.queries[target]?.let(::listOf) ?: model.queries.values.filter { it.qname.name == target.name }

    /**
     * An error if a binding means [entity] or an attribute of it and is written so that it is the binding of nothing,
     * if its target has a package in front that is not that of what the model has under the name, or if one of them is
     * bound to two things, for nobody has said which one counts.
     */
    fun check(entity: Entity) {
        checkFound(entity)
        for (m in of(entity)) {
            when (val t = m.target) {
                is MappingTarget.Table -> checkPackage(m.qname, t.qname, relations(t.qname))
                is MappingTarget.View -> checkPackage(m.qname, t.qname, relations(t.qname))
                is MappingTarget.SqlQuery -> checkPackage(m.qname, t.qname, named(t.qname))
            }
        }
        for (m in entity.attributes.flatMap(::of)) {
            val column = (m.target as? AttributeMappingTarget.Column)?.qname ?: continue
            checkPackage(m.qname, column, relations(column).ifEmpty { behind(column) })
        }
        val filtered = of(entity).distinctBy { led(it.target) to it.whereFilter?.let(::condition) }
        one("entity '${entity.qname.name}'", filtered.map { it.qname })
        for (a in entity.attributes) {
            val columns =
                of(a).distinctBy { m ->
                    (m.target as? AttributeMappingTarget.Column)?.let { target(it.qname) }
                        ?: m.target
                }
            one("attribute '${a.qname.name}'", columns.map { it.qname })
        }
    }

    /** What the model has under the name [written], whatever its package. */
    private fun relations(written: QualifiedName): List<ModelObject> = readings(written).mapNotNull(objects::get)

    /** The table, view or query of which [column] names a column. The model has no columns of a query. */
    private fun behind(column: QualifiedName): List<ModelObject> {
        val relation = bare(column).let { it.copy(name = it.name.substringBeforeLast('.')) }
        return relations(relation).ifEmpty { named(relation) }
    }

    /**
     * An error if the target [written] of [binding] has a package and none of [found], which the model has under the
     * name, is of it. A name that the model does not have at all is no question of packages.
     */
    private fun checkPackage(
        binding: QualifiedName,
        written: QualifiedName,
        found: List<ModelObject>,
    ) {
        val kept = found.firstOrNull() ?: return
        if (found.any { inPackage(written, it) }) return
        val own = packageOf(kept)
        val wrong = "the binding '${binding.name}' leads to '${whole(written)}', and "
        val name = ((kept as? DbColumn)?.table ?: kept.qname).dotted()
        val packages = sharers(kept).filter { it.isNotEmpty() }
        require(own.isNotEmpty()) {
            wrong + "a file without a package declares '$name' too: the model keeps that one; give it another name"
        }
        require(written.`package` !in packages) {
            wrong + (if (packages.size == 2) "both packages, " else "the packages ") +
                packages.joinToString(" and ") { "'$it'" } +
                ", declare '$name': the model keeps that of '$own'; give one of them another name"
        }
        throw IllegalArgumentException(
            wrong + "the model has '${kept.qname.dotted()}' from the package '$own'; " +
                "write `${whole(written.copy(`package` = own))}`",
        )
    }

    private fun whole(q: QualifiedName) = if (q.`package`.isEmpty()) q.dotted() else "${q.`package`}.${q.dotted()}"

    /** [bindings] are those of [what] that differ in what they lead to. */
    private fun one(
        what: String,
        bindings: List<QualifiedName>,
    ) = require(bindings.size < 2) {
        "the $what is bound twice, by '${bindings[0].name}' and '${bindings[1].name}'; keep one binding"
    }

    private fun led(target: MappingTarget): Any =
        when (target) {
            is MappingTarget.Table -> "table" to target(target.qname)
            is MappingTarget.View -> "view" to target(target.qname)
            is MappingTarget.SqlQuery ->
                "query" to queries(target.qname).map { it.qname }.ifEmpty { listOf(target.qname) }
        }

    /** What a filter says, wherever it stands. */
    private fun condition(filter: WhereFilter): Any =
        when (filter) {
            is WhereFilter.Sql -> filter.sql
            is WhereFilter.Fields -> filter.fields
        }

    private fun checkFound(entity: Entity) {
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

    internal companion object {
        private val KIND = Regex("^(?:table|view)\\.")

        /** How the name of a table, a view or a column of one may be meant, the likeliest first. */
        fun readings(written: QualifiedName): List<QualifiedName> {
            val bare = bare(written)
            val plain = bare.copy(name = bare.name.replaceFirst(KIND, ""))
            return listOf(written, bare, plain).distinct()
        }

        private fun bare(q: QualifiedName) = if (q.`package`.isEmpty()) q else q.copy(`package` = "")

        /** The last [count] parts of a name as it was written. */
        private fun last(
            q: QualifiedName,
            count: Int,
        ) = "${q.namespace}.${q.name}".split('.').takeLast(count).joinToString(".")
    }
}
