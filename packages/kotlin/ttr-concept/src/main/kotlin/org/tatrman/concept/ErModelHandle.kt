// SPDX-License-Identifier: Apache-2.0
package org.tatrman.concept

import org.tatrman.translate.v1.Language
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translator.framework.EntityMapping
import org.tatrman.translator.framework.ModelAttribute
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelEntity
import org.tatrman.translator.framework.ModelForeignKey
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.ModelRelation
import org.tatrman.translator.framework.ModelSavedQuery
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SavedQueryBody
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.DbSchema
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.QualifiedName as MetadataName
import org.tatrman.ttr.metadata.model.SchemaCode as MetadataSchemaCode

/**
 * A ttr-metadata [Model] as the translator's [ModelHandle] (CN-P3 S3.4, A-CN-46): the er tier (`er.entity.<e>`, its
 * attributes typed and keyed, its relations), the db tier (`db.<namespace>.<table>`, its columns and foreign keys) and the
 * `er2db` mappings between them — what an er rendering translates over (the goldens' oracle proves it against the
 * test-only `GoldenModelHandle`; the live suite unparses through it). No production handle over a `Model` existed in
 * tatrman (`IslandModelHandle` is db-only). Public since S3.8 (A-CN-55, the AM-31 pre-check): a caller of
 * `definitionRender` — AU's `ttrp-doc` / `ttrp build`, P5's door — translates the island it gets over this handle,
 * with no ttr-concept internals. Explicit table mappings use the declared DB namespace. An entity without a mapping
 * uses the same-name table in the default namespace, including the legacy default alias for a unique nondefault table.
 * A query-bound entity maps to its query. Parameter-free ER query bodies compile once per handle to an ER plan;
 * EXPAND_LOGICAL_BODIES/MAP_TO_PHYSICAL then expand the same stacked Sales shape the hop reads.
 */
