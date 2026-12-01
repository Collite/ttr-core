// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.profile

import kotlinx.serialization.json.*
import org.tatrman.ttr.semantics.modelForKind
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.yaml.BlockSpan
import org.tatrman.ttr.yaml.CanonicalYaml
import org.tatrman.ttr.yaml.CanonicalYamlException
import org.tatrman.ttr.yaml.MAX_YAML_CODE_POINTS
import org.tatrman.ttr.yaml.Relocation
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** Grammar metadata supplies body membership; the existing semantics layer supplies model membership. */
internal object ProfileVocabulary {
    private val metadata =
        Json
            .parseToJsonElement(
                requireNotNull(javaClass.getResourceAsStream("/schemas/canonical-metadata.json"))
                    .bufferedReader()
                    .use { it.readText() },
            ).jsonObject
    private val kinds =
        (metadata.getValue("nestedKinds").jsonArray + metadata.getValue("kinds").jsonArray)
            .associate { it.jsonObject.string("kind") to it.jsonObject.string("body") }
    private val bodies = metadata.getValue("bodies").jsonObject
    private val rules = metadata.getValue("rules").jsonObject

    private val conceptKinds = setOf("kind", "subkind", "variant", "event", "phase", "quality", "relation_type")
    private val ruleSeparator = Regex("[^A-Za-z0-9_]+")
    private val slots = ConcurrentHashMap<Pair<String, String>, Optional<String>>()

    /**
     * ✅D-MW-67 (c′): the kind a `link` target accepts is the one its last path step names — a keyword property
     * (`er2db_entity.entity`, `binding.fk`) or a free-form step (`target.table`, `binding.target.column`). Any other
     * step accepts every kind.
     */
    fun referentKind(path: List<String>): String? = path.lastOrNull()?.takeIf { it in kinds }

    /** Whether [record]'s grammar body declares [property] as a canonical property (✅R251-A overlay narrowing). */
    fun defines(
        record: Record,
        property: String,
    ): Boolean =
        bodies
            .getValue(bodyName(record))
            .jsonObject
            .getValue("properties")
            .jsonArray
            .any { it.jsonObject.string("key") == property }

    fun semanticsKind(record: Record): String =
        if (record.kind in conceptKinds || (record.kind == "role" && record.source.tree.conceptRoles)) {
            "concept"
        } else {
            record.kind
        }

    /**
     * S5.2b, ✅R346-A: the keywords an overlay re-kinds a definition to — the cn stereotypes only (a cn role is a
     * concept: one `def role` production, read by the file's model). Other models: `kind:` stays a property.
     */
    val cnStereotypes = setOf("kind", "subkind", "variant", "role", "event", "phase", "quality", "relation_type")

    /** The keyword an overlay `kind:` [value] re-kinds [record] to: a top-level cn record and a cn stereotype; else null. */
    fun rekind(
        record: Record,
        value: JsonElement,
    ): String? {
        val keyword = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return keyword.takeIf { record.parent == null && model(record) == "cn" && it in cnStereotypes }
    }

    fun model(record: Record): String {
        val kind = semanticsKind(record)
        val ast =
            when (kind) {
                "domain" -> "mdDomain"
                "map" -> "mdMap"
                "term", "pattern", "example" -> return "lexicon"
                // CN binding keywords are already the semantics layer's kind keys.
                else -> if (kind.startsWith("cn2")) kind else camelCase(kind)
            }
        return modelForKind(ast)
    }

    private fun camelCase(kind: String) =
        kind
            .split('_')
            .mapIndexed { index, word -> if (index == 0) word else word.replaceFirstChar { it.uppercase() } }
            .joinToString("")

    private fun symbols(value: JsonElement): List<String> =
        when (value) {
            is JsonObject -> value["symbol"]?.jsonPrimitive?.content?.let(::listOf) ?: value.values.flatMap(::symbols)
            is JsonArray -> value.flatMap(::symbols)
            else -> emptyList()
        }

