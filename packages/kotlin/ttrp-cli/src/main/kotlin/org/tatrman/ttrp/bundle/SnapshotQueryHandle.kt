// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.framework.*
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.params.SqlParam
import org.tatrman.ttr.metadata.model.*
import org.tatrman.plan.v1.QualifiedName as WireName
import org.tatrman.plan.v1.SchemaCode as WireSchema

/** A model snapshot as the translator reads it: its tables, its entities and the queries of one [lane]. */
internal class SnapshotQueryHandle(
    private val model: Model,
    private val lane: SchemaCode,
) : ModelHandle {
    private val db = model.schemas.values.filterIsInstance<DbSchema>()
    private val er = model.schemas.values.filterIsInstance<ErSchema>()
    private val tables =
        db.flatMap { s ->
            s.tables.values.map { t ->
                ModelTable(
                    wire(t.qname),
                    t.columns.map {
                        ModelColumn(it.qname.name.substringAfterLast('.'), surface(it.dataType), it.nullable)
                    },
                    t.primaryKey,
                )
            } +
                s.views.values.map { v ->
                    ModelTable(
                        wire(v.qname),
                        v.columns.map {
                            ModelColumn(it.qname.name.substringAfterLast('.'), surface(it.dataType), it.nullable)
                        },
                    )
                }
        }
    private val entities =
        er.flatMap { s ->
            s.entities.values.map { e ->
                ModelEntity(
                    wire(e.qname),
                    e.attributes.map {
                        ModelAttribute(it.qname.name.substringAfterLast('.'), surface(it.type), it.nullable, it.isKey)
                    },
                )
            }
        }
    private val queries =
        model.queries.values
            .filter { it.qname.schemaCode == lane }
            .groupBy { obj(it.qname.name) }
    private val plans = mutableMapOf<QualifiedName, PlanNode>()
    private val compiling = mutableSetOf<QualifiedName>()

    /** Why a query was refused, in its own words: the translator repeats them for every query around it. */
    var refused: String? = null

    /** The saved queries that were asked for, by their names. */
    val asked = mutableSetOf<String>()

    private fun refuse(message: String): Nothing {
        refused = message
        throw IllegalArgumentException(message)
    }

    fun plan(query: Query): PlanNode {
        plans[query.qname]?.let { return it }
        if (!compiling.add(
                query.qname,
            )
        ) {
            refuse("cyclic saved query '${query.qname.dotted()}'")
        }
        try {
            val language =
                when (query.sourceLanguage.uppercase(java.util.Locale.ROOT)) {
                    "SQL" -> Language.SQL
                    "TRANSFORMATION_DSL", "TRANSDSL" -> Language.TRANSFORMATION_DSL
                    "DATAFRAME_DSL", "DFDSL" -> Language.DATAFRAME_DSL
                    else -> throw IllegalArgumentException(
                        "unsupported query language '${query.sourceLanguage}'",
                    )
                }
            val lane = if (query.qname.schemaCode == SchemaCode.ER) WireSchema.ER else WireSchema.DB
            val result =
                Translator(this).parseToRelNode(
                    query.sourceText,
                    language,
                    targetSchema = lane,
                    sourceSchema = lane,
                    parameters =
                        query.parameters.map {
                            SqlParam(
                                it.name,
                                surface(it.type).name.lowercase(java.util.Locale.ROOT),
                                null,
                            )
                        },
                    strictLane = true,
                )
            return when (result) {
                is ParseResult.Success -> result.plan.also { plans[query.qname] = it }
                is ParseResult.Failure -> throw IllegalArgumentException(
                    refused ?: "${result.code}: ${result.message}",
                )
            }
        } finally {
            compiling.remove(query.qname)
        }
    }

    override fun tables(
        schemaCode: WireSchema,
        namespace: String,
    ) = tables
        .filter {
            it.qname.schemaCode == schemaCode &&
                it.qname.namespace == namespace
        }.associateBy { it.qname }

    override fun columns(tableQname: WireName) = tables.firstOrNull { it.qname == tableQname }?.columns.orEmpty()

    override fun entities(
        schemaCode: WireSchema,
        namespace: String,
    ) = entities
        .filter {
            it.qname.schemaCode ==
                schemaCode &&
                it.qname.namespace == namespace
        }.associateBy { it.qname }

    override fun attributes(entityQname: WireName) =
        entities.firstOrNull { it.qname == entityQname }?.attributes.orEmpty()

    override fun foreignKeys() =
        db
            .flatMap {
                it.foreignKeys.values
            }.map { ModelForeignKey(it.fromColumns.map(::wire), it.toColumns.map(::wire)) }

    override fun relations() =
        er.flatMap { it.relations.values }.map { r ->
            ModelRelation(
                wire(r.fromEntity),
                wire(r.toEntity),
                r.joinPairs.map {
                    wire(it.fromAttr) to
                        wire(it.toAttr)
                },
            )
        }

    override fun entityMapping(entityQname: WireName): EntityMapping? {
        val mapping =
            model.mappings.filterIsInstance<Er2DbEntityMapping>().firstOrNull { wire(it.entity) == entityQname }
                ?: return null
        return when (val target = mapping.target) {
            is MappingTarget.Table -> EntityMapping.ToTable(wire(target.qname))
            is MappingTarget.View -> EntityMapping.ToTable(wire(target.qname))
            is MappingTarget.SqlQuery -> EntityMapping.ToQuery(obj(target.qname.name))
        }
    }

    override fun attributeColumnRenames(entityQname: WireName): Map<String, String> =
        model.mappings
            .filterIsInstance<Er2DbAttributeMapping>()
            .mapNotNull { m ->
                val target = m.target as? AttributeMappingTarget.Column ?: return@mapNotNull null
                if (m.attribute.name.substringBeforeLast('.') ==
                    entityQname.name
                ) {
                    m.attribute.name.substringAfterLast('.') to target.qname.name.substringAfterLast('.')
                } else {
                    null
                }
            }.toMap()

    override fun savedQueries(
        schemaCode: WireSchema,
        namespace: String,
    ) = if (schemaCode == WireSchema.OBJ &&
        namespace == "query"
    ) {
        queries.keys.associateWith { ModelSavedQuery(it) }
    } else {
        emptyMap()
    }

    override fun savedQueryBody(queryQname: WireName): SavedQueryBody {
        asked += queryQname.name
        val found = queries[queryQname].orEmpty()
        if (found.size !=
            1
        ) {
            refuse("saved query '${queryQname.name}' must identify one program")
        }
        val q = found.single()
        return SavedQueryBody(
            plan(q),
            q.parameters.map {
                org.tatrman.translator.framework
                    .ParamSpec(it.name, surface(it.type))
            },
            emptyList(),
        )
    }

    override fun currentVersion() = model.version.toString()

    override fun namespaces(schemaCode: WireSchema): Set<String> =
        when (schemaCode) {
            WireSchema.DB -> tables.map { it.qname.namespace }.toSet()
            WireSchema.ER -> entities.map { it.qname.namespace }.toSet()
            WireSchema.OBJ -> if (queries.isEmpty()) emptySet() else setOf("query")
            else -> emptySet()
        }

    private fun wire(q: QualifiedName): WireName =
        WireName
            .newBuilder()
            .setSchemaCode(
                if (q.schemaCode ==
                    SchemaCode.ER
                ) {
                    WireSchema.ER
                } else {
                    WireSchema.DB
                },
            ).setNamespace(q.namespace)
            .setName(q.name)
            .build()

    private fun obj(name: String): WireName =
        WireName
            .newBuilder()
            .setSchemaCode(WireSchema.OBJ)
            .setNamespace("query")
            .setName(name)
            .build()

    /** A type that has no family here is text: enough to see what a query reads, not to type its rows. */
    private fun surface(type: String): SurfaceType =
        when (type.lowercase().substringBefore('(')) {
            "int", "integer", "bigint", "smallint" -> SurfaceType.INT
            "decimal", "numeric", "float", "double", "real", "tinyint", "days", "working_days" -> SurfaceType.FLOAT
            "bool", "boolean", "bit" -> SurfaceType.BOOL
            "date", "time", "datetime", "datetime2", "timestamp", "timestamp_with_local_time_zone" ->
                SurfaceType.DATETIME
            else -> SurfaceType.TEXT
        }
}