class ErModelHandle(
    private val model: Model,
) : ModelHandle {
    private val db: DbSchema? = model.schemas["db"] as? DbSchema
    private val er: ErSchema? = model.schemas["er"] as? ErSchema
    private val defaultNamespace: String = db?.namespace ?: "dbo"

    private val declaredTables: Map<QualifiedName, ModelTable> by lazy {
        db
            ?.tables
            ?.values
            ?.sortedBy { it.qname.name }
            ?.associate { t ->
                val qname = dbName(t.qname)
                val columns =
                    t.columns.map {
                        ModelColumn(it.qname.name.substringAfterLast('.'), surface(it.dataType), it.nullable)
                    }
                qname to ModelTable(qname, columns, t.primaryKey)
            }.orEmpty()
    }

    // Keep legacy default lookups for uniquely named tables. Explicit targets must use declaredTables.
    private val defaultAliases: Map<QualifiedName, QualifiedName> by lazy {
        declaredTables.keys
            .groupBy { it.name }
            .values
            .mapNotNull { candidates ->
                val target = candidates.singleOrNull() ?: return@mapNotNull null
                val alias = table(target.name)
                if (alias == target) null else alias to target
            }.toMap()
    }

    private val tablesByNamespace: Map<String, Map<QualifiedName, ModelTable>> by lazy {
        // The key is the exposed name. The table retains its declared identity under the default alias.
        val aliases = defaultAliases.mapValues { (_, target) -> declaredTables.getValue(target) }
        (declaredTables + aliases)
            .entries
            .groupBy { it.key.namespace }
            .mapValues { (_, tables) ->
                tables.associate { it.toPair() }
            }
    }

    private val entities: List<ModelEntity> by lazy {
        er
            ?.entities
            ?.values
            ?.sortedBy { it.qname.name }
            ?.map { e ->
                ModelEntity(
                    entity(e.qname.name),
                    e.attributes.map {
                        ModelAttribute(
                            it.qname.name.substringAfterLast('.'),
                            surface(it.type),
                            it.nullable,
                            it.isKey,
                        )
                    },
                )
            }.orEmpty()
    }

    override fun tables(
        schemaCode: SchemaCode,
        namespace: String,
    ): Map<QualifiedName, ModelTable> =
        if (schemaCode == SchemaCode.DB) tablesByNamespace[namespace].orEmpty() else emptyMap()

    override fun columns(tableQname: QualifiedName): List<ModelColumn> =
        tables(SchemaCode.DB, tableQname.namespace)[tableQname]?.columns.orEmpty()

    override fun foreignKeys(): List<ModelForeignKey> =
        db
            ?.foreignKeys
            ?.values
            ?.sortedBy { it.qname.name }
            ?.flatMap { fk ->
                val from = fk.fromColumns.map(::dbName)
                val to = fk.toColumns.map(::dbName)
                // Joins may combine explicitly mapped scans with implicit scans using the old alias.
                val fromNames = listOf(from, from.map(::defaultColumnAlias)).distinct()
                val toNames = listOf(to, to.map(::defaultColumnAlias)).distinct()
                fromNames.flatMap { source -> toNames.map { target -> ModelForeignKey(source, target) } }
            }.orEmpty()

    override fun entities(
        schemaCode: SchemaCode,
        namespace: String,
    ): Map<QualifiedName, ModelEntity> =
        if (schemaCode == SchemaCode.ER && namespace == "entity") entities.associateBy { it.qname } else emptyMap()

    override fun attributes(entityQname: QualifiedName): List<ModelAttribute> =
        entities.firstOrNull { it.qname == entityQname }?.attributes.orEmpty()

    override fun relations(): List<ModelRelation> =
        er
            ?.relations
            ?.values
            ?.sortedBy { it.qname.name }
            ?.map { r ->
                ModelRelation(
                    entity(r.fromEntity.name),
                    entity(r.toEntity.name),
                    r.joinPairs.map { p -> attribute(p.fromAttr.name) to attribute(p.toAttr.name) },
                )
            }.orEmpty()

    override fun entityMapping(entityQname: QualifiedName): EntityMapping? {
        val explicit =
            model.mappings.filterIsInstance<Er2DbEntityMapping>().firstOrNull {
                it.entity.name ==
                    entityQname.name
            }
        return when (val t = explicit?.target) {
            is MappingTarget.Table -> explicitTable(t.qname)?.let { EntityMapping.ToTable(it.qname) }
            is MappingTarget.View -> EntityMapping.ToTable(table(bare(t.qname.name)))
            is MappingTarget.SqlQuery ->
                EntityMapping.ToQuery(
                    QualifiedName
                        .newBuilder()
                        .setSchemaCode(SchemaCode.ER)
                        .setNamespace("query")
                        .setName(bare(t.qname.name))
                        .build(),
                )
            null -> {
                val target = table(entityQname.name)
                if (target in tables(SchemaCode.DB, defaultNamespace)) EntityMapping.ToTable(target) else null
            }
        }
    }

    private fun explicitTable(name: MetadataName): ModelTable? {
        if (name.schemaCode != MetadataSchemaCode.DB) return null
        val target = dbName(name)
        return declaredTables[target]
            ?: declaredTables[target.toBuilder().setName(target.name.removePrefix("table.")).build()]
    }

    override fun attributeColumnRenames(entityQname: QualifiedName): Map<String, String> =
        model.mappings
            .filterIsInstance<Er2DbAttributeMapping>()
            .filter { it.attribute.name.substringBeforeLast('.') == entityQname.name }
            .mapNotNull { m ->
                val column =
                    (m.target as? AttributeMappingTarget.Column)?.qname?.name?.substringAfterLast('.')
                        ?: return@mapNotNull null
                val attribute = m.attribute.name.substringAfterLast('.')
                if (column == attribute) null else attribute to column
            }.toMap()

    private val compiledQueries = SavedQueryBodyCache(::compileQuery)
    private val queries by lazy {
        model.queries.values
            .filter { it.qname.schemaCode == org.tatrman.ttr.metadata.model.SchemaCode.ER }
            .associateBy {
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(
                        SchemaCode.ER,
                    ).setNamespace("query")
                    .setName(bare(it.qname.name))
                    .build()
            }
    }

    override fun savedQueries(
        schemaCode: SchemaCode,
        namespace: String,
    ): Map<QualifiedName, ModelSavedQuery> =
        if (schemaCode == SchemaCode.ER &&
            namespace == "query"
        ) {
            queries.keys.associateWith(::ModelSavedQuery)
        } else {
            emptyMap()
        }

    override fun savedQueryBody(queryQname: QualifiedName): SavedQueryBody = compiledQueries.get(queryQname)

    private fun compileQuery(queryQname: QualifiedName): SavedQueryBody {
        val query = queries[queryQname] ?: error("Unknown ER query $queryQname")
        require(query.parameters.isEmpty()) { "Parameterized ER query bodies require bound parameters: $queryQname" }
        val parsed =
            Translator(this).parseToRelNode(
                query.sourceText,
                Language.SQL,
                targetSchema = SchemaCode.ER,
                sourceSchema = SchemaCode.ER,
                expandLogicalBodies = false,
            )
        val plan =
            when (parsed) {
                is ParseResult.Success -> parsed.plan
                is ParseResult.Failure -> throw queryBodyFailure(queryQname, parsed.code, parsed.message)
            }
        return SavedQueryBody(plan, emptyList(), emptyList())
    }

    override fun currentVersion(): String = model.version.value

    override fun namespaces(schemaCode: SchemaCode): Set<String> =
        when (schemaCode) {
            SchemaCode.DB -> tablesByNamespace.keys
            SchemaCode.ER ->
                if (entities.isEmpty()) {
                    emptySet()
                } else {
                    setOf("entity") +
                        if (queries.isEmpty()) emptySet() else setOf("query")
                }
            else -> emptySet()
        }

    private companion object {
        /** A mapping target as the ref spells it (`table.order`, `view.v`) → the object's name. */
        fun bare(name: String): String = name.substringAfter("table.").substringAfter("view.").substringAfter("query.")

        fun surface(type: String): SurfaceType =
            when (ErType.of(type)) {
                ErType.INTEGER -> SurfaceType.INT
                ErType.DECIMAL -> SurfaceType.FLOAT
                ErType.BOOLEAN -> SurfaceType.BOOL
                ErType.DATE, ErType.TIMESTAMP -> SurfaceType.DATETIME
                ErType.TEXT, null -> SurfaceType.TEXT
            }

        fun entity(name: String): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.ER)
                .setNamespace("entity")
                .setName(name)
                .build()

        /** An er attribute, `er.attribute.<entity>.<attribute>` on the translator's side. */
        fun attribute(qualified: String): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.ER)
                .setNamespace("attribute")
                .setName(qualified)
                .build()
    }

    private fun table(name: String): QualifiedName =
        QualifiedName
            .newBuilder()
            .setSchemaCode(SchemaCode.DB)
            .setNamespace(defaultNamespace)
            .setName(name)
            .build()

    private fun dbName(qname: MetadataName): QualifiedName =
        QualifiedName
            .newBuilder()
            .setSchemaCode(SchemaCode.DB)
            .setNamespace(qname.namespace.ifEmpty { defaultNamespace })
            .setName(qname.name)
            .build()

    private fun defaultColumnAlias(column: QualifiedName): QualifiedName {
        val tableName = column.name.substringBeforeLast('.')
        val owner = column.toBuilder().setName(tableName).build()
        return if (defaultAliases[table(tableName)] == owner) {
            column.toBuilder().setNamespace(defaultNamespace).build()
        } else {
            column
        }
    }
}
