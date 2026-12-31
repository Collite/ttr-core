// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.RunAsRef
import org.tatrman.ttr.metadata.model.WorldDeployment
import org.tatrman.ttr.parser.model.AutoEntry
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.serialization.AutoKeys
import java.security.MessageDigest

/**
 * The program and deployment fingerprints of D-60 (the recipe's `text`/`values` come with its manifest). A
 * fingerprint is `sha256:<hex>` over a canonical rendering of the object — its typed reading plus its entries
 * as authored, without source locations, so moving a `def` in its file does not move its fingerprint and
 * changing any value does.
 */
object AutomationFingerprints {
    fun sha256(text: String): String =
        "sha256:" +
            MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

    fun program(p: AutomationProgram): String = sha256("program ${p.qname.name} {" + entries(p.properties) + "}")

    fun deployment(d: WorldDeployment): String =
        sha256(
            listOf(
                "deployment ${d.qname.name}",
                "program=${d.program}",
                // D-142 took `process:` and `trigger:`; their wire lines stay, always null, so the fingerprint of a
                // deployment that never had them does not move (D-60). One that has them is refused (CUT-002/003).
                "process=null",
                "target=${d.target}",
                "run_as=${runAsWire(d.runAs)}",
                "trigger=null",
                "dry_run=${d.dryRun}",
                "enabled=${d.enabled}",
                "debug=${d.debug}",
                "ungoverned=${d.ungoverned}",
                "granularity=${d.granularity}",
                "allow_restricted_view=${d.allowRestrictedView}",
                "approval_override=${d.approvalOverride}",
                "read_ceiling=${d.readCeiling}",
                "obo_only=${d.oboOnly}",
                "{" + entries(d.properties) + "}",
            ).joinToString("\n"),
        )

    /**
     * An operation's: every property it is written with, and the content of what it names in [model]: the columns of its
     * schemas, its query with what that reads ([ModelReads]), and the operation under `status:` with what that one
     * names. An LLM call has a fingerprint of its own; a connection, a client and an agent are the estate's. The order
     * of the properties does not count, the order inside one (the codes of `returns:`) does. `description:` and
     * `label:` are covered nowhere. A name that leads to nothing, or to two, is an error.
     */
    fun operation(
        o: AutomationOperation,
        model: Model,
    ): String = sha256(operation(o, model, emptyList()))

    private fun operation(
        o: AutomationOperation,
        model: Model,
        askedBy: List<AutomationOperation>,
    ): String {
        val what = named(o)
        require(askedBy.none { it.qname == o.qname }) { "$what asks itself for its status" }
        val schemas =
            listOf("request" to o.request, "response" to o.response, "body" to o.http?.body).mapNotNull { (key, name) ->
                name?.let { "$key ${schema(it, what, o.qname.`package`, model)}" }
            }
        val query = query(o, model)?.let { content(it, model) }
        val status = status(o, model)?.let { "status ${operation(it, model, askedBy + o)}" }
        return (listOf(properties(o)) + schemas + listOfNotNull(query, status)).joinToString("\n")
    }

    /** The columns in their order: a row of the schema is written in it. */
    private fun schema(
        name: String,
        what: String,
        near: String,
        model: Model,
    ): String {
        val s =
            one(model.rowSchemas.values, name, what, "schema", near) {
                QualifiedName(name = it.name, `package` = it.pkg)
            }
        val columns =
            s.columns.joinToString(", ") { c ->
                val digits = listOf(c.length, c.precision).joinToString(",") { it?.toString() ?: "" }
                "${c.name}: ${c.type}${if (digits == ",") "" else "($digits)"}${if (c.optional) " optional" else ""}"
            }
        return "schema ${s.name} { $columns }"
    }

    /** The saved queries that whoever calls [o] runs: its own, and that of the operation it asks for its status. */
    fun queries(
        o: AutomationOperation,
        model: Model,
    ): List<Query> {
        val seen = mutableSetOf<QualifiedName>()
        return generateSequence(o) { status(it, model) }
            .takeWhile { seen.add(it.qname) }
            .mapNotNull { query(it, model) }
            .toList()
    }

    private fun query(
        o: AutomationOperation,
        model: Model,
    ): Query? = o.query?.let { name -> one(model.queries.values, name, named(o), "query", near = null) { it.qname } }

    private fun status(
        o: AutomationOperation,
        model: Model,
    ): AutomationOperation? =
        o.async?.status?.let { name ->
            val all =
                model.schemas.values
                    .filterIsInstance<AutomationSchema>()
                    .flatMap { it.operations }
            one(all, name, named(o), "operation", o.qname.`package`) { it.qname }
        }

