// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.DbColumn
import org.tatrman.ttr.metadata.model.DbForeignKey
import org.tatrman.ttr.metadata.model.DbSchema
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.Relation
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
 * them. The attributes at their ends count too, named or not, and so does every attribute that has the name of one: with that
 * name twice on a side the translator finds no condition. A saved query meets an entity by its key, so the key counts always.
 *
 * Of an attribute that counts there is its type, whether it is optional or of the key, and the column behind it with that
 * one's type; the translator writes another condition by each. Where a text reads all, they stand in the model's order, for a
 * text may take them by their place.
 */
class ModelReads(
    private val model: Model,
) {
    private val entities =
        model.schemas.values
            .filterIsInstance<ErSchema>()
            .flatMap { it.entities.values }
    private val bindings = EntityBindings(model)
    private val databases = model.schemas.values.filterIsInstance<DbSchema>()
    private val keys = databases.flatMap { it.foreignKeys.values }

    /** The columns of each table and view by its name in small letters, in the model's order. */
    private val tableColumns: Map<String, List<DbColumn>> =
        databases
            .flatMap { d ->
                d.tables.values.map { it.qname to it.columns } + d.views.values.map { it.qname to it.columns }
            }.groupBy({ it.first.dotted().lowercase() }, { it.second })
            .mapValues { it.value.flatten() }

    /** What the text of [query] reads. The text of an operation's query is over entities, [overEntities], wherever it stands. */
    fun of(
        query: Query,
        overEntities: Boolean = isOverEntities(query),
    ): String = Walk().apply { open += Step(query, overEntities) }.render(root = query)

    /** What [entity] reads that is used as a whole, with every attribute of it. */
    fun of(entity: Entity): String = Walk().apply { read(entity, Named("*")) }.render(root = null)

    /**
     * What a recipe's [statements] read, which load the entities named [loaded] and the [tables]. A statement says something
     * of the entities and tables it names; one that reads what others gave may write `*` and names none. What the entities
     * [apart] are bound to is left out wherever they are read, for they have a fingerprint of their own. That one does not
     * cover a relation or a key between them and the others, so it counts here.
     */
    fun of(
        statements: List<String>,
        loaded: Set<String>,
        apart: Set<String> = emptySet(),
        tables: Set<String> = emptySet(),
    ): String {
        val walk = Walk(apart)
        val texts = statements.map { Named(it) }

        // What no statement names is read by all that they say.
        fun by(name: String) = texts.filter { it.has(name) }.ifEmpty { texts }
        for (e in entities.filter { it.qname.name in loaded }) by(e.qname.name).forEach { walk.read(e, it) }
        for (t in tables.map { it.lowercase() }) by(t.substringAfterLast('.')).forEach { walk.read(t, it) }
        return walk.render(root = null)
    }

    /** [entity] is bound once and no binding that means it leads to nothing, [EntityBindings.check]. */
    fun checkBound(entity: Entity) = bindings.check(entity)

    /**
     * Each entity that the text of [query] reads, or that of a query behind it, with the query that reads it. This is
     * for whoever refuses what such an entity lacks. So only a name after `from` or `join` counts, and none of the
     * text's own `with`. A fingerprint takes [of], which may have one too many.
     *
     * It goes by words. The second name of a list with commas is not found, nor the first one behind a bracket,
     * `from (order join customer on …)`. And one is found that is no relation: in `extract(year from status)` and its
     * like, and in a literal that has the words.
     */
    fun readers(query: Query): List<Pair<Query, Entity>> {
        val found = mutableListOf<Pair<Query, Entity>>()
        val open = ArrayDeque(listOf(query))
        val seen = mutableSetOf(query.qname)
        while (open.isNotEmpty()) {
            val q = open.removeFirst()
            val by = named(q)
            val next = saved(by).filter { by.under("obj", it.qname.name) }.toMutableList()
            if (q === query || isOverEntities(q)) {
                for (e in entities.filter { by.reads(it.qname.name, null) }) {
                    found += q to e
                    next += bindings.queriesOf(e) + queriesOfRows(e)
                }
            }
            open += next.filter { seen.add(it.qname) }
        }
        return found
    }

    /** The saved queries that the rows of [entity] are taken by: those that its `whereFilter` reads. */
    fun queriesOfRows(entity: Entity): List<Query> =
        conditions(entity).flatMap { by -> saved(by).filter { by.under("obj", it.qname.name) } }.distinct()

    /**
     * The queries over entities that the rows of [entity] come from by the way of tables: those that its `whereFilter` reads,
     * or a query over tables behind it, and so on through.
     */
    fun entityQueriesByTables(entity: Entity): List<Query> {
        val open = ArrayDeque(queriesOfRows(entity) + bindings.queriesOf(entity).filterNot(::isOverEntities))
        val seen = linkedSetOf<Query>()
        while (open.isNotEmpty()) {
            val q = open.removeFirst()
            if (!seen.add(q) || isOverEntities(q)) continue
            val by = named(q)
            open += saved(by).filter { by.under("obj", it.qname.name) }
        }
        return seen.filter(::isOverEntities)
    }

    private fun named(q: Query) = Named(q.sourceText, q.sourceLanguage.equals("sql", ignoreCase = true))

    private fun conditions(entity: Entity): List<Named> =
        bindings.of(entity).mapNotNull { it.whereFilter as? WhereFilter.Sql }.map { f ->
            Named(f.sql).also {
                require(!it.escaped) {
                    "the binding of the entity '${entity.qname.name}' writes a name with escapes, U&\"…\"; write the name as it is"
                }
            }
        }

    /** The saved queries that [by] names; a text that is no SQL may name one in another way than `obj.query.x`. */
    private fun saved(by: Named): List<Query> =
        if (by.sql && !by.has("obj")) emptyList() else model.queries.values.filter { by.has(it.qname.name) }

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

        /** The columns that count of each table, which a query over tables names. */
        private val named = linkedMapOf<String, MutableSet<DbColumn>>()

        /** The entities and tables of which a text reads all, and so perhaps by the place. */
        private val whole = mutableSetOf<Any>()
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
            checkBound(entity)
            tables += tablesOf(entity)
            if (!out) {
                val all = by.star || by.renames(entity.qname.name)
                if (all) whole += entity
                attributes.getOrPut(entity) { linkedSetOf() } +=
                    entity.attributes.filter { all || by.has(simple(it)) }
            }
            rows(entity, out)
            bindings.queriesOf(entity).forEach { open += Step(it, isOverEntities(it), out) }
        }

        fun read(
            table: String,
            by: Named,
        ) {
            tables += table
            count(table, by)
        }

        /** The columns of [table] that [by] names. */
        private fun count(
            table: String,
            by: Named,
        ) {
            val all = by.star || by.renames(table.substringAfterLast('.'))
            if (all) whole += table
            named.getOrPut(table) { linkedSetOf() } +=
                tableColumns[table].orEmpty().filter { all || by.has(simple(it.qname)) }
        }

        /**
         * The binding's own condition is a text over its table, which it need not name, and over others and over saved
         * queries, which it does.
         */
        private fun rows(
            entity: Entity,
            out: Boolean,
        ) {
            for (by in conditions(entity)) {
                if (!out) columns(by, overEntities = false, always = tablesOf(entity))
                tables += keysIn(by)
                saved(by).forEach { open += Step(it, isOverEntities(it), out) }
            }
        }

        /** The tables that [by] names and that a foreign key stands at. */
        private fun keysIn(by: Named) = keys.flatMap { ends(it) }.filter { by.has(it.substringAfterLast('.')) }

        fun render(root: Query?): String {
            while (open.isNotEmpty()) step(open.removeFirst())
            circle()
            val joins = joins()
            val lines =
                attributes.entries.map { (e, named) -> entity(e, named, e in whole) }.sorted() + joins + tables() +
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
            val named = named(s.query)
            if (!s.aside) columns(named, s.overEntities)
            val behind = if (s.aside) linkedSetOf() else next.getOrPut(s.query.qname) { linkedSetOf() }
            require(!named.escaped) {
                "query '${s.query.qname.name}' writes a name with escapes, U&\"…\"; write the name as it is"
            }
            // a table may stand in a text over entities too
            tables += keysIn(named)
            for (q in saved(named)) {
                if (q.qname != s.query.qname) open += Step(q, isOverEntities(q), s.aside)
                if (named.reads(q.qname.name, "obj")) behind += q.qname
            }
            if (!s.overEntities) return
            for (e in entities.filter { named.has(it.qname.name) }) {
                read(e, named, s.aside)
                if (named.reads(e.qname.name, null)) {
                    behind +=
                        (bindings.queriesOf(e) + queriesOfRows(e)).map { it.qname }
                }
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

        /** The columns that a query over tables reads. A text over entities may read a table by its whole name. */
        private fun columns(
            by: Named,
            overEntities: Boolean,
            always: List<String> = emptyList(),
        ) {
            for (table in tableColumns.keys) {
                val name = table.substringAfterLast('.')
                val under = !overEntities || !by.sql || by.under("db", name)
                if (table in always || (by.has(name) && under)) count(table, by)
            }
        }

        /** The relations and the keys between two of what is read; the attributes and the columns at their ends count. */
        private fun joins(): List<String> {
            val relations =
                model.schemas.values
                    .filterIsInstance<ErSchema>()
                    .flatMap { it.relations.values }
                    .filter { r -> listOf(r.fromEntity, r.toEntity).all { it.copy(`package` = "") in reached } }
            val used = keys.filter { k -> ends(k).all { it in tables } }
            val columnEnds = used.flatMap { it.fromColumns + it.toColumns }.map { simple(it).lowercase() }.toSet()

            fun isEnd(a: Attribute) = (columnsOf(a) + simple(a)).any { it.lowercase() in columnEnds }
            val read = entities.filter { it.qname in reached }.flatMap { it.attributes }
            val ends =
                relations.flatMap { it.joinPairs }.flatMap { listOf(simple(it.fromAttr), simple(it.toAttr)) } +
                    read.filter { it.isKey || isEnd(it) }.map(::simple)
            val names = ends.map { it.lowercase() }.toSet()
            attributes.forEach { (e, counted) ->
                // Behind a query the column of a key may have any name, so there every attribute of the entity is an end.
                val all = used.isNotEmpty() && bindings.queriesOf(e).isNotEmpty()
                counted += e.attributes.filter { all || simple(it).lowercase() in names || isEnd(it) }
            }
            for (table in named.keys + attributes.keys.flatMap(::tablesOf)) {
                val met = tableColumns[table].orEmpty().filter { simple(it.qname).lowercase() in columnEnds }
                named.getOrPut(table) { linkedSetOf() } += met
            }
            return relations.map(::relation).sorted() + used.map(::key).sorted()
        }

        /** Each table that is read, with the columns that count: those a query names and those behind an attribute. */
        private fun tables(): List<String> {
            attributes.forEach { (e, counted) ->
                val bound = tablesOf(e)
                counted.forEach { a ->
                    val written =
                        bindings.of(a).mapNotNull { (it.target as? AttributeMappingTarget.Column)?.qname }
                    // The translator takes the last part of a column's name, and the table is the entity's.
                    val names = written.map(::simple).ifEmpty { listOf(simple(a)) }
                    val behind =
                        written.map { it.dotted().lowercase() } +
                            bound.flatMap { t -> names.map { "$t.${it.lowercase()}" } }
                    behind.toSet().forEach { column ->
                        val table = column.substringBeforeLast('.')
                        named.getOrPut(table) { linkedSetOf() } +=
                            tableColumns[table].orEmpty().filter { it.qname.dotted().lowercase() == column }
                    }
                }
            }
            return named
                .filterValues { it.isNotEmpty() }
                .map { (table, counted) ->
                    val columns = tableColumns.getValue(table).filter { it in counted }
                    val lines =
                        columns.map {
                            "${simple(
                                it.qname,
                            )}: ${it.dataType}${if (it.nullable) " optional" else ""}"
                        }
                    "columns $table { ${(if (table in whole) lines else lines.sorted()).joinToString("; ")} }"
                }.sorted()
        }
    }

    private fun relation(r: Relation): String {
        val on = r.joinPairs.map { "${it.fromAttr.dotted()} = ${it.toAttr.dotted()}" }.sorted()
        return "relation ${r.fromEntity.dotted()} ${r.toEntity.dotted()} on [${on.joinToString(", ")}]"
    }

    private fun key(k: DbForeignKey) =
        "foreign_key ${k.fromColumns.map { it.dotted() }} ${k.toColumns.map { it.dotted() }}"

    /** The table or the view that [e] is bound to, in small letters; none for one on a query. */
    private fun tablesOf(e: Entity): List<String> =
        bindings.of(e).mapNotNull { m ->
            when (val t = m.target) {
                is MappingTarget.Table -> table(t.qname)
                is MappingTarget.View -> table(t.qname)
                is MappingTarget.SqlQuery -> null
            }
        }

    /** The name of a table in small letters; its kind may stand in it, `db.dbo.table.orders`. */
    private fun table(q: QualifiedName): String =
        EntityBindings.readings(q).map { it.dotted().lowercase() }.let { all ->
            all.firstOrNull { it in tableColumns } ?: all.first()
        }

    /** The tables a key stands between, in small letters. */
    private fun ends(k: DbForeignKey): Set<String> =
        (k.fromColumns + k.toColumns).map { table(it.copy(name = it.name.substringBeforeLast('.', ""))) }.toSet()

    private fun columnsOf(a: Attribute): List<String> =
        bindings.of(a).mapNotNull { (it.target as? AttributeMappingTarget.Column)?.qname?.let(::simple) }

    private fun entity(
        e: Entity,
        counted: Set<Attribute>,
        inOrder: Boolean,
    ): String {
        val bound =
            bindings
                .of(e)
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
            e.attributes.filter { it in counted }.map { a ->
                val column =
                    bindings
                        .of(a)
                        .map { m ->
                            when (val t = m.target) {
                                is AttributeMappingTarget.Column -> t.qname.dotted()
                                is AttributeMappingTarget.Expression -> JsonPrimitive(t.raw).toString()
                            }
                        }.distinct()
                val marks = (if (a.isKey) "key " else "") + (if (a.nullable) "optional " else "")
                "${simple(a)}: ${a.type} ${a.length ?: ""} ${a.precision ?: ""} $marks<- ${column.joinToString(" | ")}"
            }
        return "entity ${e.qname.name} = ${bound.joinToString(
            " | ",
        )} { ${(if (inOrder) behind else behind.sorted()).joinToString("; ")} }"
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

    companion object {
        private fun isOverEntities(q: Query) = q.qname.schemaCode == SchemaCode.ER

        private fun simple(a: Attribute) = simple(a.qname)

        private fun simple(q: QualifiedName) = q.name.substringAfterLast('.')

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
        val sql: Boolean = true,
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

        /**
         * [name] stands where a relation is read, and is no `with` of the text itself; under [catalog] if one is given.
         * What stands after `is distinct from` is a value.
         */
        fun reads(
            name: String,
            catalog: String?,
        ): Boolean {
            val written = "[\"`\\[]?${Regex.escape(name)}[\"`\\]]?(?![\\p{L}\\p{N}_])"
            val before = if (catalog == null) "(?:(?:$ER)?$ENTITY)?" else part(catalog) + part("[\\p{L}\\p{N}_]+")
            val read = "(?:(?<!\\bdistinct\\s{1,99})\\bfrom|\\bjoin)\\s+$before$written"
            return Regex(read, RegexOption.IGNORE_CASE).containsMatchIn(plain) &&
                !Regex("$written\\s*(?:\\([^()]*\\)\\s*)?as\\s*\\(", RegexOption.IGNORE_CASE).containsMatchIn(plain)
        }

        /** [name] stands under [catalog], as `db.dbo.orders` does. */
        fun under(
            catalog: String,
            name: String,
        ): Boolean =
            Regex(
                part("\\b$catalog") + part("[\\p{L}\\p{N}_]+") + "[\"`\\[]?${Regex.escape(name)}(?![\\p{L}\\p{N}_])",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(plain)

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

            /** A name in quotes, which may hold the quote twice, or a word that may not stand there for another reason. */
            const val ALIAS =
                "(?:\"(?:[^\"]|\"\")*\"|`(?:[^`]|``)*`|\\[(?:[^\\]]|]])*]|" +
                    "(?<![\\p{L}\\p{N}_])(?!(?:where|on|using|and|or|not|in|over|filter|union|except|" +
                    "intersect|minus|having|when|then|else|as|like|between|values|select|all|any|some|exists)\\b)" +
                    "[^\\s(),.;:=<>+*/%|!&'\"`\\[\\]-]+)"
            const val QUOTES = "'\"[`"
            val COMMENT_MARK = Regex("--|//|/\\*")
            val COMMENT = Regex("(?:--|//)[^\\r\\n]*|/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
            val STAR =
                Regex(
                    "(?:\\b(?:select|distinct|all)|[,.])\\s*\\*|\\*\\s*(?:\\bfrom\\b|[,;]|$)|" +
                        "(?<!\\bcount\\s{0,9}\\(\\s{0,9})\\*\\s*\\)",
                    RegexOption.IGNORE_CASE,
                )
        }
    }
}