    private fun reaches(
        rule: String,
        body: String,
        seen: MutableSet<String>,
    ): Boolean {
        if (rule == body) return true
        if (!seen.add(rule)) return false
        return rules[rule]
            ?.jsonPrimitive
            ?.content
            ?.split(ruleSeparator)
            ?.any { it != rule && it.firstOrNull()?.isLowerCase() == true && reaches(it, body, seen) } == true
    }

    private fun bodyName(record: Record): String = member(record)?.string("body") ?: kinds.getValue(record.kind)

    fun member(record: Record): JsonObject? =
        record.parent?.let { parent ->
            bodies
                .getValue(bodyName(parent))
                .jsonObject
                .getValue("members")
                .jsonArray
                .map { it.jsonObject }
                .singleOrNull { it.string("kind") == record.kind }
        }

    fun storageMember(record: Record): Boolean = record.parent?.let { bodyName(it) == "storageDef" } == true

    fun nestedSlot(
        parent: Record,
        child: Record,
    ): String =
        nestedSlotOrNull(parent, child) ?: throw ProfileException(
            "ys/profile-invalid",
            child.source.span(),
            "${child.kind} cannot nest unambiguously under ${parent.kind}",
        )

    fun nestedSlotOrNull(
        parent: Record,
        child: Record,
    ): String? {
        val bodyName = bodyName(parent)
        val childBody = bodyName(child)
        return slots
            .getOrPut(bodyName to childBody) {
                Optional.ofNullable(
                    run {
                        val body = bodies.getValue(bodyName).jsonObject
                        if (body.getValue("members").jsonArray.any { it.jsonObject.string("body") == childBody }) {
                            if (bodyName == "storageDef") "schemas" else "members"
                        } else {
                            body
                                .getValue("properties")
                                .jsonArray
                                .map { it.jsonObject }
                                .filter { property ->
                                    symbols(property.getValue("value")).any { reaches(it, childBody, mutableSetOf()) }
                                }.singleOrNull()
                                ?.string("key")
                        }
                    },
                )
            }.orElse(null)
    }
}

/** One emitted document: a package and a model, and with per-file grouping the dialect file as well. */
internal data class DocumentKey(
    val file: String?,
    val pkg: String,
    val model: String,
)