    private fun named(o: AutomationOperation) = "operation '${o.qname.name}'"

    /** Whoever runs [q] reads its text over the entities. */
    private fun content(
        q: Query,
        model: Model,
    ): String = listOf(ModelReads.content(q), ModelReads(model).of(q, overEntities = true)).joinToString("\n")

    /** The one of [all] that is written [name]: with its package, else in the package [near], else the only one of the name. */
    private fun <T> one(
        all: Collection<T>,
        name: String,
        what: String,
        kind: String,
        near: String?,
        qname: (T) -> QualifiedName,
    ): T {
        val full = all.filter { o -> qname(o).let { name == it.dotted() || name == "${it.`package`}.${it.name}" } }
        val simple = all.filter { qname(it).name == name }
        val found =
            full
                .ifEmpty { simple.filter { near != null && qname(it).`package` == near } }
                .ifEmpty { simple }
        require(found.isNotEmpty()) { "$what names no $kind '$name'" }
        require(found.size == 1) { "$what names the $kind '$name', and the model has ${found.size} of that name" }
        return found.single()
    }

    /**
     * An LLM call's: every property it is written with, and every item of every list its `returns:` names — a changed
     * description of one item is a changed call. [automation] is the tier that holds the lists; a list that is not in
     * it is an error, for a fingerprint that leaves it out would not move when it appears.
     */
    fun llmCall(
        c: AutomationLlmCall,
        automation: AutomationSchema,
    ): String {
        val named =
            c.returns
                ?.fields
                ?.values
                .orEmpty()
                .mapNotNull {
                    when (it) {
                        is LlmFieldClass.ClosedList -> "closed_list" to it.name
                        is LlmFieldClass.TemplateList -> "template_list" to it.name
                        LlmFieldClass.FreeText -> null
                    }
                }.distinct()
                .sortedWith(compareBy({ it.first }, { it.second }))
        val lists =
            named.map { (kind, name) ->
                val candidates = automation.objects.values.filter { it.kind == kind && it.qname.name == name }
                val list =
                    candidates.firstOrNull { it.qname.`package` == c.qname.`package` } ?: candidates.firstOrNull()
                requireNotNull(list) { "llm_call '${c.qname.name}' names no $kind '$name'" }
            }
        return sha256((listOf<AutomationObject>(c) + lists).joinToString("\n") { properties(it) })
    }

    /** A closed or a template list's: every item, with its description and its parameters. */
    fun list(l: AutomationObject): String = sha256(properties(l))

    private fun properties(o: AutomationObject): String =
        "${o.kind} ${o.qname.name} {" +
            entries(
                o.properties
                    .toMap()
                    .toList()
                    .sortedBy { it.first },
            ) + "}"

    fun runAsWire(r: RunAsRef): String =
        when (r) {
            RunAsRef.Caller -> "caller"
            RunAsRef.Author -> "author"
            is RunAsRef.Identity -> "identity.${r.name}"
        }

    private fun entries(e: List<Pair<String, AutoValue>>): String =
        e.joinToString("; ") { (k, v) -> "$k: ${render(v)}" }

    /** One automation value as text — the authored form, minus whitespace, comments and locations. */
    fun render(v: AutoValue): String =
        when (v) {
            is AutoValue.Str -> JsonPrimitive(v.raw).toString()
            is AutoValue.Num -> v.text
            is AutoValue.Bool -> v.raw.toString()
            is AutoValue.Null -> "null"
            is AutoValue.Id -> v.parts.joinToString(".")
            is AutoValue.Duration -> "${number(v.amount)} ${v.unit}"
            is AutoValue.Tagged -> "${v.tag} ${JsonPrimitive(v.value)}"
            is AutoValue.Call -> "${v.name} " + fields(v.entries)
            is AutoValue.Star -> "*"
            is AutoValue.Obj -> fields(v.entries)
            is AutoValue.ListV -> "[" + v.items.joinToString(", ") { render(it) } + "]"
        }

    private fun fields(e: List<AutoEntry>): String =
        "{" + e.joinToString(", ") { "${AutoKeys.render(it.key)}: ${render(it.value)}" } + "}"

    private fun number(d: Double): String =
        if (d % 1.0 == 0.0 &&
            d in -1e15..1e15
        ) {
            d.toLong().toString()
        } else {
            d.toString()
        }
}
