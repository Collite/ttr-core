// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.world.EntityBindings
import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.plan.v1.SchemaCode as WireSchema

/**
 * What an entity over a query of the entity level reads itself. Whoever runs a recipe expands such an entity to the text
 * of its query and checks every entity in it, so the manifest's list has them too. A query over tables is not expanded, but
 * it may read one of the entity level, and so may the condition of a binding.
 */
internal class RecipeReads(
    private val index: ModelIndex,
) {
    private val model = index.snapshot.model
    private val bindings = EntityBindings(model)
    private val rows = ModelReads(model)
    private val handle by lazy { SnapshotQueryHandle(model, SchemaCode.ER) }

    /** The entities behind [entity], through queries on queries, as `er.entity.<name>`; none for one on a table. */
    fun behind(entity: Entity): Set<String> {
        val found = sortedSetOf<String>()
        val open = ArrayDeque(listOf(entity))
        val seen = mutableSetOf(entity.qname)
        while (open.isNotEmpty()) {
            val next = open.removeFirst()
            val plans =
                try {
                    // the condition of its binding and a query over tables may read queries of the entity level too
                    listOfNotNull(plan(next)) + rows.entityQueriesByTables(next).map { plan(it) }
                } catch (e: IllegalArgumentException) {
                    if (next === entity) throw e
                    // The translator leaves an entity as it stands when its own query cannot be read, and says nothing.
                    val query =
                        bindings
                            .queriesOf(next)
                            .firstOrNull()
                            ?.qname
                            ?.name
                    val what = if (query == null) "the condition of the binding of" else "the query `$query` behind"
                    throw IllegalArgumentException("$what `${next.qname.name}`: ${e.message}")
                }
            val reads = sortedSetOf<String>().also { all -> plans.forEach { visit(it, all) } }
            found += reads
            open +=
                index.objectsByQname.values.filterIsInstance<Entity>().filter {
                    "er.entity.${it.qname.name}" in reads && seen.add(it.qname)
                }
        }
        return found
    }

    /** What a query reads: entities as `er.entity.<name>`, and saved queries by their names. */
    class Reads(
        val entities: Set<String>,
        val queries: Set<String>,
    )

    /** What [query] of the entity level reads, through others too. A reader answers this for one query only. */
    fun of(query: Query): Reads {
        val plan = plan(query)
        return Reads(sortedSetOf<String>().also { visit(plan, it) }, handle.asked.toSortedSet())
    }

    /** The attributes of [entity] whose column its query of the entity level does not return, each with that column. */
    fun missing(entity: Entity): List<Pair<String, String>> {
        val returned = plan(entity)?.let { columns(it) } ?: return emptyList()
        return entity.attributes
            .filterNot(bindings::isExpression)
            .map { a ->
                val name = a.qname.name.substringAfterLast('.')
                val bound =
                    bindings
                        .of(a)
                        .mapNotNull { it.target as? AttributeMappingTarget.Column }
                        .lastOrNull()
                        ?.qname
                        ?.name
                        ?.substringAfterLast('.')
                name to (bound ?: name)
            }.filter { (_, column) -> returned.none { it.equals(column, ignoreCase = true) } }
    }

    /** The names of the columns that [node] returns; null when it does not say them. */
    private fun columns(node: PlanNode): List<String>? =
        when (node.nodeCase) {
            PlanNode.NodeCase.PROJECT ->
                node.project.expressionsList.map { e ->
                    e.alias.ifEmpty { if (e.expression.hasColumnRef()) e.expression.columnRef.name else return null }
                }
            PlanNode.NodeCase.FILTER -> columns(node.filter.input)
            PlanNode.NodeCase.SORT -> columns(node.sort.input)
            PlanNode.NodeCase.LIMIT_OFFSET -> columns(node.limitOffset.input)
            PlanNode.NodeCase.UNION -> columns(node.union.inputsList.first())
            PlanNode.NodeCase.AGGREGATE ->
                node.aggregate.groupKeysList.map { it.name } + node.aggregate.aggregatesList.map { it.alias }
            else -> null
        }

    /** The plan of the query behind [entity]; null for an entity that no query of the entity level is behind. */
    private fun plan(entity: Entity): PlanNode? {
        val query = bindings.queriesOf(entity).firstOrNull() ?: return null
        return if (query.qname.schemaCode == SchemaCode.ER) plan(query) else null
    }

    private fun plan(query: Query): PlanNode {
        handle.refused = null
        val parsed =
            Translator(handle).parseToRelNode(
                query.sourceText,
                Language.SQL,
                targetSchema = WireSchema.ER,
                sourceSchema = WireSchema.ER,
                strictLane = true,
                expandLogicalBodies = true,
            )
        return when (parsed) {
            is ParseResult.Success -> parsed.plan
            is ParseResult.Failure -> throw IllegalArgumentException(handle.refused ?: parsed.message)
        }
    }

    private fun visit(
        message: Message,
        found: MutableSet<String>,
    ) {
        if (message is PlanNode) {
            if (message.hasScan()) found += "er.entity.${message.scan.getObject().name}"
            if (message.hasProject() && message.project.hasExpandedFrom()) {
                found += "er.entity.${message.project.expandedFrom.name}"
            }
        }
        for ((field, value) in message.allFields) {
            if (field.javaType != JavaType.MESSAGE) continue
            if (field.isRepeated) {
                (value as List<*>).forEach { visit(it as Message, found) }
            } else {
                visit(value as Message, found)
            }
        }
    }
}
