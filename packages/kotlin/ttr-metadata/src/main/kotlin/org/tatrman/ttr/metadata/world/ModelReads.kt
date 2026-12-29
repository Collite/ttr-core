// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.DbForeignKey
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

/**
 * What a statement over entities reads of [model], as text for the fingerprint of whatever holds the statement: for each
 * entity the table, view or query it is bound to, the column behind each attribute that the statement names, and the
 * content of such a query with what that one reads, and so on through.
 *
 * There is no SQL parser here. An entity and an attribute count when their name stands in the text as a word, and with
 * `*` every attribute does; so there may be one too many. Where this cannot tell which attributes a text reads, all count; a
 * name written with escapes is an error, for it may be any. A query over tables names no entity.
 *
 * A join without a condition takes one from the model: a relation of the two entities, or a foreign key of the tables below
 * them, which the translator looks for when the queries behind the entities are in their place. So everything that is read,
 * at whatever depth, is one set, and each relation and each foreign key between two of the set counts, however a text joins
 * them. The attributes at their ends count too, named or not.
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
    private val keys =
        model.schemas.values
            .filterIsInstance<DbSchema>()
            .flatMap { it.foreignKeys.values }

    /** What the text of [query] reads. The text of an operation's query is over entities, [overEntities], wherever it stands. */
    fun of(
        query: Query,
        overEntities: Boolean = isOverEntities(query),
    ): String = Walk().apply { open += Step(query, overEntities) }.render(root = query)

    /**
     * What a recipe's [statements] read, which load the entities named [loaded]. A statement says something of the entities
     * it names; one that reads what others gave may write `*` and names none. What the entities [apart] are bound to is left
     * out wherever they are read, for they have a fingerprint of their own. That one does not cover a relation or a key
     * between them and the others, so it counts here.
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

    /** A query to read; of one that stands [aside] only what it reaches counts, for its content is covered elsewhere. */
    private class Step(
        val query: Query,
        val overEntities: Boolean,
        val aside: Boolean = false,
    )

    private inner class Walk(
        private val apart: Set<String> = emptySet(),
    ) {
        val open = ArrayDeque<Step>()
        private val queries = linkedMapOf<QualifiedName, Query>()
        private val attributes = linkedMapOf<Entity, MutableSet<Attribute>>()
        private val next = mutableMapOf<QualifiedName, MutableSet<QualifiedName>>()
        private val aside = mutableSetOf<QualifiedName>()
        private val reached = mutableSetOf<QualifiedName>()
        private val tables = mutableSetOf<String>()

        fun read(
            entity: Entity,
            by: Named,
            under: Boolean = false,
        ) {
            val out = under || entity.qname.name in apart
            reached += entity.qname
            bindings[entity.qname].orEmpty().forEach { m ->
                when (val t = m.target) {
                    is MappingTarget.Table -> tables += t.qname.dotted().lowercase()
                    is MappingTarget.View -> tables += t.qname.dotted().lowercase()
                    is MappingTarget.SqlQuery -> Unit
                }
            }
            if (!out) {
                val all = by.star || by.renames(entity.qname.name)
                attributes.getOrPut(entity) { linkedSetOf() } +=
                    entity.attributes.filter { all || by.has(simple(it)) }
            }
            queriesBehind(entity).forEach { open += Step(it, isOverEntities(it), out) }
        }

        fun render(root: Query?): String {
            while (open.isNotEmpty()) step(open.removeFirst())
            circle()
            val joins = relations() + foreignKeys()
            val lines =
                attributes.entries.map { (e, named) -> entity(e, named) }.sorted() + joins +
                    queries.values
                        .filter { it.qname != root?.qname }
                        .map { content(it) }
                        .sorted()
            return lines.joinToString("\n")
        }

        private fun step(s: Step) {
            if (s.aside) {
                if (!aside.add(s.query.qname)) return
            } else if (queries.putIfAbsent(s.query.qname, s.query) != null) {
                return
            }
            val named = Named(s.query.sourceText, s.query.sourceLanguage.equals("sql", ignoreCase = true))
            val behind = if (s.aside) linkedSetOf() else next.getOrPut(s.query.qname) { linkedSetOf() }
            require(!named.escaped) {
                "query '${s.query.qname.name}' writes a name with escapes, U&\"…\"; write the name as it is"
            }
            // a table may stand in a text over entities too
            tables += keys.flatMap { ends(it) }.filter { named.has(it.substringAfterLast('.')) }
            if (named.has("obj")) {
                model.queries.values.filter { named.has(it.qname.name) && it.qname != s.query.qname }.forEach {
                    open += Step(it, isOverEntities(it), s.aside)
                    if (named.reads(it.qname.name, "obj")) behind += it.qname
                }
                if (named.reads(s.query.qname.name, "obj")) behind += s.query.qname
            }
            if (!s.overEntities) return
            for (e in entities.filter { named.has(it.qname.name) }) {
                read(e, named, s.aside)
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
                    "queries ${path.dropWhile { it != q }.joinToString(
                        ", ",
                    ) { "'${it.name}'" }} read each other in a circle"
                }
                if (q in done) return
                next[q].orEmpty().forEach { visit(it, path + q) }
                done += q
            }
            next.keys.toList().forEach { visit(it, emptyList()) }
        }

        private fun relations(): List<String> {
            val used =
                model.schemas.values
                    .filterIsInstance<ErSchema>()
                    .flatMap { it.relations.values }
                    .filter { it.fromEntity in reached && it.toEntity in reached }
            val ends = used.flatMap { it.joinPairs }.flatMap { listOf(it.fromAttr, it.toAttr) }.toSet()
            attributes.forEach { (e, named) -> named += e.attributes.filter { it.qname in ends } }
            return used
                .map { r ->
                    val on = r.joinPairs.map { "${it.fromAttr.dotted()} = ${it.toAttr.dotted()}" }.sorted()
                    "relation ${r.fromEntity.dotted()} ${r.toEntity.dotted()} on [${on.joinToString(", ")}]"
                }.sorted()
        }

        /** Behind a query the column of a key may have any name, so there every attribute of the entity is an end. */
        private fun foreignKeys(): List<String> {
            val used = keys.filter { k -> ends(k).all { it in tables } }
            if (used.isEmpty()) return emptyList()
            val ends = used.flatMap { it.fromColumns + it.toColumns }.map { it.name.substringAfterLast('.') }
            attributes.forEach { (e, named) ->
                named +=
                    e.attributes.filter { a ->
                        queriesBehind(e).isNotEmpty() ||
                            (columnsOf(a) + simple(a)).any { c -> ends.any { it.equals(c, ignoreCase = true) } }
                    }
            }
            return used
                .map { k ->
                    "foreign_key ${k.fromColumns.map { it.dotted() }} ${k.toColumns.map { it.dotted() }}"
                }.sorted()
        }
    }

    /** The tables a key stands between, in small letters. */
    private fun ends(k: DbForeignKey): Set<String> =
        (k.fromColumns + k.toColumns).map { it.dotted().substringBeforeLast('.').lowercase() }.toSet()

    private fun columnsOf(a: Attribute): List<String> =
        columns[a.qname]
            .orEmpty()
            .mapNotNull { (it.target as? AttributeMappingTarget.Column)?.qname?.name?.substringAfterLast('.') }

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
        private val words = WORD.findAll(text).map { fold(it.value) }.toSet()

        private val plain = COMMENT.replace(text, " ")

        /** A name is written with escapes, `U&"\0061"`. A literal written so names nothing. */
        val escaped = ESCAPED.containsMatchIn(text)

        /**
         * Every attribute is read: `*`, and not a product or `count(*)`; a word that reads all without one; a language that
         * is no SQL need not write one. Where a comment and quotes stand in one text, one may stand in the other, and it
         * counts as reading all.
         */
        val star: Boolean =
            !sql ||
                ALL.any { has(it) } ||
                (COMMENT_MARK.containsMatchIn(text) && text.any { it in QUOTES }) ||
                listOf(text, plain).any { STAR.containsMatchIn(it) }

        fun has(name: String): Boolean =
            if (WORD.matches(name)) fold(name) in words else text.contains(name, ignoreCase = true)

        /** [name] stands where a relation is read, and is no `with` of the text itself; under [catalog] if one is given. */
        fun reads(
            name: String,
            catalog: String?,
        ): Boolean {
            val written = "[\"`\\[]?${Regex.escape(name)}[\"`\\]]?(?![\\p{L}\\p{N}_])"
            val before = if (catalog == null) "(?:(?:$ER)?$ENTITY)?" else part(catalog) + part("[\\p{L}\\p{N}_]+")
            return Regex("\\b(?:from|join)\\s+$before$written", RegexOption.IGNORE_CASE).containsMatchIn(plain) &&
                !Regex("$written\\s*(?:\\([^()]*\\)\\s*)?as\\s*\\(", RegexOption.IGNORE_CASE).containsMatchIn(plain)
        }

        /** [name] has its columns named anew by their place, `block as b(one, two)`, so each of them may be read. */
        fun renames(name: String): Boolean =
            Regex("(?:${Regex.escape(name)}[\"`\\]]?|\\))\\s*(?:\\bas\\b\\s*)?$ALIAS\\s*\\(", RegexOption.IGNORE_CASE)
                .containsMatchIn(plain)

        private companion object {
            /** Two names are the same when their capitals are, letter by letter, as the translator compares them. */
            fun fold(name: String) = name.map { it.uppercaseChar().lowercaseChar() }.joinToString("")

            fun part(name: String) = "[\"`\\[]?$name[\"`\\]]?\\s*\\.\\s*"

            val ER = part("er")
            val ENTITY = part("entity")
            val WORD = Regex("[\\p{L}\\p{N}_]+")
            val ESCAPED = Regex("\\bu&\\s*\"", RegexOption.IGNORE_CASE)
            val ALL =
                listOf("natural", "table", "tablesample", "system_time", "pivot", "unpivot", "match_recognize")

            /** A name in quotes, or a word that may not stand there for another reason. */
            const val ALIAS =
                "(?:\"[^\"]*\"|`[^`]*`|\\[[^\\]]*]|\\b(?!(?:where|on|using|and|or|not|in|over|filter|union|except|" +
                    "intersect|minus|having|when|then|else|as|like|between|values|select|all|any|some|exists)\\b)" +
                    "[\\p{L}_][\\p{L}\\p{N}_$]*)"
            const val QUOTES = "'\"[`"
            val COMMENT_MARK = Regex("--|//|/\\*")
            val COMMENT = Regex("(?:--|//)[^\\r\\n]*|/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
            val STAR =
                Regex(
                    "(?:\\b(?:select|distinct|all)|[,.])\\s*\\*|\\*\\s*(?:\\bfrom\\b|[,;]|$)|(?<!\\()\\*\\s*\\)",
                    RegexOption.IGNORE_CASE,
                )
        }
    }
}
