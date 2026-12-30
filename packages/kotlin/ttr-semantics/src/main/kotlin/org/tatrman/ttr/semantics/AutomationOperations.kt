// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.semantics

import org.tatrman.ttr.parser.model.AutoBody
import org.tatrman.ttr.parser.model.AutoEntry
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.AutomationDef
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.parser.model.WorldAutoMember
import org.tatrman.ttr.semantics.AutomationValidator.render

/**
 * Grammar 0.23 — the property contract of `def operation`, `def llm_call`, `def closed_list`, `def template_list` and
 * a world's `def client`: what each kind and mode needs, what it takes, the closed values and the references. Part of
 * [AutomationValidator]; the TS twin is `automation-operations.ts`, message for message.
 */
internal class AutomationOperations(
    private val ix: AutomationValidator.Index,
    private val ctx: AutomationValidator.Ctx,
) {
    fun operation(
        def: AutomationDef,
        what: String,
    ) {
        val body = def.body
        val kind = closed(what, body, "kind", KINDS.keys, def.source)
        for (key in listOf("request", "response")) {
            val named = body[key]
            when {
                named != null -> schema(what, key, named)
                // Without `response` an agent answers its words.
                key != "response" || kind != "golem" -> ctx.missing(what, key, def.source)
            }
        }
        body["timeout"]?.let { ctx.positiveDuration(what, "timeout", it) }
        body["retry"]?.let { retry(what, it) }
        val write = body["write"]
        write?.let { ctx.bool(what, "write", it) }
        if (kind == null) return
        val takes = KINDS.getValue(kind)
        for (e in body.entries) {
            if (e.key in OPERATION_KEYS && e.key !in COMMON && e.key !in takes) {
                ctx.report(MISPLACED, "$what: a `$kind` operation takes no `${e.key}:`", e.source)
            }
        }
        when (kind) {
            "query" ->
                reference(what, body, "query", def.source) { name ->
                    if (name.substringAfterLast('.') in ix.queries) null else "query"
                }
            "llm" -> {
                reference(what, body, "llm_call", def.source) { name ->
                    if (ix.has("llm_call", name.removePrefix("llm_call."))) null else "llm_call"
                }
                parameters(what, body)
            }
            "golem" -> golem(def, what)
            "procedure" -> procedure(def, what)
            "http" -> http(def, what)
        }
        if (kind in WRITERS) {
            if (write == null) ctx.missing(what, "write", def.source)
            outcome(def, what, kind)
            named(what, kind, "idempotency", body, "request", "none")
            named(what, kind, "code", body, "response", "return")
        } else if ((write as? AutoValue.Bool)?.raw == true) {
            ctx.report(INVALID, "$what: a `$kind` operation is a read, `write:` cannot be true", write.source)
        }
    }

    /** The columns of the operation's [schema]; null when it names none, which is reported already. */
    private fun columns(
        body: AutoBody,
        schema: String,
    ): Set<String>? = (body[schema] as? AutoValue.Id)?.let { ix.schemas[AutomationValidator.schemaName(it)] }

    /**
     * `<key>: <name>` names a column of the operation's [schema], or is [word]. Of an `http` operation a name in quotes
     * is a header, which no schema knows.
     */
    private fun named(
        what: String,
        kind: String,
        key: String,
        body: AutoBody,
        schema: String,
        word: String? = null,
    ) {
        val columns = columns(body, schema)
        val v = body[key] ?: return
        val name = (v as? AutoValue.Id)?.ref?.path ?: (v as? AutoValue.Str)?.raw?.takeIf { it.isNotBlank() }
        if (name == null || columns == null || name == word || name in columns) return
        if (kind == "http" && v is AutoValue.Str && schema == "request") return
        ctx.report(UNKNOWN, "$what: `$key:` names '$name', which is no column of its $schema schema", v.source)
    }

    /** Every parameter of the LLM call is a column of the operation's request. */
    private fun parameters(
        what: String,
        body: AutoBody,
    ) {
        val asked = columns(body, "request")
        val v = body["llm_call"] as? AutoValue.Id ?: return
        val call = ix.autos["llm_call"]?.get(v.ref.path.removePrefix("llm_call.")) ?: return
        val params = call.body["params"] as? AutoValue.Obj ?: return
        if (asked == null) return
        for (p in params.entries.filter { it.key !in asked }) {
            ctx.report(
                UNKNOWN,
                "$what: llm_call '${call.name}' takes '${p.key}', which is no column of its request schema",
                v.source,
            )
        }
    }

    /** Which agent is asked, and what; each `{slot}` of the question is a column of the request. */
    private fun golem(
        def: AutomationDef,
        what: String,
    ) {
        for (key in listOf("agent", "question")) {
            val v = def.body[key]
            if (v == null) {
                val message = "$what: without `$key:` the service refuses a workflow that calls it"
                ctx.report("ttr/automation-golem-incomplete", message, def.source, "warning")
            } else if (!isText(v)) {
                ctx.shape(what, key, "a text", v)
            }
        }
        val question = def.body["question"] as? AutoValue.Str ?: return
        val asked = columns(def.body, "request") ?: return
        for (slot in slots(question).filter { it !in asked }) {
            ctx.report(
                UNKNOWN,
                "$what: the question has a slot '{$slot}', which is no column of its request schema",
                question.source,
            )
        }
    }

    /** The names a text has in braces, each once. */
    private fun slots(text: AutoValue.Str): List<String> =
        PLACEHOLDER
            .findAll(text.raw)
            .map { it.groupValues[1] }
            .distinct()
            .toList()

    private fun procedure(
        def: AutomationDef,
        what: String,
    ) {
        val body = def.body
        name(what, body, "connection", "a connection name", def.source)
        when (val v = body["procedure"]) {
            null -> ctx.missing(what, "procedure", def.source)
            is AutoValue.Str ->
                if (!QUALIFIED.matches(v.raw)) ctx.shape(what, "procedure", "a name of two parts, `<schema>.<name>`", v)
            else -> ctx.shape(what, "procedure", "a name of two parts in quotes, `\"<schema>.<name>\"`", v)
        }
        body["on_error"]?.let { ctx.enumId(what, "on_error", it, ON_ERROR) }
        body["code"]?.let { word(what, "code", "`return` or the name of an output parameter", it) }
        if (body["returns"] != null && body["code"] == null) ctx.missing(what, "code", def.source)
    }

    private fun http(
        def: AutomationDef,
        what: String,
    ) {
        val body = def.body
        closed(what, body, "method", METHODS, def.source)
        when (val v = body["url"]) {
            null -> ctx.missing(what, "url", def.source)
            else -> if (!isText(v)) ctx.shape(what, "url", "a text", v)
        }
        when (val v = body["headers"]) {
            null -> {}
            is AutoValue.Obj -> {
                once(what, "headers", v.entries)
                for (e in v.entries) {
                    if (e.value !is AutoValue.Str) ctx.shape(what, "headers.${e.key}", "a text", e.value)
                }
            }
            else -> ctx.shape(what, "headers", "an object of texts", v)
        }
        body["body"]?.let { schema(what, "body", it) }
        body["credential"]?.let { if (it !is AutoValue.Id) ctx.shape(what, "credential", "a connection name", it) }
    }

    /** What a write answers: the idempotency key, the codes and, for `mode: async`, how the outcome comes. */
    private fun outcome(
        def: AutomationDef,
        what: String,
        kind: String,
    ) {
        val body = def.body
        body["idempotency"]?.let { word(what, "idempotency", "`none` or the parameter that takes the key", it) }
        val final = returns(what, body, kind)
        if (body["returns"] == null && (body["write"] as? AutoValue.Bool)?.raw == true) {
            ctx.missing(what, "returns", def.source)
        }
        val mode = if (body["mode"] == null) "sync" else closed(what, body, "mode", CALL_MODES, def.source)
        if (mode == "sync") belongs(what, body, ASYNC - "mode", "mode: async")
        if (mode != "async") return
        when (val v = body["accepted"]) {
            null -> ctx.missing(what, "accepted", def.source)
            is AutoValue.ListV -> {
                if (v.items.isEmpty()) ctx.shape(what, "accepted", "a list of codes", v)
                for (item in v.items) {
                    val code = codeOf(item)
                    if (code == null) {
                        ctx.shape(what, "accepted", "a list of codes", item)
                    } else if (code in final) {
                        ctx.report(INVALID, "$what: '$code' is in `accepted:` and in `returns:`", item.source)
                    }
                }
            }
            else -> ctx.shape(what, "accepted", "a list of codes", v)
        }
        name(what, body, "reference", "a field of the first answer", def.source)
        named(what, kind, "reference", body, "response")
        val timeout = body["completion_timeout"]
        if (timeout == null) {
            ctx.missing(what, "completion_timeout", def.source)
        } else {
            ctx.positiveDuration(what, "completion_timeout", timeout)
        }
        when (closed(what, body, "completion", COMPLETIONS, def.source)) {
            "callback" -> {
                belongs(what, body, POLL, "completion: poll")
                name(what, body, "completion_token", "the parameter that takes the address to report to", def.source)
                named(what, kind, "completion_token", body, "request")
                if (body["completion_client"] != null) {
                    reference(what, body, "completion_client", def.source) { name ->
                        if (name.removePrefix("client.") in ix.clients) null else "client"
                    }
                }
            }
            "poll" -> {
                belongs(what, body, CALLBACK, "completion: callback")
                status(what, body, def.source)
                val every = body["poll_every"]
                if (every == null) {
                    ctx.missing(what, "poll_every", def.source)
                } else {
                    ctx.positiveDuration(what, "poll_every", every)
                }
            }
        }
    }

    /** `status:` names a read that answers at once. */
    private fun status(
        what: String,
        body: AutoBody,
        at: SourceLocation,
    ) {
        reference(what, body, "status", at) { name ->
            val target = ix.autos["operation"]?.get(name.removePrefix("operation."))
            if (target != null) {
                val writes = (target.body["write"] as? AutoValue.Bool)?.raw == true
                val async = (target.body["mode"] as? AutoValue.Id)?.ref?.path == "async"
                if (writes || async) {
                    ctx.report(
                        INVALID,
                        "$what: status '${target.name}' is no synchronous read",
                        body.getValue("status").source,
                    )
                }
            }
            if (target == null) "operation" else null
        }
    }

    /** `returns: { 0: done, 1: refused "why" }`; the codes it maps. */
    private fun returns(
        what: String,
        body: AutoBody,
        kind: String,
    ): Set<String> {
        val v = body["returns"] ?: return emptySet()
        if (v !is AutoValue.Obj || v.entries.isEmpty()) {
            ctx.shape(what, "returns", RETURNS_SHAPE, v)
            return emptySet()
        }
        once(what, "returns", v.entries)
        for (e in v.entries) {
            val value = e.value
            val ok =
                (value is AutoValue.Id && value.ref.path == "done") ||
                    (value is AutoValue.Tagged && value.tag == "refused" && value.value.isNotBlank())
            if (!ok) ctx.shape(what, "returns.${e.key}", "`done` or `refused \"<reason>\"`", value)
            if (kind == "http" && !STATUS.matches(e.key)) {
                ctx.report(INVALID, "$what: returns.${e.key} is no HTTP status", e.source)
            }
        }
        return v.entries.map { it.key }.toSet()
    }

    fun llmCall(
        def: AutomationDef,
        what: String,
    ) {
        val body = def.body
        for (key in listOf("model", "prompt")) {
            when (val v = body[key]) {
                null -> ctx.missing(what, key, def.source)
                else -> if (!isText(v)) ctx.shape(what, key, "a text", v)
            }
        }
        body["params"]?.let { params(what, it, VALUE_TYPES) }
        placeholders(what, body)
        val returns = body["returns"]
        val fields =
            when {
                returns is AutoValue.Obj -> returns.entries
                returns is AutoValue.Call && returns.name == "rows" -> returns.entries
                else -> null
            }
        if (returns == null) {
            ctx.missing(what, "returns", def.source)
        } else if (fields.isNullOrEmpty()) {
            ctx.shape(what, "returns", "`{ <field>: <class> }` or `rows { <field>: <class> }`", returns)
        } else {
            once(what, "returns", fields)
            for (f in fields) returnField(what, f)
        }
        body["timeout"]?.let { ctx.positiveDuration(what, "timeout", it) }
        body["retry"]?.let { retry(what, it) }
    }

    /** Every `{name}` of the prompt is one of `params:`. */
    private fun placeholders(
        what: String,
        body: AutoBody,
    ) {
        val prompt = body["prompt"] as? AutoValue.Str ?: return
        val params = body["params"]
        if (params != null && params !is AutoValue.Obj) return
        val known = params?.entries.orEmpty().map { it.key }
        for (name in slots(prompt).filter { it !in known }) {
            ctx.report(UNKNOWN, "$what: the prompt reads '{$name}', which is no parameter", prompt.source)
        }
    }

    private fun returnField(
        what: String,
        f: AutoEntry,
    ) {
        val key = "returns.${f.key}"
        val v = f.value as? AutoValue.Id
        val list = v?.parts?.firstOrNull()
        when {
            v?.ref?.path == "free_text" -> {}
            v != null && v.parts.size == 2 && (list == "closed_list" || list == "template_list") ->
                if (!ix.has(list, v.parts[1])) ctx.unknownRef(what, key, list, v.parts[1], v.source)
            else ->
                ctx.shape(what, key, "`closed_list.<name>`, `template_list.<name>` or `free_text`", f.value)
        }
    }

    /** A closed or a template list: every item written out, each an identifier with a description. */
    fun list(
        def: AutomationDef,
        what: String,
    ) {
        val items = def.body["items"]
        if (items == null) {
            ctx.missing(what, "items", def.source)
            return
        }
        if (items !is AutoValue.Obj || items.entries.isEmpty()) {
            ctx.shape(what, "items", "`{ <item>: { description: \"…\" } }` with at least one item", items)
            return
        }
        once(what, "items", items.entries)
        for (item in items.entries) {
            if (item.key == "unknown") {
                ctx.report(INVALID, "$what: `unknown` is always a member and never written", item.source)
            } else if (!IDENTIFIER.matches(item.key)) {
                ctx.report(INVALID, "$what: `items.${item.key}:` must be named by an identifier", item.source)
            }
            val value = item.value
            if (value !is AutoValue.Obj) {
                ctx.shape(what, "items.${item.key}", "`{ description: \"…\" }`", value)
                continue
            }
            val at = "$what item '${item.key}'"
            once(at, null, value.entries)
            when (val d = value["description"]) {
                null -> ctx.missing(at, "description", item.source)
                else -> if (!isText(d)) ctx.shape(at, "description", "a text", d)
            }
            for (e in value.entries) {
                when {
                    e.key == "description" -> {}
                    e.key != "params" -> ctx.unknownKey(at, e.key, e.source)
                    def.kind == "template_list" -> params(at, e.value, AutomationValidator.TEMPLATE_PARAMETER_TYPES)
                    else -> ctx.report(MISPLACED, "$at: an item of a closed list takes no `params:`", e.source)
                }
            }
        }
    }

    fun client(m: WorldAutoMember) {
        val what = "client '${m.name}'"
        val body = m.body
        when (val v = body["keycloak_client"]) {
            null -> ctx.missing(what, "keycloak_client", m.source)
            else -> if (!isText(v)) ctx.shape(what, "keycloak_client", "a text", v)
        }
        when (closed(what, body, "delivery", DELIVERIES, m.source)) {
            "poll" -> belongs(what, body, CLIENT_CALLBACK, "delivery: callback")
            "callback" -> clientCallback(what, body, m.source)
        }
        body["may_impersonate"]?.let { ctx.bool(what, "may_impersonate", it) }
        when (val v = body["user_roles"]) {
            null -> {}
            is AutoValue.ListV ->
                if (v.items.isEmpty()) {
                    ctx.shape(what, "user_roles", "a list of roles", v)
                } else {
                    v.items.forEach { ctx.roleRef(what, "user_roles", it) }
                }
            else -> ctx.shape(what, "user_roles", "a list of roles", v)
        }
        if ((body["may_impersonate"] as? AutoValue.Bool)?.raw == true && body["user_roles"] == null) {
            val message = "$what: `may_impersonate: true` without `user_roles:` admits no user"
            ctx.report("ttr/automation-no-user-admitted", message, m.source, "warning")
        }
    }

    private fun clientCallback(
        what: String,
        body: AutoBody,
        at: SourceLocation,
    ) {
        when (closed(what, body, "callback_format", FORMATS, at)) {
            "webhook" -> belongs(what, body, MESSAGE, "callback_format: camunda7_message")
            "camunda7_message" -> {
                when (val v = body["callback_message"]) {
                    null -> ctx.missing(what, "callback_message", at)
                    else -> if (!isText(v)) ctx.shape(what, "callback_message", "a text", v)
                }
                closed(what, body, "correlate_by", CORRELATIONS, at)
            }
        }
        when (val v = body["callback_addresses"]) {
            null -> ctx.missing(what, "callback_addresses", at)
            is AutoValue.ListV -> {
                if (v.items.isEmpty()) ctx.shape(what, "callback_addresses", ADDRESSES_SHAPE, v)
                for (item in v.items) {
                    if (item !is AutoValue.Str || !ADDRESS.matches(item.raw)) {
                        ctx.shape(what, "callback_addresses", ADDRESSES_SHAPE, item)
                    }
                }
            }
            else -> ctx.shape(what, "callback_addresses", ADDRESSES_SHAPE, v)
        }
        body["callback_credential"]?.let {
            if (it !is AutoValue.Id) ctx.shape(what, "callback_credential", "a connection name", it)
        }
    }

    // ----- shared -----

    /** A required value of a closed set; null when it is absent or outside (reported). */
    private fun closed(
        what: String,
        body: AutoBody,
        key: String,
        allowed: Set<String>,
        at: SourceLocation,
    ): String? {
        val v = body[key]
        if (v == null) {
            ctx.missing(what, key, at)
            return null
        }
        ctx.enumId(what, key, v, allowed)
        return (v as? AutoValue.Id)?.ref?.path?.takeIf { it in allowed }
    }

    /** A required reference: [unresolved] answers what kind the name is none of, or null when it resolves. */
    private fun reference(
        what: String,
        body: AutoBody,
        key: String,
        at: SourceLocation,
        unresolved: (String) -> String?,
    ) {
        when (val v = body[key]) {
            null -> ctx.missing(what, key, at)
            is AutoValue.Id -> unresolved(v.ref.path)?.let { ctx.unknownRef(what, key, it, v.ref.path, v.source) }
            else -> ctx.shape(what, key, "a name", v)
        }
    }

    private fun schema(
        what: String,
        key: String,
        v: AutoValue,
    ) = if (v is AutoValue.Id) ctx.schemaRef(what, key, v) else ctx.shape(what, key, "a `def schema` name", v)

    /** A required name, bare or in quotes. */
    private fun name(
        what: String,
        body: AutoBody,
        key: String,
        expected: String,
        at: SourceLocation,
    ) = body[key]?.let { word(what, key, expected, it) } ?: ctx.missing(what, key, at)

    private fun word(
        what: String,
        key: String,
        expected: String,
        v: AutoValue,
    ) {
        if (v !is AutoValue.Id && !isText(v)) ctx.shape(what, key, expected, v)
    }

    private fun retry(
        what: String,
        v: AutoValue,
    ) {
        if ((v as? AutoValue.Id)?.ref?.path != "none" && !ctx.isPositiveInt(v)) {
            ctx.shape(what, "retry", "`none` or a number of sends", v)
        }
    }

    private fun params(
        what: String,
        v: AutoValue,
        types: Set<String>,
    ) {
        if (v !is AutoValue.Obj) {
            ctx.shape(what, "params", "`{ <name>: <type> }`", v)
            return
        }
        once(what, "params", v.entries)
        for (e in v.entries) ctx.enumId(what, "params.${e.key}", e.value, types)
    }

    private fun belongs(
        what: String,
        body: AutoBody,
        keys: Set<String>,
        owner: String,
    ) {
        for (e in body.entries) {
            if (e.key in keys) ctx.report(MISPLACED, "$what: `${e.key}:` belongs to `$owner`", e.source)
        }
    }

    /** One error per key of a map that is written again: the last would win silently. */
    fun once(
        what: String,
        path: String?,
        entries: List<AutoEntry>,
    ) {
        val seen = mutableSetOf<String>()
        for (e in entries) {
            if (!seen.add(e.key)) {
                val key = if (path == null) e.key else "$path.${e.key}"
                ctx.report("ttr/automation-duplicate-property", "$what: `$key:` is written twice", e.source)
            }
        }
    }

    private fun isText(v: AutoValue): Boolean = v is AutoValue.Str && v.raw.isNotBlank()

    private fun codeOf(v: AutoValue): String? =
        when (v) {
            is AutoValue.Num -> render(v)
            is AutoValue.Str -> v.raw
            else -> null
        }

    private fun AutoBody.getValue(key: String): AutoValue = requireNotNull(this[key])

    companion object {
        private const val INVALID = "ttr/automation-invalid-value"
        private const val MISPLACED = "ttr/automation-misplaced-property"
        private const val UNKNOWN = "ttr/automation-unknown-column"
        private const val RETURNS_SHAPE = "`{ <code>: done, <code>: refused \"<reason>\" }`"
        private const val ADDRESSES_SHAPE = "a list of http(s) addresses without a user, a query or a fragment"

        private val POLL = setOf("status", "poll_every")
        private val CALLBACK = setOf("completion_token", "completion_client")
        private val ASYNC =
            setOf("mode", "accepted", "reference", "completion", "completion_timeout") + POLL + CALLBACK
        private val COMMON = setOf("kind", "write", "request", "response", "timeout", "retry")

        /** What each kind takes beside [COMMON]. */
        private val KINDS =
            mapOf(
                "procedure" to setOf("connection", "procedure", "idempotency", "returns", "on_error", "code") + ASYNC,
                "query" to setOf("query"),
                "golem" to setOf("agent", "question"),
                "llm" to setOf("llm_call"),
                "http" to
                    setOf("method", "url", "headers", "body", "credential", "idempotency", "returns") + ASYNC,
            )
        val OPERATION_KEYS: Set<String> = COMMON + KINDS.values.flatten()
        val LLM_CALL_KEYS: Set<String> = setOf("model", "prompt", "params", "returns", "timeout", "retry")

        private val MESSAGE = setOf("callback_message", "correlate_by")
        private val CLIENT_CALLBACK = setOf("callback_format", "callback_addresses", "callback_credential") + MESSAGE
        val CLIENT_KEYS: Set<String> =
            setOf("keycloak_client", "delivery", "may_impersonate", "user_roles") + CLIENT_CALLBACK

        private val WRITERS = setOf("procedure", "http")
        private val ON_ERROR = setOf("not_confirmed", "refused")
        private val CALL_MODES = setOf("sync", "async")
        private val COMPLETIONS = setOf("callback", "poll")
        private val METHODS = setOf("get", "post", "put", "patch", "delete")
        private val DELIVERIES = setOf("poll", "callback")
        private val FORMATS = setOf("webhook", "camunda7_message")
        private val CORRELATIONS = setOf("process_instance", "business_key")
        private val VALUE_TYPES = setOf("text", "int", "decimal", "date", "timestamp", "bool")
        private val QUALIFIED = Regex("[^\\s.]+\\.[^\\s.]+")
        private val STATUS = Regex("[1-5][0-9][0-9]")
        private val IDENTIFIER = Regex("[\\p{L}_][\\p{L}\\p{N}_]*")
        private val PLACEHOLDER = Regex("\\{([\\p{L}_][\\p{L}\\p{N}_]*)\\}")
        private val ADDRESS = Regex("https?://[^\\s/?#@]+(/[^\\s?#]*)?")
    }
}
