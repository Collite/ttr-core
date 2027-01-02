// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translator.framework.EntityMapping
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelAttribute
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelEntity
import org.tatrman.translator.framework.ModelForeignKey
import org.tatrman.translator.framework.ModelFunction
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.ModelRelation
import org.tatrman.translator.framework.ModelSavedQuery
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.ParamSpec
import org.tatrman.translator.framework.SavedQueryBody
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.TranslateResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeJoinPair
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.Cardinality
import org.tatrman.ttr.metadata.model.DbColumn
import org.tatrman.ttr.metadata.model.DbForeignKey
import org.tatrman.ttr.metadata.model.DbSchema
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.ModelVersion
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.Relation
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.model.WhereFilter
import org.tatrman.ttr.metadata.world.ModelReads
import org.tatrman.ttrp.emit.recipe.RecipePieces
import java.time.Instant
import org.tatrman.plan.v1.QualifiedName as WireName
import org.tatrman.plan.v1.SchemaCode as WireSchema

/**
 * A fingerprint holds everything that the translator takes from the model for a text. One thing of the model is changed
 * at a time: where the SQL of a statement is another one then, what [ModelReads] says of it must be another one too.
 */
class ModelReadsGuardSpec :
    StringSpec({
        fun er(name: String) = QualifiedName(SchemaCode.ER, "entity", name)

        fun db(name: String) = QualifiedName(SchemaCode.DB, "dbo", name)

        fun simple(q: QualifiedName) = q.name.substringAfterLast('.')

        fun entity(
            name: String,
            vararg attributes: Pair<String, String>,
        ) = Entity(
            name,
            er(name),
            attributes =
                attributes.map { (a, type) ->
                    Attribute("$name.$a", er("$name.$a"), entity = er(name), type = type, isKey = a == "id")
                },
        )

        fun table(
            name: String,
            vararg columns: Pair<String, String>,
        ) = DbTable(
            name,
            db(name),
            columns =
                columns.map { (c, type) ->
                    DbColumn("$name.$c", db("$name.$c"), table = db(name), dataType = type)
                },
            dbSchema = "sales",
        )

        fun query(
            lane: SchemaCode,
            name: String,
            sql: String,
        ) = Query(name, QualifiedName(lane, "query", name), sourceLanguage = "SQL", sourceText = sql)

        val attributes = arrayOf("id" to "int", "line" to "int", "qty" to "int", "note" to "text")
        val columns =
            arrayOf(
                "c_id" to "int",
                "c_line" to "int",
                "c_qty" to "int",
                "c_note" to "text",
                "c_more" to "int",
            )
        val onTables =
            mapOf(
                "block" to "t_block",
                "stock" to "t_stock",
                "place" to "t_place",
                "third" to "t_third",
                "picked" to "t_picked",
            )

        /** The condition of the binding of `picked`: it reads a saved query. */
        val byQuery = WhereFilter.Sql("c_id in (select c_id from obj.query.good_q)", 1, 0)

        /** The attributes of [entity]; the last two have no `line`, by which others meet them. */
        fun of(entity: String) =
            if (entity in
                listOf("place", "third")
            ) {
                attributes.filter { it.first != "line" }
            } else {
                attributes.toList()
            }
        val onQueries =
            mapOf(
                "ready" to QualifiedName(SchemaCode.DB, "query", "ready_q"),
                "kept" to QualifiedName(SchemaCode.ER, "query", "kept_q"),
            )

        val base =
            Model(
                ModelDescriptor("guard", "guard"),
                ModelVersion("1", Instant.EPOCH),
                mapOf(
                    "db" to
                        DbSchema(
                            tables = onTables.values.associate { db(it) to table(it, *columns) },
                            foreignKeys =
                                mapOf(
                                    db("fk_place") to
                                        DbForeignKey(
                                            "fk_place",
                                            db("fk_place"),
                                            fromColumns = listOf(db("t_block.c_line")),
                                            toColumns = listOf(db("t_place.c_id")),
                                        ),
                                ),
                        ),
                    "er" to
                        ErSchema(
                            entities =
                                (
                                    onTables.keys.map { entity(it, *of(it).toTypedArray()) } +
                                        entity("ready", "id" to "int", "qty" to "int") +
                                        entity("kept", "id" to "int", "qty" to "int")
                                ).associateBy { it.qname },
                            relations =
                                mapOf(
                                    er("block_stock") to
                                        Relation(
                                            "block_stock",
                                            er("block_stock"),
                                            fromEntity = er("block"),
                                            toEntity = er("stock"),
                                            cardinality = Cardinality(0, 1, 0, 1),
                                            joinPairs = listOf(AttributeJoinPair(er("block.id"), er("stock.id"))),
                                        ),
                                    er("block_third") to
                                        Relation(
                                            "block_third",
                                            er("block_third"),
                                            fromEntity = er("block"),
                                            toEntity = er("third"),
                                            cardinality = Cardinality(0, 1, 0, 1),
                                            joinPairs = listOf(AttributeJoinPair(er("block.line"), er("third.qty"))),
                                        ),
                                ),
                        ),
                ),
                onTables.flatMap { (e, t) ->
                    listOf(
                        Er2DbEntityMapping(
                            "$e.map",
                            er("$e.map"),
                            entity = er(e),
                            target = MappingTarget.Table(db(t)),
                            whereFilter =
                                byQuery.takeIf {
                                    e ==
                                        "picked"
                                },
                        ),
                    ) +
                        of(e).map { (a, _) ->
                            Er2DbAttributeMapping(
                                "$e.$a.map",
                                er("$e.$a.map"),
                                attribute = er("$e.$a"),
                                target = AttributeMappingTarget.Column(db("$t.c_$a")),
                            )
                        }
                } +
                    onQueries.map { (e, q) ->
                        Er2DbEntityMapping("$e.map", er("$e.map"), entity = er(e), target = MappingTarget.SqlQuery(q))
                    },
                listOf(
                    query(SchemaCode.DB, "ready_q", "select c_id as id, c_qty as qty from t_block where c_line > 0"),
                    query(SchemaCode.DB, "good_q", "select c_id from t_third where c_qty > 0"),
                    query(SchemaCode.ER, "kept_q", "select id, qty from block where note is null"),
                    query(SchemaCode.ER, "total_q", "select id, line, sum(qty) as total from block group by id, line"),
                ).associateBy { it.qname },
            )

        // ---- the model as the translator reads it ----

        fun wire(
            q: QualifiedName,
            schema: WireSchema = if (q.schemaCode == SchemaCode.ER) WireSchema.ER else WireSchema.DB,
        ): WireName =
            WireName
                .newBuilder()
                .setSchemaCode(schema)
                .setNamespace(q.namespace)
                .setName(q.name)
                .build()

        fun handle(
            m: Model,
            bodies: Map<WireName, PlanNode>,
        ): ModelHandle {
            val tables = (m.schemas.getValue("db") as DbSchema)
            val entities = (m.schemas.getValue("er") as ErSchema)

            fun surface(type: String) = SurfaceType.fromTag(type)!!
            return InMemoryModelHandle(
                tables =
                    tables.tables.values.map { t ->
                        ModelTable(
                            wire(t.qname),
                            t.columns.map { ModelColumn(simple(it.qname), surface(it.dataType), it.nullable) },
                            t.primaryKey,
                            t.dbSchema,
                        )
                    },
                foreignKeys =
                    tables.foreignKeys.values.map { k ->
                        ModelForeignKey(k.fromColumns.map { wire(it) }, k.toColumns.map { wire(it) })
                    },
                entities =
                    entities.entities.values.map { e ->
                        ModelEntity(
                            wire(e.qname),
                            e.attributes.map {
                                ModelAttribute(
                                    simple(it.qname),
                                    surface(it.type),
                                    it.nullable,
                                    it.isKey,
                                )
                            },
                        )
                    },
                relations =
                    entities.relations.values.map { r ->
                        ModelRelation(
                            wire(r.fromEntity),
                            wire(r.toEntity),
                            r.joinPairs.map { wire(it.fromAttr) to wire(it.toAttr) },
                        )
                    },
                entityMappings =
                    m.mappings.filterIsInstance<Er2DbEntityMapping>().associate { b ->
                        wire(b.entity) to
                            when (val t = b.target) {
                                is MappingTarget.Table ->
                                    if (b.whereFilter == null) {
                                        EntityMapping.ToTable(wire(t.qname))
                                    } else {
                                        EntityMapping.ToQuery(
                                            wire(QualifiedName(SchemaCode.DB, "filter", b.entity.name), WireSchema.OBJ),
                                        )
                                    }
                                is MappingTarget.View -> EntityMapping.ToTable(wire(t.qname))
                                is MappingTarget.SqlQuery -> EntityMapping.ToQuery(wire(t.qname, WireSchema.OBJ))
                            }
                    },
                savedQueries = m.queries.keys.map { ModelSavedQuery(wire(it, WireSchema.OBJ)) },
                savedQueryBodies = bodies.mapValues { SavedQueryBody(it.value, emptyList(), emptyList()) },
                attributeRenames =
                    m.mappings
                        .filterIsInstance<Er2DbAttributeMapping>()
                        .groupBy { it.attribute.name.substringBefore('.') }
                        .entries
                        .associate { (e, all) ->
                            wire(er(e)) to
                                all.associate {
                                    simple(it.attribute) to
                                        simple((it.target as AttributeMappingTarget.Column).qname)
                                }
                        },
            )
        }

        /**
         * [m] with the plans of its queries: those over tables, then the conditions of the bindings, which may read them, then
         * those over entities. A table with a condition is a query over it.
         */
        fun whole(m: Model): ModelHandle {
            val filters =
                m.mappings.filterIsInstance<Er2DbEntityMapping>().mapNotNull { b ->
                    (b.whereFilter as? WhereFilter.Sql)?.let { f ->
                        val from = (b.target as MappingTarget.Table).qname.name
                        val name = QualifiedName(SchemaCode.DB, "filter", b.entity.name)
                        name to
                            Query("f", name, sourceLanguage = "SQL", sourceText = "select * from $from where ${f.sql}")
                    }
                }
            var bodies = emptyMap<WireName, PlanNode>()
            val (overEntities, overTables) = m.queries.toList().partition { it.first.schemaCode == SchemaCode.ER }
            for ((name, q) in overTables + filters + overEntities) {
                val lane = if (name.schemaCode == SchemaCode.ER) WireSchema.ER else WireSchema.DB
                val plan =
                    Translator(handle(m, bodies))
                        .parseToRelNode(q.sourceText, Language.SQL, targetSchema = lane, sourceSchema = lane)
                check(plan is ParseResult.Success) { "query '${name.name}': $plan" }
                bodies = bodies + (wire(name, WireSchema.OBJ) to plan.plan)
            }
            return handle(m, bodies)
        }

        /** The SQL of [text] over [m]; null where it is refused, which nobody can miss. */
        fun sql(
            m: Model,
            text: String,
        ): String? {
            val handle = runCatching { whole(m) }.getOrNull() ?: return null
            val made =
                Translator(handle).translate(
                    text,
                    Language.SQL,
                    Language.SQL,
                    sourceSchema = WireSchema.ER,
                    refuseUnconditionedBareJoins = true,
                )
            return (made as? TranslateResult.Success)?.let { "${it.output} ${it.warnings}" }
        }

        // ---- the corpus ----

        /**
         * [text] and what it reads: attributes as `entity.attribute`, through the queries behind an entity too. The entity
         * [shared] is a shared context there, with a number of its own.
         */
        class Statement(
            val text: String,
            vararg val reads: String,
            val shared: String? = null,
        ) {
            /** It may take an attribute by its place. */
            val byPlace = "*" in text || "as o(" in text
        }
        val all = { e: String -> of(e).map { "$e.${it.first}" }.toTypedArray() }
        val behindReady = arrayOf("block.id", "block.qty", "block.line")
        val behindKept = arrayOf("block.id", "block.qty", "block.note")
        val corpus =
            listOf(
                Statement("select id, qty from block", "block.id", "block.qty"),
                Statement("select id from block where qty is null", "block.id", "block.qty"),
                Statement("select count(qty) as n from block", "block.qty"),
                Statement("select id, coalesce(qty, 0) as q from block", "block.id", "block.qty"),
                Statement("select sum(qty) as s, max(note) as n from block", "block.qty", "block.note"),
                Statement("select * from block", *all("block")),
                Statement("select * from block union all select * from stock", *all("block"), *all("stock")),
                Statement("select o.a, o.c from block as o(a, b, c, d)", *all("block")),
                Statement(
                    "select b.qty, s.note from block b join stock s",
                    "block.id",
                    "stock.id",
                    "block.qty",
                    "stock.note",
                ),
                Statement(
                    "select b.qty, s.note from block b, stock s",
                    "block.id",
                    "stock.id",
                    "block.qty",
                    "stock.note",
                ),
                Statement(
                    "select b.qty, p.note from block b, place p",
                    "block.line",
                    "place.id",
                    "block.qty",
                    "place.note",
                ),
                Statement(
                    "select b.qty, p.note, t.note as other from block b, place p, third t",
                    "block.line",
                    "block.qty",
                    "place.id",
                    "place.note",
                    "third.qty",
                    "third.note",
                    "place.line",
                ),
                Statement(
                    "select b.qty from block b join stock s on b.qty = s.qty where s.note = 'x'",
                    "block.qty",
                    "stock.qty",
                    "stock.note",
                    "block.id",
                    "stock.id",
                ),
                Statement("select id, qty from ready", "ready.id", "ready.qty", *behindReady),
                Statement("select id from ready where qty is null", "ready.id", "ready.qty", *behindReady),
                Statement("select count(qty) as n from ready", "ready.qty", *behindReady),
                Statement("select id, qty from kept", "kept.id", "kept.qty", *behindKept),
                Statement("select id, qty from picked", "picked.id", "picked.qty", "third.id", "third.qty"),
                Statement("select id, qty from ready", "ready.id", "ready.qty", *behindReady, shared = "ready"),
                Statement("select id, qty from kept", "kept.id", "kept.qty", *behindKept, shared = "kept"),
                Statement(
                    "select k.qty, s.note from kept k join stock s on k.id = s.id",
                    "kept.id",
                    "kept.qty",
                    "stock.id",
                    "stock.note",
                    *behindKept,
                    shared = "kept",
                ),
                Statement(
                    "select id, qty from picked",
                    "picked.id",
                    "picked.qty",
                    "third.id",
                    "third.qty",
                    shared = "picked",
                ),
                Statement(
                    "select t.total, b.note from obj.query.total_q t join block b",
                    "block.id",
                    "block.line",
                    "block.qty",
                    "block.note",
                ),
            )

        // ---- the changes ----

        /** One change of the model, made to [of], attributes as in [Statement.reads]; [place]: only the order. */
        class Change(
            val kind: String,
            val of: List<String>,
            val place: Boolean = false,
            val to: (Model) -> Model,
        ) {
            override fun toString() = "$kind of ${of.joinToString()}"
        }

        fun Model.tables(f: (DbTable) -> DbTable): Model {
            val s = schemas.getValue("db") as DbSchema
            return copy(schemas = schemas + ("db" to s.copy(tables = s.tables.mapValues { f(it.value) })))
        }

        fun Model.keys(f: (DbForeignKey) -> DbForeignKey?): Model {
            val s = schemas.getValue("db") as DbSchema
            val kept =
                s.foreignKeys.values
                    .mapNotNull(f)
                    .associateBy { it.qname }
            return copy(schemas = schemas + ("db" to s.copy(foreignKeys = kept)))
        }

        fun Model.entities(f: (Entity) -> Entity): Model {
            val s = schemas.getValue("er") as ErSchema
            return copy(schemas = schemas + ("er" to s.copy(entities = s.entities.mapValues { f(it.value) })))
        }

        fun Model.relations(f: (Relation) -> Relation?): Model {
            val s = schemas.getValue("er") as ErSchema
            val kept =
                s.relations.values
                    .mapNotNull(f)
                    .associateBy { it.qname }
            return copy(schemas = schemas + ("er" to s.copy(relations = kept)))
        }

        fun <T> List<T>.swapped(i: Int) = toMutableList().also { it.add(i, it.removeAt(i + 1)) }.toList()

        val entities = (base.schemas.getValue("er") as ErSchema).entities.values
        val tables = (base.schemas.getValue("db") as DbSchema).tables.values

        /** [base] with the package in front of everything that a definition names. */
        fun packaged(): Model {
            fun QualifiedName.full() = copy(`package` = "shop")

            fun MappingTarget.full() =
                when (this) {
                    is MappingTarget.Table -> copy(qname = qname.full())
                    is MappingTarget.View -> copy(qname = qname.full())
                    is MappingTarget.SqlQuery -> copy(qname = qname.full())
                }
            val mappings =
                base.mappings.map { b ->
                    when (b) {
                        is Er2DbEntityMapping -> b.copy(entity = b.entity.full(), target = b.target.full())
                        is Er2DbAttributeMapping -> {
                            val column = (b.target as AttributeMappingTarget.Column).qname.full()
                            b.copy(attribute = b.attribute.full(), target = AttributeMappingTarget.Column(column))
                        }
                        else -> b
                    }
                }
            return base
                .copy(mappings = mappings, packages = mapOf("" to "shop"))
                .keys { k ->
                    k.copy(fromColumns = k.fromColumns.map { it.full() }, toColumns = k.toColumns.map { it.full() })
                }.relations { r ->
                    r.copy(
                        fromEntity = r.fromEntity.full(),
                        toEntity = r.toEntity.full(),
                        joinPairs = r.joinPairs.map { AttributeJoinPair(it.fromAttr.full(), it.toAttr.full()) },
                    )
                }
        }

        fun changesOf(base: Model): List<Change> =
            buildList {
                for (e in entities) {
                    e.attributes.forEachIndexed { i, a ->
                        fun one(
                            kind: String,
                            f: (Attribute) -> Attribute,
                        ) = add(
                            Change(kind, listOf(a.qname.name)) { m ->
                                m.entities { x ->
                                    x.copy(
                                        attributes =
                                            x.attributes.map {
                                                if (it.qname ==
                                                    a.qname
                                                ) {
                                                    f(it)
                                                } else {
                                                    it
                                                }
                                            },
                                    )
                                }
                            },
                        )
                        one("the type of an attribute") { it.copy(type = if (it.type == "int") "float" else "int") }
                        one("the null mark of an attribute") { it.copy(nullable = !it.nullable) }
                        one("the key mark of an attribute") { it.copy(isKey = !it.isKey) }
                        if (i + 1 < e.attributes.size) {
                            add(
                                Change(
                                    "the place of an attribute",
                                    listOf(a, e.attributes[i + 1]).map { it.qname.name },
                                    true,
                                ) { m ->
                                    m.entities {
                                        if (it.qname ==
                                            e.qname
                                        ) {
                                            it.copy(attributes = it.attributes.swapped(i))
                                        } else {
                                            it
                                        }
                                    }
                                },
                            )
                        }
                    }
                    add(
                        Change("one more attribute", listOf("${e.qname.name}.extra")) { m ->
                            val extra = e.attributes.first().copy(qname = er("${e.qname.name}.c_more"), isKey = false)
                            m.entities { if (it.qname == e.qname) it.copy(attributes = it.attributes + extra) else it }
                        },
                    )
                }
                add(
                    Change("one more attribute with the name of an end", listOf("place.line")) { m ->
                        m.entities {
                            if (it.qname != er("place")) {
                                it
                            } else {
                                it.copy(
                                    attributes =
                                        it.attributes +
                                            it.attributes.first().copy(qname = er("place.line"), isKey = false),
                                )
                            }
                        }
                    },
                )
                for (t in tables) {
                    t.columns.forEachIndexed { i, c ->
                        val behind =
                            onTables.entries.single { it.value == t.qname.name }.key + "." +
                                simple(c.qname).removePrefix("c_")

                        fun one(
                            kind: String,
                            f: (DbColumn) -> DbColumn,
                        ) = add(
                            Change(kind, listOf(behind)) { m ->
                                m.tables { x ->
                                    x.copy(
                                        columns =
                                            x.columns.map {
                                                if (it.qname ==
                                                    c.qname
                                                ) {
                                                    f(it)
                                                } else {
                                                    it
                                                }
                                            },
                                    )
                                }
                            },
                        )
                        one("the type of a column") { it.copy(dataType = if (it.dataType == "int") "text" else "int") }
                        one("the null mark of a column") { it.copy(nullable = !it.nullable) }
                        if (i + 1 < t.columns.size) {
                            add(
                                Change("the place of a column", listOf(behind), true) { m ->
                                    m.tables {
                                        if (it.qname ==
                                            t.qname
                                        ) {
                                            it.copy(columns = it.columns.swapped(i))
                                        } else {
                                            it
                                        }
                                    }
                                },
                            )
                        }
                    }
                    add(
                        Change("the schema of a table", listOf(t.qname.name)) { m ->
                            m.tables { if (it.qname == t.qname) it.copy(dbSchema = "archive") else it }
                        },
                    )
                    add(
                        Change("the primary key of a table", listOf(t.qname.name)) { m ->
                            m.tables { if (it.qname == t.qname) it.copy(primaryKey = listOf("c_id")) else it }
                        },
                    )
                }
                for (b in base.mappings) {
                    when (b) {
                        is Er2DbAttributeMapping ->
                            add(
                                Change("the column behind an attribute", listOf(b.attribute.name)) { m ->
                                    val table =
                                        simple(
                                            b.target.let { it as AttributeMappingTarget.Column }.qname.let {
                                                it.copy(
                                                    name = it.name.substringBefore('.'),
                                                )
                                            },
                                        )
                                    val other = b.copy(target = AttributeMappingTarget.Column(db("$table.c_more")))
                                    m.copy(mappings = m.mappings.map { if (it.qname == b.qname) other else it })
                                },
                            )
                        is Er2DbEntityMapping -> {
                            fun other(
                                kind: String,
                                to: Er2DbEntityMapping,
                            ) = add(
                                Change(kind, listOf(b.entity.name)) { m ->
                                    m.copy(
                                        mappings =
                                            m.mappings.map {
                                                if (it.qname ==
                                                    b.qname
                                                ) {
                                                    to
                                                } else {
                                                    it
                                                }
                                            },
                                    )
                                },
                            )
                            if (b.target is MappingTarget.Table) {
                                other(
                                    "the table of an entity",
                                    b.copy(
                                        target =
                                            MappingTarget.Table(
                                                db(
                                                    if (b.entity.name ==
                                                        "place"
                                                    ) {
                                                        "t_stock"
                                                    } else {
                                                        "t_place"
                                                    },
                                                ),
                                            ),
                                    ),
                                )
                                other(
                                    "the rows of an entity",
                                    b.copy(whereFilter = WhereFilter.Sql("c_line = 1", 1, 0)),
                                )
                                if (b.whereFilter == null) {
                                    other("the rows of an entity, by a query", b.copy(whereFilter = byQuery))
                                }
                            } else {
                                other("the query of an entity", b.copy(target = MappingTarget.Table(db("t_block"))))
                            }
                        }
                        else -> Unit
                    }
                }
                add(
                    Change("the pairs of a relation", listOf("block_stock")) { m ->
                        m.relations {
                            if (it.qname ==
                                er("block_stock")
                            ) {
                                it.copy(joinPairs = listOf(AttributeJoinPair(er("block.line"), er("stock.line"))))
                            } else {
                                it
                            }
                        }
                    },
                )
                add(
                    Change("the entities of a relation", listOf("block_stock")) { m ->
                        m.relations {
                            if (it.qname ==
                                er("block_stock")
                            ) {
                                it.copy(
                                    toEntity = er("place"),
                                    joinPairs = listOf(AttributeJoinPair(er("block.id"), er("place.id"))),
                                )
                            } else {
                                it
                            }
                        }
                    },
                )
                add(
                    Change("no relation", listOf("block_stock")) { m ->
                        m.relations { r ->
                            r.takeIf {
                                it.qname !=
                                    er("block_stock")
                            }
                        }
                    },
                )
                add(
                    Change("the columns of a foreign key", listOf("fk_place")) { m ->
                        m.keys {
                            it.copy(fromColumns = listOf(db("t_block.c_qty")))
                        }
                    },
                )
                add(Change("no foreign key", listOf("fk_place")) { m -> m.keys { null } })
                for (q in base.queries.values) {
                    add(
                        Change("the text of a query", listOf(q.qname.name)) { m ->
                            val text =
                                q.sourceText
                                    .replace(
                                        " from ",
                                        ", 1 as one from ",
                                    ).replace("group by id, line", "group by id, line having sum(qty) > 1")
                                    .replace("c_qty > 0", "c_qty > 1")
                            m.copy(queries = m.queries + (q.qname to q.copy(sourceText = text)))
                        },
                    )
                }
            }

        // ---- the exceptions: the SQL may move and the fingerprint not ----

        /** Why the SQL of a statement may be another one after a change that no fingerprint shows. */
        class Exception(
            val reason: String,
            val holds: (Statement, Change) -> Boolean,
        )
        val exceptions =
            listOf(
                Exception(
                    "the order in which the table's own SQL names them, where nobody takes one by its place",
                ) { s, c ->
                    c.place && !s.byPlace
                },
                Exception("an attribute that nobody reads stands in the SQL of its table, and in no answer") { s, c ->
                    c.of.all { it.contains('.') } &&
                        if (c.place) !c.of.all { it in s.reads } else c.of.none { it in s.reads }
                },
                Exception(
                    "the compiler does not read `db-schema`; the manual says that no fingerprint covers it",
                ) { _, c ->
                    c.kind == "the schema of a table"
                },
            )

        for ((written, base) in mapOf("as they are" to base, "with a package" to packaged())) {
            "what the translator takes from the model is in the fingerprint, names written $written" {
                val before = corpus.associateWith { requireNotNull(sql(base, it.text)) { "refused: ${it.text}" } }

                fun fingerprint(
                    m: Model,
                    s: Statement,
                ): String {
                    val shared =
                        s.shared
                            ?: return ModelReads(
                                m,
                            ).of(query(SchemaCode.ER, "the_statement", s.text), overEntities = true)
                    // the recipe has one number, and the shared context another; either may be the one that moves
                    val entity = (m.schemas.getValue("er") as ErSchema).entities.getValue(er(shared))
                    val loaded = entities.map { it.qname.name }.filter { Regex("\\b$it\\b").containsMatchIn(s.text) }
                    return ModelReads(m).of(listOf(s.text), loaded.toSet(), apart = setOf(shared)) + "\n" +
                        RecipePieces.fingerprint(entity, m)
                }
                val held = corpus.associateWith { fingerprint(base, it) }
                val moved = mutableSetOf<String>()
                val missed =
                    changesOf(base).flatMap { c ->
                        val m = c.to(base)
                        corpus.mapNotNull { s ->
                            if (fingerprint(m, s) != held[s]) {
                                moved += c.kind
                                return@mapNotNull null
                            }
                            if (exceptions.any { it.holds(s, c) }) return@mapNotNull null
                            val now = sql(m, s.text)
                            if (now == null || now == before[s]) null else "$c | ${s.text}\n  ${before[s]}\n  $now"
                        }
                    }
                println("GUARD kinds that move a fingerprint: $moved")
                missed.groupBy { it.substringBefore(" of ") }.forEach { (k, v) ->
                    println("GUARD MISSED ${v.size} x $k")
                }
                missed.shouldBeEmpty()
            }
        }

        /** Each thing the translator can ask for: the change above that is made to it, or why there is none. */
        val covered =
            mapOf(
                "ModelTable.qname" to "the table of an entity",
                "ModelTable.columns" to "the place of a column",
                "ModelTable.primaryKey" to "the primary key of a table",
                "ModelTable.physicalSchema" to "the schema of a table",
                "ModelColumn.name" to "the column behind an attribute",
                "ModelColumn.surfaceType" to "the type of a column",
                "ModelColumn.nullable" to "the null mark of a column",
                "ModelColumn.physicalType" to "- a model's column gives none: the type comes from its name",
                "ModelEntity.qname" to "- another name is another entity, and the text says which",
                "ModelEntity.attributes" to "the place of an attribute",
                "ModelAttribute.name" to "one more attribute",
                "ModelAttribute.surfaceType" to "the type of an attribute",
                "ModelAttribute.nullable" to "the null mark of an attribute",
                "ModelAttribute.isKey" to "the key mark of an attribute",
                "ModelAttribute.physicalType" to "- a model's attribute gives none: the type comes from its name",
                "ModelRelation.fromEntity" to "the entities of a relation",
                "ModelRelation.toEntity" to "the entities of a relation",
                "ModelRelation.joinPairs" to "the pairs of a relation",
                "ModelForeignKey.from" to "the columns of a foreign key",
                "ModelForeignKey.to" to "the columns of a foreign key",
                "ToTable.table" to "the table of an entity",
                "ToTable.whereFilter" to "the rows of an entity",
                "ToQuery.query" to "the query of an entity",
                "ModelSavedQuery.qname" to "- another name is another query, and the text says which",
                "SavedQueryBody.planNode" to "the text of a query",
                "SavedQueryBody.parameters" to "- a query with parameters cannot be read by another",
                "SavedQueryBody.outputColumns" to "- none is given: they come from the text",
                "ParamSpec.name" to "- a query with parameters cannot be read by another",
                "ParamSpec.type" to "- a query with parameters cannot be read by another",
                "ModelFunction" to "- the model has no functions for the translator",
                "ModelHandle.attributeColumnRenames" to "the column behind an attribute",
                "ModelHandle.attributes" to "the place of an attribute",
                "ModelHandle.columns" to "the place of a column",
                "ModelHandle.currentVersion" to "- stands in no SQL",
                "ModelHandle.entities" to "one more attribute",
                "ModelHandle.entityMapping" to "the table of an entity",
                "ModelHandle.foreignKeys" to "no foreign key",
                "ModelHandle.functions" to "- the model has no functions for the translator",
                "ModelHandle.namespaces" to "- a name is found or it is not",
                "ModelHandle.relations" to "no relation",
                "ModelHandle.savedQueries" to "the text of a query",
                "ModelHandle.savedQueryBody" to "the text of a query",
                "ModelHandle.tables" to "the schema of a table",
            )

        "each thing the translator can ask the model for has a change of its own here, or a reason why not" {
            val types =
                listOf(
                    ModelTable::class,
                    ModelColumn::class,
                    ModelEntity::class,
                    ModelAttribute::class,
                    ModelRelation::class,
                    ModelForeignKey::class,
                    EntityMapping.ToTable::class,
                    EntityMapping.ToQuery::class,
                    ModelSavedQuery::class,
                    SavedQueryBody::class,
                    ParamSpec::class,
                )
            val asked =
                types.flatMap { t ->
                    t.java.declaredFields
                        .filterNot {
                            it.isSynthetic ||
                                java.lang.reflect.Modifier
                                    .isStatic(it.modifiers)
                        }.map { "${t.simpleName}.${it.name}" }
                } +
                    ModelHandle::class.java.declaredMethods
                        .filterNot {
                            it.isSynthetic ||
                                java.lang.reflect.Modifier
                                    .isStatic(it.modifiers)
                        }.map { "ModelHandle.${it.name}" } + ModelFunction::class.simpleName!!
            asked.toSortedSet() shouldBe covered.keys.toSortedSet()
            EntityMapping::class.java.permittedSubclasses
                .orEmpty()
                .map { it.simpleName }
                .toSet() shouldBe
                setOf("ToTable", "ToQuery")
            covered.values.filterNot { it.startsWith("- ") }.toSet() - changesOf(base).map { it.kind }.toSet() shouldBe
                emptySet()
        }
    })
