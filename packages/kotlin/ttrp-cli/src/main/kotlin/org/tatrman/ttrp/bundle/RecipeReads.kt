// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import com.google.protobuf.Message
import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttrp.cli.SnapshotQueryHandle
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.plan.v1.SchemaCode as WireSchema

/**
 * What an entity over a query of the entity level reads itself. Whoever runs a recipe expands such an entity to the text
 * of its query and checks every entity in it, so the manifest's list has them too. A query over tables is not expanded.
 */
internal class RecipeReads(
    private val index: ModelIndex,
) {
    private val handle by lazy { SnapshotQueryHandle(index.snapshot.model, SchemaCode.ER, anyType = true) }

    /** The entities behind [entity], through queries on queries, as `er.entity.<name>`; none for one on a table. */
    fun behind(entity: Entity): Set<String> {
        val query = index.bindingTarget(entity) as? Query ?: return emptySet()
        if (query.qname.schemaCode != SchemaCode.ER) return emptySet()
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
            is ParseResult.Success -> sortedSetOf<String>().also { visit(parsed.plan, it) }
            is ParseResult.Failure -> throw IllegalArgumentException(parsed.message)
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
