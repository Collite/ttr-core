// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.RowSchemaRecord
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.RuleType

/** The schemas a workflow and what it calls are written with. */
internal class WorkflowSchemas(
    private val index: ModelIndex,
) {
    sealed interface Found {
        data class Schema(
            val schema: WorkflowSchema,
        ) : Found

        data class Not(
            val why: String,
        ) : Found
    }

    /** The document's own `def schema`, else the model's that its imports bring in. */
    fun inDocument(
        name: String,
        doc: TtrpDocument,
    ): Found {
        val own = doc.statements.filterIsInstance<SchemaDecl>().filter { it.name == name }
        if (own.size > 1) return Found.Not("the schema `$name` is written twice in this document")
        if (own.size == 1) {
            return typed(name, own.single().columns.map { Triple(it.name, spelled(it.type), false) })
        }
        return ofModel(name, index.findRowSchemas(name, ModelIndex.importsOf(doc)))
    }

    /** A schema an operation names: the one of its own package first. */
    fun ofOperation(
        name: String,
        operation: AutomationOperation,
    ): Found {
        val all = index.rowSchemasNamed(name)
        val home = index.packageOf(operation)
        return ofModel(name, all.filter { it.pkg == home }.ifEmpty { all })
    }

    private fun ofModel(
        name: String,
        found: List<RowSchemaRecord>,
    ): Found =
        when (found.size) {
            0 -> Found.Not("neither this document nor its imports bring in a schema `$name`")
            1 ->
                typed(
                    name,
                    found.single().columns.map { c ->
                        Triple(
                            c.name,
                            ColumnType.of(c.type, c.length, c.precision)?.let { RuleType.of(it) },
                            c.optional,
                        )
                    },
                )
            else -> Found.Not("several schemas are named `$name`: ${found.joinToString { it.qualifiedName }}")
        }

    private fun typed(
        name: String,
        columns: List<Triple<String, RuleType?, Boolean>>,
    ): Found {
        columns.firstOrNull { it.second == null }?.let {
            return Found.Not("the column `${it.first}` of `$name` has a type a workflow does not take")
        }
        columns.groupBy { it.first.lowercase() }.values.firstOrNull { it.size > 1 }?.let {
            return Found.Not("`$name` has the column `${it.last().first}` twice")
        }
        return Found.Schema(WorkflowSchema(name, columns.map { (n, t, o) -> WorkflowColumn(n, t!!, o) }))
    }

    /** A closed list's item travels as text: what a missing one means, the step that answered it has said. */
    private fun spelled(type: String): RuleType? =
        if (type.startsWith("closed_list.")) RuleType.TEXT else ColumnType.parse(type)?.let { RuleType.of(it) }
}
