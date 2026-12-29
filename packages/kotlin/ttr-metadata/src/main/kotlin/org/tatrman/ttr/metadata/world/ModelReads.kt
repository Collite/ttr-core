// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.DbSchema
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.model.WhereFilter
import java.util.Locale

/**
 * What a statement over entities reads of [model], as text for the fingerprint of whatever holds the statement: for each
 * entity the table, view or query it is bound to, the column behind each attribute that the statement names, and the
 * content of such a query with what that one reads, and so on through.
 *
 * There is no SQL parser here. An entity and an attribute count when their name stands in the text as a word, and with
 * `*` every attribute does; so there may be one too many. A query over tables names no entity.
 */
class ModelReads(
    private val model: Model,
) {
    private val entities =
        model.schemas.values
            .filterIsInstance<ErSchema>()
            .flatMap { it.entities.values }
    private val bindings = model.mappings.filterIsInstance<Er2DbEntityMapping>().groupBy { it.entity }
    private val columns = model.mappings.filterIsInstance<Er2DbAttributeMapping>().groupBy { it.attribute }

    /** What the text of [query] reads. The text of an operation's query is over entities, [overEntities], wherever it stands. */
    fun of(
        query: Query,
        overEntities: Boolean = isOverEntities(query),
    ): String = Walk().apply { open += Step(query, overEntities) }.render(root = query)

    /**
     * What a recipe's [statements] read, which load the entities named [loaded]. They write out every join, so no relation
     * counts. A statement says something of the entities it names; one that reads what others gave may write `*` and names
     * none. The entities [apart] are left out wherever they are read: they have a fingerprint of their own.
     */
    fun of(
        statements: List<String>,
        loaded: Set<String>,
        apart: Set<String> = emptySet(),
    ): String {
        val walk = Walk(apart)
        val texts = statements.map { Named(it) }
        for (e in entities.filter { it.qname.name in loaded }) {
            // An entity that no statement names is read by all that they say.
            texts.filter { it.has(e.qname.name) }.ifEmpty { texts }.forEach { walk.read(e, it) }
        }
        return walk.render(root = null)
    }

    private class Step(
        val query: Query,
        val overEntities: Boolean,
    )

    private inner class Walk(
        private val apart: Set<String> = emptySet(),
    ) {
        val open = ArrayDeque<Step>()
        private val queries = linkedMapOf<QualifiedName, Query>()
        private val attributes = linkedMapOf<Entity, MutableSet<Attribute>>()
        private val next = mutableMapOf<QualifiedName, MutableSet<QualifiedName>>()
        private var joins = false

        fun read(
            entity: Entity,
            by: Named,
        ) {
            if (entity.qname.name in apart) return
            attributes.getOrPut(entity) { linkedSetOf() } += entity.attributes.filter { by.star || by.has(simple(it)) }
            queriesBehind(entity).forEach { open += Step(it, isOverEntities(it)) }
        }

        fun render(root: Query?): String {
            while (open.isNotEmpty()) step(open.removeFirst())
            circle()
            val relations = if (joins) relations() else emptyList()
            val lines =
                attributes.entries.map { (e, named) -> entity(e, named) }.sorted() + relations +
                    queries.values
                        .filter { it.qname != root?.qname }
                        .map { content(it) }
                        .sorted()
            return lines.joinToString("\n")
        }

        private fun step(s: Step) {
            if (queries.putIfAbsent(s.query.qname, s.query) != null) return
            val named = Named(s.query.sourceText, s.query.sourceLanguage.equals("sql", ignoreCase = true))
            val behind = next.getOrPut(s.query.qname) { linkedSetOf() }
            if (named.has("obj")) {
                model.queries.values.filter { named.has(it.qname.name) && it.qname != s.query.qname }.forEach {
                    open += Step(it, isOverEntities(it))
                    if (named.reads(it.qname.name, "obj")) behind += it.qname
                }
                if (named.reads(s.query.qname.name, "obj")) behind += s.query.qname
            }
            if (!s.overEntities) return
            joins = joins || named.has("join")
            for (e in entities.filter { named.has(it.qname.name) }) {
                read(e, named)
                if (named.reads(e.qname.name, null)) behind += queriesBehind(e).map { it.qname }
            }
        }

        /** A name after `from` or `join` leads on for certain; one that merely stands in the text need not be the entity. */
        private fun circle() {
            val done = mutableSetOf<QualifiedName>()

            fun visit(
                q: QualifiedName,
                path: List<QualifiedName>,
            ) {
                require(q !in path) {
                    "the queries ${path.dropWhile { it != q }.joinToString(
                        ", ",
                    ) { "'${it.name}'" }} read each other in a circle"
                }
                if (q in done) return
                next[q].orEmpty().forEach { visit(it, path + q) }
                done += q
            }
            next.keys.toList().forEach { visit(it, emptyList()) }
        }

        /**
         * Who writes `join` without a condition gets that of the model's relation between the two entities. One that has no
         * pairs of attributes takes them from the foreign keys and the columns behind the attributes, so there all count.
         */
        private fun relations(): List<String> {
            val read = attributes.keys.map { it.qname }.toSet()
            val used =
                model.schemas.values
                    .filterIsInstance<ErSchema>()
                    .flatMap { it.relations.values }
                    .filter { it.fromEntity in read && it.toEntity in read }
            val pairs = used.flatMap { it.joinPairs }.flatMap { listOf(it.fromAttr, it.toAttr) }.toSet()
            val derived = used.filter { it.joinPairs.isEmpty() }.flatMap { listOf(it.fromEntity, it.toEntity) }.toSet()
            attributes.forEach { (e, named) ->
                named += e.attributes.filter { e.qname in derived || it.qname in pairs }
            }
            val keys =
                model.schemas.values
                    .filterIsInstance<DbSchema>()
                    .flatMap { it.foreignKeys.values }
                    .takeIf { derived.isNotEmpty() }
                    .orEmpty()
            return used
                .map { r ->
                    val on = r.joinPairs.map { "${it.fromAttr.dotted()} = ${it.toAttr.dotted()}" }.sorted()
                    "relation ${r.fromEntity.dotted()} ${r.toEntity.dotted()} on [${on.joinToString(", ")}]"
                }.sorted() +
                keys
                    .map { k ->
                        "foreign_key ${k.fromColumns.map { it.dotted() }} ${k.toColumns.map { it.dotted() }}"
                    }.sorted()
        }
    }

    private fun entity(
        e: Entity,
        named: Set<Attribute>,
    ): String {
        val bound =
            bindings[e.qname]
                .orEmpty()
                .map { m ->
                    val target =
                        when (val t = m.target) {
                            is MappingTarget.Table -> "table ${t.qname.dotted()}"
                            is MappingTarget.View -> "view ${t.qname.dotted()}"
                            is MappingTarget.SqlQuery -> "query ${t.qname.name}"
                        }
                    target + (m.whereFilter?.let { " where ${filter(it)}" } ?: "")
                }.distinct()
                .sorted()
        val behind =
            named.map { a ->
                val column =
                    columns[a.qname]
                        .orEmpty()
                        .map { m ->
                            when (val t = m.target) {
                                is AttributeMappingTarget.Column -> t.qname.dotted()
                                is AttributeMappingTarget.Expression -> JsonPrimitive(t.raw).toString()
                            }
                        }.distinct()
                        .sorted()
                "${simple(a)}: ${a.type} ${a.length ?: ""} ${a.precision ?: ""} <- ${column.joinToString(" | ")}"
            }
        return "entity ${e.qname.name} = ${bound.joinToString(" | ")} { ${behind.sorted().joinToString("; ")} }"
    }

    private fun filter(f: WhereFilter): String =
        when (f) {
            is WhereFilter.Sql -> JsonPrimitive(f.sql).toString()
            is WhereFilter.Fields ->
                f.fields
                    .toSortedMap()
                    .entries
                    .joinToString("; ") { "${it.key}: ${JsonPrimitive(it.value)}" }
        }

    private fun queriesBehind(e: Entity): List<Query> =
        bindings[e.qname]
            .orEmpty()
            .mapNotNull { (it.target as? MappingTarget.SqlQuery)?.qname }
            .flatMap { target ->
                // A binding may say `db.query` of a query that is loaded under its own schema.
                model.queries[target]?.let(::listOf) ?: model.queries.values.filter { it.qname.name == target.name }
            }.distinct()

    companion object {
        private fun isOverEntities(q: Query) = q.qname.schemaCode == SchemaCode.ER

        private fun simple(a: Attribute) = a.qname.name.substringAfterLast('.')

        /** All of a query that changes what it answers, on one line. */
        fun content(q: Query): String {
            val parameters =
                q.parameters.joinToString("; ") { p ->
                    val default = p.defaultValue?.let { JsonPrimitive(it).toString() }
                    "${p.name}: ${p.type} $default [${p.binds.joinToString(", ")}]"
                }
            return "query ${q.qname.name} { language: ${q.sourceLanguage}; dialect: ${q.dialect}; " +
                "skip_security: ${q.skipSecurity}; parameters: {$parameters}; text: ${JsonPrimitive(q.sourceText)} }"
        }
    }

    /** The names in a text, whatever stands around them, and in any case. */
    private class Named(
        private val text: String,
        sql: Boolean = true,
    ) {
        private val words = WORD.findAll(text).map { it.value.lowercase(Locale.ROOT) }.toSet()

        /** Every attribute is read: `*`, and not a product or `count(*)`; a language that is no SQL need not write one. */
        val star: Boolean =
            !sql || has("natural") || listOf(text, COMMENT.replace(text, " ")).any { STAR.containsMatchIn(it) }

        fun has(name: String): Boolean =
            if (WORD.matches(name)) {
                name.lowercase(Locale.ROOT) in words
            } else {
                text.contains(name, ignoreCase = true)
            }

        /** [name] stands where a relation is read, and is no `with` of the text itself; under [catalog] if one is given. */
        fun reads(
            name: String,
            catalog: String?,
        ): Boolean {
            val written = "[\"`\\[]?${Regex.escape(name)}[\"`\\]]?(?![\\p{L}\\p{N}_])"
            val before = if (catalog == null) "(?:(?:$ER)?$ENTITY)?" else part(catalog) + part("[\\p{L}\\p{N}_]+")
            val plain = COMMENT.replace(text, " ")
            return Regex("\\b(?:from|join)\\s+$before$written", RegexOption.IGNORE_CASE).containsMatchIn(plain) &&
                !Regex("$written\\s*(?:\\([^()]*\\)\\s*)?as\\s*\\(", RegexOption.IGNORE_CASE).containsMatchIn(plain)
        }

        private companion object {
            fun part(name: String) = "[\"`\\[]?$name[\"`\\]]?\\s*\\.\\s*"

            val ER = part("er")
            val ENTITY = part("entity")
            val WORD = Regex("[\\p{L}\\p{N}_]+")
            val COMMENT = Regex("--[^\\n]*|/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
            val STAR =
                Regex(
                    "(?:\\b(?:select|distinct|all)|[,.])\\s*\\*|\\*\\s*(?:\\bfrom\\b|[,;]|$)|(?<!\\()\\*\\s*\\)",
                    RegexOption.IGNORE_CASE,
                )
        }
    }
}