internal class CanonicalBuilder(
    private val plans: List<RecordPlan>,
    private val packages: Map<RecordPlan, String>,
    private val perFile: Boolean = false,
) {
    private val properties = mutableMapOf<Record, MutableMap<String, JsonElement>>()

    /** S5.2b: the keyword an overlay re-kinded a definition to; identity, qname and document stay the transform's. */
    private val rekinds = mutableMapOf<Record, String>()

    /** Review-346 F3: the re-kinded record's qname and the overlay value that re-kinded it, named in a failed load. */
    private val rekindOrigins = mutableMapOf<Record, Pair<String, ProfileSpan>>()
    private val children = mutableMapOf<Record, MutableMap<String, MutableList<Record>>>()

    private val origins = mutableMapOf<Record, MutableMap<String, ProfileSpan>>()

    /**
     * review-378 F2: the tree each dialect span was taken from, by the span instance, so relocation reads that tree's
     * positions directly — no lookup by label (one label may name several trees, MW-P5 S5.3a), no fallback. A span not
     * in it (an overlay value's origin is the overlay or profile file) is outside the dialect trees.
     */
    private val spanTrees = java.util.IdentityHashMap<ProfileSpan, ForeignTree>()

    private fun ForeignNode.located(key: Boolean = false): ProfileSpan = span(key).also { spanTrees[it] = tree }

    private val imports = mutableMapOf<DocumentKey, MutableSet<String>>()

    init {
        val identities = mutableSetOf<List<String>>()
        plans.forEach { plan ->
            plan.records.forEach { record ->
                properties[record] = linkedMapOf()
                origins[record] = linkedMapOf()
                if (record.parent == null) {
                    val identity =
                        listOf(
                            packages.getValue(plan),
                            ProfileVocabulary.model(record),
                            ProfileVocabulary.semanticsKind(record),
                            record.id,
                        )
                    if (!identities.add(
                            identity,
                        )
                    ) {
                        throw ProfileException(
                            "ys/profile-conflict",
                            record.source.span(key = true),
                            "Repeated canonical definition ${identity.joinToString(".")}",
                        )
                    }
                } else {
                    val slot = ProfileVocabulary.nestedSlot(record.parent, record)
                    val siblings =
                        children
                            .getOrPut(record.parent) { linkedMapOf() }
                            .getOrPut(slot) { mutableListOf() }
                    if (siblings.any { it.kind == record.kind && it.id == record.id }) {
                        throw ProfileException(
                            "ys/profile-conflict",
                            record.source.span(key = true),
                            "Repeated nested identity ${record.id}",
                        )
                    }
                    siblings.add(record)
                }
            }

            fun register(
                record: Record,
                root: Record,
                prefix: List<String>,
            ) {
                plan.conflicts.register(record, root, prefix)
                // Reserve identity as well as properties: replacing a nested collection would lose authored records.
                plan.conflicts.claim(record, listOf("@id"), record.source)
                children[record]?.forEach { (slot, nested) ->
                    nested.forEachIndexed { i, child ->
                        register(child, root, prefix + slot + i.toString())
                    }
                }
            }
            plan.records.filter { it.parent == null }.forEach { register(it, it, emptyList()) }
        }
    }

    fun write(
        plan: RecordPlan,
        record: Record,
        path: List<String>,
        value: JsonElement,
        source: ForeignNode,
    ) {
        if (path.size > 1 &&
            plan.nestedKinds(record).any { kind ->
                ProfileVocabulary.nestedSlotOrNull(record, Record(record.source, kind, record.id, record)) ==
                    path.first()
            }
        ) {
            children[record]?.get(path.first())?.forEach { write(plan, it, path.drop(1), value, source) }
            return
        }
        plan.conflicts.claim(record, path, source)

        fun insert(
            current: JsonObject,
            rest: List<String>,
        ): JsonObject {
            val key = rest.first()
            val next =
                if (rest.size ==
                    1
                ) {
                    value
                } else {
                    insert(current[key] as? JsonObject ?: JsonObject(emptyMap()), rest.drop(1))
                }
            return JsonObject(current + (key to next))
        }
        val updated = insert(JsonObject(properties.getValue(record)), path)
        properties.getValue(record).apply {
            clear()
            putAll(updated)
        }
        val canonicalPath = path.joinToString("/", prefix = "/") { escapePointer(it) }
        // The authored key: a diagnostic on the transformed value names it (contracts §3).
        origins.getValue(record)[canonicalPath] = source.located(key = true)
    }

    private fun group(
        plan: RecordPlan,
        record: Record,
    ): DocumentKey =
        DocumentKey(
            plan.tree.file.takeIf { perFile },
            packages.getValue(plan),
            ProfileVocabulary.model(generateSequence(record) { it.parent }.last()),
        )

    /** A resolved cross-package `link` imports the target package into the record's document. */
    fun import(
        plan: RecordPlan,
        record: Record,
        pkg: String,
    ) {
        imports.getOrPut(group(plan, record)) { sortedSetOf() } += "$pkg.*"
    }

    /**
     * S5.2b (✅D-MW-84, ✅R346-A): an overlay re-kinds the emitted definition of [record] to [keyword] (one that
     * [ProfileVocabulary.rekind] accepted). Returns the keyword it replaced; [qname] and [origin] name the overlay
     * in a canonical-validation error inside the re-kinded definition.
     */
    fun rekind(
        record: Record,
        keyword: String,
        qname: String,
        origin: ProfileSpan,
    ): String {
        val previous = rekinds[record] ?: record.kind
        if (keyword == record.kind) {
            rekinds.remove(record)
            rekindOrigins.remove(record)
        } else {
            rekinds[record] = keyword
            rekindOrigins[record] = qname to origin
        }
        return previous
    }

    /** Overlay values bypass the conflict ledger: the overlay wins. Returns the transform's value, if any. */
    fun overlay(
        record: Record,
        property: String,
        value: JsonElement,
        origin: ProfileSpan,
    ): JsonElement? {
        if (children[record]?.containsKey(property) == true) {
            throw ProfileException(
                "ys/profile-invalid",
                origin,
                "An overlay cannot replace nested records at $property",
            )
        }
        val previous = properties.getValue(record).put(property, value)
        val key = "/${escapePointer(property)}"
        // The replaced value's transform origins go with it: an error inside the overlay value names the overlay.
        origins.getValue(record).keys.removeIf { it.startsWith("$key/") }
        origins.getValue(record)[key] = origin
        return previous
    }

    /**
     * MW S3.4: the typed AST of an emitted document carries the authored dialect spans. A canonical pointer takes the
     * location written for it or for its nearest ancestor (an authored key, else its record), with the dialect
     * parser's own offsets; a header pointer takes the first record's.
     */
    private fun relocation(locations: Map<String, ProfileSpan>): Relocation {
        val cache = HashMap<String, SourceLocation?>()

        fun located(span: ProfileSpan): SourceLocation? {
            val data = spanTrees[span]?.data ?: return null
            val value = data.source(span.path)
            val key = data.source(span.path, key = true)
            return if (key.line == span.line && key.column + 1 == span.column) key else value
        }
        return object : Relocation {
            override fun source(pointer: String): SourceLocation? =
                cache.getOrPut(pointer) {
                    // A span outside the dialect trees (an overlay value's origin is the overlay or profile file) is
                    // passed over for the nearest ancestor that is in one, normally the record (review-260 F7).
                    var at = pointer
                    var found = locations[at]?.let(::located)
                    while (found == null && at.isNotEmpty()) {
                        at = at.substringBeforeLast('/', "")
                        found = locations[at]?.let(::located)
                    }
                    found ?: locations["/defs/0"]?.let(::located)
                }

            /**
             * A block written from a dialect value sits at the same relative path under its nearest written ancestor;
             * the dialect scalar there must hold exactly the block (review-260 F8). A block an overlay sets has no
             * dialect scalar: its nearest written ancestor is the overlay value, outside the dialect trees, so it keeps
             * the generated span, line starts and indent, one coordinate system (re-review RR1-5). No climb past it:
             * the record's dialect scalar at that relative path never holds the overlay's text.
             */
            override fun block(
                pointer: String,
                text: String,
            ): BlockSpan? {
                var at = pointer
                while (at.isNotEmpty() && at !in locations) at = at.substringBeforeLast('/', "")
                val span = locations[at] ?: return null
                val path = span.path + pointer.removePrefix(at)
                return spanTrees[span]?.data?.block(path, text)
            }
        }
    }

    fun documents(): List<EmittedDocument> {
        val groups = linkedMapOf<DocumentKey, MutableList<Record>>()
        plans.forEach { plan ->
            plan.records.filter { it.parent == null }.forEach { record ->
                groups
                    .getOrPut(group(plan, record)) { mutableListOf() }
                    .add(record)
            }
        }
        return groups.map { (group, records) ->
            val locations = linkedMapOf<String, ProfileSpan>()
            val authored = mutableSetOf<String>()

            fun definition(
                record: Record,
                path: String,
                nested: Boolean,
            ): JsonObject {
                val propertyKey = if (ProfileVocabulary.storageMember(record)) "fields" else "properties"
                locations[path] = record.source.located()
                origins.getValue(record).forEach { (target, origin) ->
                    locations["$path/$propertyKey$target"] = origin
                    authored += "$path/$propertyKey$target"
                }
                val props = LinkedHashMap(properties.getValue(record))
                children[record]?.forEach { (slot, items) ->
                    props[slot] =
                        JsonArray(
                            items.mapIndexed { i, child ->
                                definition(child, "$path/$propertyKey/${escapePointer(slot)}/$i", nested = true)
                            },
                        )
                }
                val member = ProfileVocabulary.member(record)
                return buildJsonObject {
                    if (!nested ||
                        (member != null && !ProfileVocabulary.storageMember(record))
                    ) {
                        put("kind", rekinds[record] ?: record.kind)
                    }
                    if (member?.get("named")?.jsonPrimitive?.boolean != false) put("id", record.id)
                    put(propertyKey, JsonObject(props))
                }
            }
            val raw =
                buildJsonObject {
                    put("ttr", GrammarRange.runningGrammar)
                    put("package", group.pkg)
                    put("imports", JsonArray(imports[group].orEmpty().map(::JsonPrimitive)))
                    put("model", group.model)
                    put(
                        "defs",
                        JsonArray(
                            records.mapIndexed {
                                i,
                                record,
                                ->
                                definition(record, "/defs/$i", nested = false)
                            },
                        ),
                    )
                }
            // JSON string escaping is narrower than YAML's printable set.
            val json =
                buildString {
                    raw.toString().codePoints().forEach { cp ->
                        if (cp == 9 ||
                            cp == 10 ||
                            cp == 13 ||
                            cp in 0x20..0x7e ||
                            cp == 0x85 ||
                            cp in 0xa0..0xd7ff ||
                            cp in 0xe000..0xfffd ||
                            cp >= 0x10000
                        ) {
                            appendCodePoint(cp)
                        } else {
                            append("\\u" + cp.toString(16).padStart(4, '0'))
                        }
                    }
                }
            if (json.codePointCount(0, json.length) > MAX_YAML_CODE_POINTS) {
                throw ProfileException(
                    "ys/profile-invalid",
                    records.first().source.span(),
                    "Canonical document ${group.pkg}/${group.model} exceeds $MAX_YAML_CODE_POINTS code points",
                )
            }
            val tree = records.first().source.tree
            val canonical =
                try {
                    CanonicalYaml.read(json, tree.label, relocation(locations))
                } catch (error: CanonicalYamlException) {
                    // Contracts §3, without parsing again: the authored value at or above the failing path; else the
                    // first one written beneath it (an object-level rule such as dependentRequired); else the record.
                    val path = error.keyPath
                    val enclosing =
                        locations.entries
                            .filter { path == it.key || path.startsWith(it.key + "/") }
                            .maxByOrNull { it.key.length }
                    val origin =
                        enclosing?.takeIf { it.key in authored }?.value
                            ?: locations.entries
                                .firstOrNull {
                                    it.key in authored &&
                                        it.key.startsWith(
                                            "$path/",
                                        )
                                }?.value
                            ?: enclosing?.value
                            ?: records.first().source.span()
                    throw ProfileException("ys/profile-invalid", origin, error.detail + rekinded(records, path))
                }
            EmittedDocument(canonical, locations, group.file)
        }
    }

    /**
     * Review-346 F3: a canonical error inside a definition an overlay re-kinded keeps its dialect location and names the
     * overlay entry that re-kinded it.
     */
    private fun rekinded(
        records: List<Record>,
        path: String,
    ): String {
        val record = Regex("^/defs/(\\d+)(/|$)").find(path)?.let { records.getOrNull(it.groupValues[1].toInt()) }
        val keyword = record?.let { rekinds[it] } ?: return ""
        val (qname, at) = rekindOrigins.getValue(record)
        return "; the overlay re-kinded $qname from ${record.kind} to $keyword at ${at.file}:${at.line}:${at.column}"
    }
}
