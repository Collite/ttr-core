// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.semantics

import org.tatrman.ttr.parser.loader.AutomationStdlib
import org.tatrman.ttr.parser.loader.ParseResult
import org.tatrman.ttr.parser.model.AttributeDef
import org.tatrman.ttr.parser.model.AutoBody
import org.tatrman.ttr.parser.model.AutoEntry
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.AutomationDef
import org.tatrman.ttr.parser.model.EntityDef
import org.tatrman.ttr.parser.model.PropertyValue
import org.tatrman.ttr.parser.model.QueryDef
import org.tatrman.ttr.parser.model.RoleDef
import org.tatrman.ttr.parser.model.SchemaDef
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.parser.model.TargetReferenceValue
import org.tatrman.ttr.parser.model.WorldAutoMember
import org.tatrman.ttr.parser.model.WorldDef

/**
 * One finding of the automation validator. [severity] is `error`, `warning` or `info`; [code] is
 * one of the `ttr/automation-*` / `ttr/states-*` ids (a cross-target contract — the TS twin
 * `validateAutomationProject` emits the same codes on the same documents).
 */
data class AutomationDiagnostic(
    val code: String,
    val message: String,
    val severity: String,
    val source: SourceLocation,
)

/**
 * Grammar 0.16 — the automation model's semantic contract (AU-core-P0 S0.2 T3; AU ttr-core
 * contracts §2–§3): the per-kind property contract of the one permissive grammar body (required
 * and known properties, enum values, durations), the references between the automation objects
 * (operations → schemas, queries, lists; approvals → roles; grants and deployments → identities, executors),
 * the action columns' attribute types, and the attribute lifecycle (`states:` / `transitions:` and the
 * actions' transitions against them, D-67/D-85).
 *
 * Grammar 0.23: operations, LLM calls, their lists and clients are checked by [AutomationOperations]; a deployment
 * runs a workflow and a grant names a workflow or a recipe. `def service`, `def program` and what named a program are
 * refused the same way as the constructs below.
 *
 * Grammar 0.22 (D-142): the orchestration constructs the process engine took over — `def process`,
 * `trigger:`, `target: native`, the connectors, `deliver:`, `schedule:`, `ask_due:`, `port: event`,
 * `event:`, the native sinks `deliver · task · start · emit`, `on_due:`, a role's `delivery:` — still
 * parse for one release and are refused here, one [RemovedConstructs.CODE] error each, naming its
 * `CUT-nnn` and what models it now.
 *
 * A standalone, project-scoped entry point (the [WorldValidator] precedent — NOT part of
 * [Validator], excluded from the conformance dump): references cross files, so it takes every
 * parsed document of a project. The automation stdlib ([AutomationStdlib]) joins the project
 * implicitly when it [needs it][AutomationStdlib.isNeededBy]. Name matching is by object name
 * within the project (`role.ops` → the role `ops`), the way the recipe compiler reads them.
 */
object AutomationValidator {
    private val PARAMETER_TYPES = ParameterType.entries.map { it.word }.toSet()

    // Keep aligned with EngineAttributes.UNITS and the TypeScript duration() validator.
    private val DURATION_UNITS = setOf("seconds", "minutes", "hours", "days", "working_days", "weeks", "months")
    private val COLUMN_TYPES = setOf("text", "int", "decimal", "date", "timestamp", "bool", "rows", "role", "action")
    private val NATIVE_SINKS = setOf("transition", "writer", "obligation")
    private val APPROVAL_KINDS =
        setOf("recipe", "values", "deployment", "workflow", "rule_set", "context", "llm_call", "personal")
    private val RUN_AS = setOf("on_behalf_of", "caller", "author")
    private const val RUN_AS_SHAPE = "`identity.<n>`, `on_behalf_of`, `caller` or `author`"
    private val GRANULARITIES = setOf("recipe", "parts", "islands")

    /** What a deployment says of the writes of its workflow alone. */
    private val WRITES_ONLY = setOf("user", "dry_run")
    private val DEPLOYMENT_FLAGS =
        setOf("dry_run", "enabled", "ungoverned", "allow_restricted_view", "approval_override", "obo_only")

    private const val WHO_SHAPE = "`role.<r>`, `identity.<i>`, `user.<u>`, `user \"<u>\"`, `*` or \"*\""

    /** The typed body properties each kind takes (description and tags are universal). */
    private val TYPED =
        mapOf(
            "parameter" to setOf("type", "label"),
            "action" to setOf("columns", "transition", "set", "label"),
            "approval" to setOf("label"),
            "operation" to setOf("label"),
            "llm_call" to setOf("label"),
            "closed_list" to setOf("label"),
            "template_list" to setOf("label"),
            "client" to emptySet(),
            "identity" to emptySet(),
            "grant" to emptySet(),
            "deployment" to setOf("target"),
        )

    /** What a parameter of a template can be: a plain value, never free text and no item of a closed list. */
    val TEMPLATE_PARAMETER_TYPES: Set<String> = setOf("int", "decimal", "date", "timestamp", "bool")

    /** Known free-form keys per kind (the typed alternatives are always allowed). */
    private val KNOWN =
        mapOf(
            "parameter" to setOf("value"),
            "action" to setOf("sinks", "approval", "by", "deliverable", "due", "dry_run"),
            "approval" to setOf("by", "quorum"),
            "operation" to AutomationOperations.OPERATION_KEYS,
            "llm_call" to AutomationOperations.LLM_CALL_KEYS,
            "closed_list" to setOf("items"),
            "template_list" to setOf("items"),
            "role" to setOf("resolve", "members"),
            "identity" to setOf("principal", "credential"),
            "grant" to setOf("who", "workflow", "recipe", "as"),
            "deployment" to
                setOf("workflow", "recipe", "run_as", "user", "deadline", "review", "granularity", "read_ceiling") +
                DEPLOYMENT_FLAGS,
            "client" to AutomationOperations.CLIENT_KEYS,
        )

    /**
     * Validate every automation object of a project.
     *
     * @param results       every parsed document of the project
     * @param includeStdlib add the automation stdlib's entities (default: when the project needs it)
     * @param workflows     the names of the project's workflows, which no model file holds: a deployment or a grant of
     *                      any other is an error. Null when the caller cannot know them; then a name is an information
     * @param recipes       the names of the project's recipes, in the same way for a grant; a recipe that a model file
     *                      defines is known besides
     */
    @JvmOverloads
    fun validate(
        results: List<ParseResult>,
        includeStdlib: Boolean = AutomationStdlib.isNeededBy(results),
        workflows: Set<String>? = null,
        recipes: Set<String>? = null,
    ): List<AutomationDiagnostic> {
        // The stdlib goes in FIRST so a project's own `obligation` / `state_history` / `approvals` wins
        // (review-114 M7 — the metadata loader's precedence).
        val docs = if (includeStdlib) listOf(AutomationStdlib.result) + results else results
        val ctx = Ctx(Index(docs), workflows, recipes)
        for (r in results) {
            val automationFile = r.modelDirective?.modelCode == "automation"
            for (def in r.definitions) {
                when (def) {
                    is AutomationDef -> ctx.automation(def)
                    is RoleDef -> if (automationFile || def.entries.isNotEmpty()) ctx.role(def)
                    is WorldDef -> ctx.world(def)
                    is EntityDef -> def.attributes.forEach { ctx.lifecycle(def, it) }
                    else -> {}
                }
            }
        }
        return ctx.out
    }

    /** Every object the references resolve against, by name. */
    internal class Index(
        docs: List<ParseResult>,
    ) {
        val entities = LinkedHashMap<String, EntityDef>()

        /** Each `def schema` with its columns; those of every package when several share a name. */
        val schemas = mutableMapOf<String, MutableSet<String>>()
        val autos = LinkedHashMap<String, MutableMap<String, AutomationDef>>()
        val roles = mutableSetOf<String>()
        val queries = mutableSetOf<String>()
        val clients = mutableSetOf<String>()

        /** Each `def parameter` with the packages of the files that define it, where a file says its package. */
        val parameterPackages = mutableMapOf<String, MutableSet<String>>()

        init {
            for (r in docs) {
                val automationFile = r.modelDirective?.modelCode == "automation"
                for (def in r.definitions) {
                    when (def) {
                        is EntityDef -> entities[def.name] = def
                        is SchemaDef -> schemas.getOrPut(def.name) { mutableSetOf() } += def.columns.map { it.name }
                        is AutomationDef -> {
                            autos.getOrPut(def.kind) { LinkedHashMap() }[def.name] = def
                            val declared = r.packageName
                            if (def.kind == "parameter" && declared != null) {
                                parameterPackages.getOrPut(def.name) { sortedSetOf() } += declared
                            }
                        }
                        is RoleDef -> if (automationFile || def.entries.isNotEmpty()) roles += def.name
                        is QueryDef -> queries += def.name
                        is WorldDef -> def.clients.mapNotNullTo(clients) { it.name }
                        else -> {}
                    }
                }
            }
        }

        fun has(
            kind: String,
            name: String,
        ): Boolean = autos[kind]?.containsKey(name) == true

        /** `entity.attribute` (the last two segments of a dotted ref) → the attribute, or null. */
        fun attribute(path: String): Pair<EntityDef?, AttributeDef?> {
            val parts = path.split('.')
            if (parts.size < 2) return null to null
            val entity = entities[parts[parts.size - 2]] ?: return null to null
            return entity to entity.attributes.firstOrNull { it.name == parts.last() }
        }
    }

    internal class Ctx(
        val ix: Index,
        private val workflows: Set<String>?,
        private val recipes: Set<String>?,
    ) {
        val out = mutableListOf<AutomationDiagnostic>()

        /** The world being checked: identity and process references resolve within it (review-114). */
        private var world: WorldDef? = null
        private val operations = AutomationOperations(ix, this)

        fun report(
            code: String,
            message: String,
            source: SourceLocation,
            severity: String = "error",
        ) {
            out += AutomationDiagnostic(code, message, severity, source)
        }

        /** The removed constructs among [entries] (D-142), one error each; the key is not reported as unknown. */
        private fun removed(
            kind: String,
            what: String,
            entries: List<AutoEntry>,
        ) {
            for (hit in RemovedConstructs.inEntries(kind, entries)) cut(what, hit.cut, hit.at)
        }

        private fun cut(
            what: String,
            c: RemovedConstructs.Cut,
            at: SourceLocation,
        ) = report(RemovedConstructs.CODE, "$what: ${c.ref} ${c.message}", at)

        // ----- the kinds of `model automation` -----

        fun automation(def: AutomationDef) {
            if (def.kind == "recipe") return // generated by the compiler; its shape is the compiler's contract
            val what = "${def.kind} '${def.name}'"
            RemovedConstructs.ofKind(def.kind)?.let {
                // one refusal for the object, one for each construct in it that went earlier; no property checks
                cut(what, it, def.source)
                removed(def.kind, what, def.body.entries)
                return
            }
            commonEntries(def.kind, what, def.body)
            misplaced(def.kind, what, def.body, def.source)
            removed(def.kind, what, def.body.entries)
            when (def.kind) {
                "parameter" -> parameter(def, what)
                "action" -> action(def, what)
                "approval" -> approval(def, what)
                "operation" -> operations.operation(def, what)
                "llm_call" -> operations.llmCall(def, what)
                "closed_list", "template_list" -> operations.list(def, what)
            }
        }

        private fun parameter(
            def: AutomationDef,
            what: String,
        ) {
            val type = def.body.type?.name
            if (type == null) {
                missing(what, "type", def.source)
            } else if (type !in PARAMETER_TYPES) {
                invalid(what, "type", type, PARAMETER_TYPES, def.source)
            }
            val value = def.body["value"]
            if (value == null) {
                missing(what, "value", def.source)
            } else {
                parameterValueError(type, value)?.let {
                    report("ttr/automation-invalid-value", "$what: $it", value.source)
                }
            }
        }

        private fun action(
            def: AutomationDef,
            what: String,
        ) {
            val body = def.body
            if (body.columns.isEmpty()) missing(what, "columns", def.source)
            for (col in body.columns) {
                val type = col.type?.name
                if (type == null) {
                    missing("$what column '${col.name}'", "type", col.source)
                } else if (type !in COLUMN_TYPES) {
                    if (type.contains('.')) {
                        attributeRef("$what column '${col.name}'", type, col.source)
                    } else {
                        invalid(
                            "$what column '${col.name}'",
                            "type",
                            type,
                            COLUMN_TYPES + "<entity>.<attribute>",
                            col.source,
                        )
                    }
                }
            }
            val columns = body.columns.map { it.name }.toSet()
            val sinks = body["sinks"]
            when (sinks) {
                null -> missing(what, "sinks", def.source)
                is AutoValue.Obj ->
                    for (e in sinks.entries) {
                        if (e.key == "native") {
                            // a removed sink (`deliver`, `task`, `start`, `emit`) is refused by [removed]
                            if (!RemovedConstructs.isRemovedSink(
                                    e.value,
                                )
                            ) {
                                enumId(what, "sinks.native", e.value, NATIVE_SINKS)
                            }
                        } else if (!(e.value is AutoValue.Str || e.value is AutoValue.Id)) {
                            // a target's sink is its own vocabulary (a node name, `door`, `message`, …)
                            report(
                                "ttr/automation-invalid-value",
                                "$what: sink '${e.key}' must be a name or a string",
                                e.value.source,
                            )
                        }
                    }
                else -> shape(what, "sinks", "an object `{ native: …, <target>: … }`", sinks)
            }
            body["approval"]?.let { enumId(what, "approval", it, setOf("none", "required")) }
            when (val by = body["by"]) {
                null ->
                    if ((body["approval"] as? AutoValue.Id)?.ref?.path ==
                        "required"
                    ) {
                        missing(what, "by", def.source)
                    }
                else -> roleRef(what, "by", by)
            }
            body["deliverable"]?.let { bool(what, "deliverable", it) }
            body["due"]?.let { duration(what, "due", it) }
            body["dry_run"]?.let {
                if (it !is AutoValue.Obj) {
                    shape(
                        what,
                        "dry_run",
                        "a localized text `{ en: …, cs: … }`",
                        it,
                    )
                }
            }
            body.transition?.let { t ->
                val (entity, attr) = attributeRef("$what transition", t.attribute, t.source)
                t.toColumn?.let { col ->
                    if (col !in columns) {
                        report(
                            "ttr/automation-unknown-column",
                            "$what: transition target `{$col}` is not a column",
                            t.source,
                        )
                    }
                }
                if (entity != null && attr != null && attr.states.isNotEmpty()) {
                    val states = attr.states.toSet()
                    val name = "${entity.name}.${attr.name}"
                    t.to?.let { to ->
                        if (to !in states) {
                            report(
                                "ttr/states-unknown-state",
                                "$what: '$to' is not a state of $name (${states.joinToString()})",
                                t.source,
                            )
                        }
                    }
                    for (from in t.from) {
                        if (from !in states) {
                            report(
                                "ttr/states-unknown-state",
                                "$what: from-state '$from' is not a state of $name",
                                t.source,
                            )
                        }
                    }
                    val allowed = attr.transitions.associate { it.from to it.to.toSet() }
                    val to = t.to
                    if (to != null && allowed.isNotEmpty()) {
                        for (from in t.from) {
                            // D-85: a self-transition is implicit and silent.
                            if (from != to && from in states && to !in (allowed[from] ?: emptySet())) {
                                report(
                                    "ttr/states-transition-not-allowed",
                                    "$what: $name does not allow $from -> $to",
                                    t.source,
                                )
                            }
                        }
                    }
                }
            }
            body.set?.let { s ->
                attributeRef("$what set", s.attribute, s.source)
                if (s.column !in columns) {
                    report("ttr/automation-unknown-column", "$what: set column '${s.column}' is not a column", s.source)
                }
            }
        }

        private fun approval(
            def: AutomationDef,
            what: String,
        ) {
            if (def.name == RemovedConstructs.APPROVAL_OF_PROGRAM) {
                cut(what, RemovedConstructs.Cut.APPROVAL_PROGRAM, def.source)
            } else if (def.name !in APPROVAL_KINDS) {
                report(
                    "ttr/automation-invalid-value",
                    "$what: an approval is named by its kind (${APPROVAL_KINDS.joinToString()})",
                    def.source,
                )
            }
            when (val by = def.body["by"]) {
                null -> missing(what, "by", def.source)
                else -> roleRef(what, "by", by)
            }
            def.body["quorum"]?.let { if (!isPositiveInt(it)) shape(what, "quorum", "a positive integer", it) }
        }

        // ----- the automation role -----

        fun role(def: RoleDef) {
            val what = "role '${def.name}'"
            val keys = def.entries.map { it.key }.toSet()
            for (e in def.entries) {
                if (e.key !in KNOWN.getValue("role") && !RemovedConstructs.isRemovedKey("role", e.key)) {
                    unknownKey(what, e.key, e.source)
                }
            }
            removed("role", what, def.entries)
            if (("resolve" in keys) == ("members" in keys)) {
                report(
                    "ttr/automation-role-resolve",
                    "$what: declare exactly one of `resolve:` and `members:`",
                    def.source,
                )
            }
            def.entries.lastOrNull { it.key == "resolve" }?.value?.let { v ->
                if (v !is AutoValue.Tagged || v.tag != "keycloak_group") {
                    shape(what, "resolve", "`keycloak_group \"<group>\"`", v)
                }
            }
            def.entries.lastOrNull { it.key == "members" }?.value?.let { v ->
                if (v !is AutoValue.ListV ||
                    v.items.any { it !is AutoValue.Str }
                ) {
                    shape(what, "members", "a list of strings", v)
                }
            }
        }

        // ----- the world members -----

        fun world(world: WorldDef) {
            this.world = world
            val executors = world.executors.map { it.name }.toSet()
            // World members share one name space; a duplicate involving an automation member is an error
            // (an engine/executor/storage clash among themselves predates 0.16 and is left as it was).
            val members =
                world.engines.map { it.name to it.source } + world.executors.map { it.name to it.source } +
                    world.storages.map { it.name to it.source }
            val automationMembers =
                world.identities.mapNotNull { m -> m.name?.let { it to m.source } } +
                    world.deployments.mapNotNull { m -> m.name?.let { it to m.source } } +
                    world.clients.mapNotNull { m -> m.name?.let { it to m.source } }
            val seenNames = members.map { it.first }.toMutableSet()
            for ((name, source) in automationMembers) {
                if (!seenNames.add(name)) {
                    report(
                        "ttr/automation-duplicate-member",
                        "world '${world.name}': '$name' names two members",
                        source,
                    )
                }
            }
            for (m in world.identities) identity(m)
            val realmClients = mutableSetOf<String>()
            for (m in world.clients) {
                val what = "client '${m.name}'"
                commonEntries("client", what, m.body)
                misplaced("client", what, m.body, m.source)
                operations.client(m)
                val realm = m.body["keycloak_client"] as? AutoValue.Str ?: continue
                if (!realmClients.add(realm.raw)) {
                    report(
                        "ttr/automation-duplicate-member",
                        "world '${world.name}': keycloak client '${realm.raw}' is named by two clients",
                        realm.source,
                    )
                }
            }
            val seen = HashMap<String, SourceLocation>()
            for (g in world.grants) {
                grant(g)
                val triple = grantKey(g)
                if (seen.putIfAbsent(triple, g.source) != null) {
                    report(
                        "ttr/automation-duplicate-grant",
                        "world '${world.name}': grant ($triple) is declared twice",
                        g.source,
                    )
                }
            }
            for (d in world.deployments) deployment(d, executors)
            // `def process` parses for one release (grammar 0.22) only to be refused here (D-142).
            for (p in world.processes) cut("process '${p.name}'", RemovedConstructs.Cut.PROCESS, p.source)
            for (storage in world.storages) {
                val writable = storage.manifest["writable"] ?: continue
                val items = (writable as? PropertyValue.ListValue)?.items ?: listOf(writable)
                // `<entity>` or `<entity>.<attribute>` (a string is a glob — not checked).
                for (item in items) {
                    if (item is PropertyValue.StringValue) continue
                    if (item !is PropertyValue.IdValue) {
                        report(
                            "ttr/automation-invalid-value",
                            "storage '${storage.name}': a writable item is `<entity>`, `<entity>.<attribute>` or a \"glob\"",
                            item.source,
                        )
                        continue
                    }
                    val parts = item.parts
                    val owner = if (parts.size >= 2) ix.entities[parts[parts.size - 2]] else null
                    val problem =
                        when {
                            ix.entities[parts.last()] != null -> null
                            owner == null -> "names no entity of the project"
                            owner.attributes.none { it.name == parts.last() } -> "names no attribute of '${owner.name}'"
                            else -> null
                        }
                    problem?.let {
                        report(
                            "ttr/automation-writable-unknown-entity",
                            "storage '${storage.name}': writable '${item.ref.path}' $it",
                            item.source,
                        )
                    }
                }
            }
        }

        /** `who / workflow x / as`: two grants with one key are one grant written twice. */
        private fun grantKey(g: WorldAutoMember): String {
            val objects =
                listOf("workflow", "recipe", "program").mapNotNull { key ->
                    g.body[key]?.let { "$key ${render(it).trim('"')}" }
                }
            return listOf(
                g.body["who"]?.let(::render) ?: "?",
                objects.joinToString(", ").ifEmpty { "?" },
                g.body["as"]?.let(::render) ?: "?",
            ).joinToString(" / ")
        }

        private fun identity(m: WorldAutoMember) {
            val what = "identity '${m.name}'"
            commonEntries("identity", what, m.body)
            misplaced("identity", what, m.body, m.source)
            if (m.body["principal"] !is AutoValue.Str) {
                missingOr(
                    what,
                    "principal",
                    "a string",
                    m.body["principal"],
                    m.source,
                )
            }
            if (m.body["credential"] !is AutoValue.Id) {
                missingOr(
                    what,
                    "credential",
                    "a connection name",
                    m.body["credential"],
                    m.source,
                )
            }
        }

        private fun grant(g: WorldAutoMember) {
            val what = "grant"
            commonEntries("grant", what, g.body)
            misplaced("grant", what, g.body, g.source)
            when (val who = g.body["who"]) {
                null -> missing(what, "who", g.source)
                is AutoValue.Star -> {}
                // `user "<name>"` — a username an id cannot spell (`-`, `@`).
                is AutoValue.Tagged -> if (who.tag != "user") shape(what, "who", WHO_SHAPE, who)
                is AutoValue.Str ->
                    if (who.raw !=
                        "*"
                    ) {
                        shape(what, "who", WHO_SHAPE, who)
                    }
                is AutoValue.Id -> {
                    val parts = who.parts
                    when (parts.firstOrNull()) {
                        "role" -> roleRef(what, "who", who)
                        "identity" -> identityRef(what, "who", who)
                        "user" -> if (parts.size < 2) shape(what, "who", WHO_SHAPE, who)
                        else -> shape(what, "who", WHO_SHAPE, who)
                    }
                }
                else -> shape(what, "who", WHO_SHAPE, who)
            }
            removed("grant", what, g.body.entries)
            val objects = listOf("workflow", "recipe").filter { g.body[it] != null }
            if (objects.isEmpty() && g.body["program"] == null) {
                report("ttr/automation-missing-property", "$what: `workflow:` or `recipe:` is required", g.source)
            }
            if (objects.size > 1) {
                report(
                    "ttr/automation-invalid-value",
                    "$what: a grant names one of `workflow:`, `recipe:`, not both",
                    g.source,
                )
            }
            for (key in objects) {
                when (val v = g.body[key]) {
                    is AutoValue.Star -> {}
                    is AutoValue.Str -> if (v.raw != "*") shape(what, key, "a $key name, `*` or \"*\"", v)
                    is AutoValue.Id -> if (key == "recipe") recipeRef(what, v) else workflowRef(what, v)
                    else -> v?.let { shape(what, key, "a $key name, `*` or \"*\"", it) }
                }
            }
            when (val asV = g.body["as"]) {
                null -> missing(what, "as", g.source)
                is AutoValue.Id ->
                    if (asV.parts.firstOrNull() == "identity") {
                        identityRef(what, "as", asV)
                    } else if (asV.ref.path !in RUN_AS) {
                        shape(what, "as", RUN_AS_SHAPE, asV)
                    }
                else -> shape(what, "as", RUN_AS_SHAPE, asV)
            }
        }

        private fun deployment(
            d: WorldAutoMember,
            executors: Set<String>,
        ) {
            val what = "deployment '${d.name}'"
            commonEntries("deployment", what, d.body)
            misplaced("deployment", what, d.body, d.source)
            removed("deployment", what, d.body.entries)
            val workflow = d.body["workflow"]
            val recipe = d.body["recipe"]
            // a deployment refused for its `program:` or `process:` is not also told it lacks a workflow
            if (workflow == null && recipe == null && d.body["program"] == null && d.body["process"] == null) {
                report("ttr/automation-missing-property", "$what: `workflow:` or `recipe:` is required", d.source)
            }
            if (workflow != null && recipe != null) {
                report(
                    "ttr/automation-invalid-value",
                    "$what: a deployment names one of `workflow:`, `recipe:`, not both",
                    d.source,
                )
            }
            when (workflow) {
                null -> {}
                is AutoValue.Id -> workflowRef(what, workflow)
                else -> shape(what, "workflow", "a workflow name", workflow)
            }
            when (recipe) {
                null -> {}
                is AutoValue.Id -> recipeRef(what, recipe)
                else -> shape(what, "recipe", "a recipe name", recipe)
            }
            if (recipe != null && workflow == null) {
                for (e in d.body.entries.filter { it.key in WRITES_ONLY }) {
                    report(
                        "ttr/automation-misplaced-property",
                        "$what: `${e.key}:` does nothing beside `recipe:`, for a recipe writes nothing",
                        e.source,
                        "warning",
                    )
                }
            }
            when (val target = d.body.target) {
                null -> {}
                is TargetReferenceValue ->
                    when {
                        RemovedConstructs.isNativeTarget(target.ref.path, executors) ->
                            cut(what, RemovedConstructs.Cut.NATIVE_TARGET, target.source)
                        target.ref.path !in executors ->
                            unknownRef(what, "target", "executor", target.ref.path, target.source)
                    }
                else ->
                    report(
                        "ttr/automation-invalid-value",
                        "$what: target is an executor name",
                        target.source,
                    )
            }
            val runAs = d.body["run_as"]
            val named = (runAs as? AutoValue.Id)?.parts?.firstOrNull() == "identity"
            when {
                runAs == null -> missing(what, "run_as", d.source)
                runAs is AutoValue.Id && named -> identityRef(what, "run_as", runAs)
                (runAs as? AutoValue.Id)?.ref?.path !in RUN_AS ->
                    shape(what, "run_as", RUN_AS_SHAPE, runAs)
            }
            d.body.entries.lastOrNull { it.key == "user" }?.let {
                if (runAs != null && !named) {
                    report(
                        "ttr/automation-misplaced-property",
                        "$what: `user:` belongs to `run_as: identity.<n>`",
                        it.source,
                    )
                } else {
                    enumId(what, "user", it.value, setOf("gates_writes"))
                }
            }
            d.body["deadline"]?.let { positiveDuration(what, "deadline", it) }
            d.body["review"]?.let { review(what, it) }
            d.body["granularity"]?.let { enumId(what, "granularity", it, GRANULARITIES) }
            for (flag in DEPLOYMENT_FLAGS) d.body[flag]?.let { bool(what, flag, it) }
            d.body["read_ceiling"]?.let {
                if (!isPositiveInt(
                        it,
                    )
                ) {
                    shape(what, "read_ceiling", "a positive integer", it)
                }
            }
        }

        private fun workflowRef(
            what: String,
            v: AutoValue.Id,
        ) {
            val name = v.ref.path
            if (workflows == null) {
                report(
                    "ttr/automation-workflow-by-name",
                    "$what: workflow '$name' is accepted by name",
                    v.source,
                    "info",
                )
            } else if (name !in workflows) {
                unknownRef(what, "workflow", "workflow", name, v.source)
            }
        }

        private fun recipeRef(
            what: String,
            v: AutoValue.Id,
        ) {
            val name = v.ref.path
            if (ix.has("recipe", name)) return
            if (recipes == null) {
                report(
                    "ttr/automation-recipe-precatalog",
                    "$what: recipe '$name' is not in the catalog yet (accepted by name)",
                    v.source,
                    "info",
                )
            } else if (name !in recipes) {
                unknownRef(what, "recipe", "recipe", name, v.source)
            }
        }

        /**
         * `review: { <route>: <parameter> }`: each names a decimal parameter whose value is a rate 0…1. It is named
         * without a package, so one that several packages define is an error.
         */
        private fun review(
            what: String,
            v: AutoValue,
        ) {
            if (v !is AutoValue.Obj || v.entries.isEmpty()) {
                shape(what, "review", "`{ <route>: <parameter> }`", v)
                return
            }
            operations.once(what, "review", v.entries)
            for (e in v.entries) {
                val key = "review.${e.key}"
                val name = (e.value as? AutoValue.Id)?.ref?.path?.removePrefix("parameter.")
                val parameter = name?.let { ix.autos["parameter"]?.get(it) }
                val packages = name?.let { ix.parameterPackages[it] }.orEmpty()
                if (name == null) {
                    shape(what, key, "a parameter name", e.value)
                } else if (parameter == null) {
                    unknownRef(what, key, "parameter", name, e.value.source)
                } else if (packages.size > 1) {
                    report(
                        "ttr/automation-invalid-value",
                        "$what: `$key:` names parameter '$name', which several packages define: " +
                            packages.joinToString(", "),
                        e.value.source,
                    )
                } else {
                    val rate = (parameter.body["value"] as? AutoValue.Num)?.raw
                    if (parameter.body.type?.name != "decimal" || rate == null || rate < 0 || rate > 1) {
                        report(
                            "ttr/automation-invalid-value",
                            "$what: `$key:` names parameter '$name', which is no decimal between 0 and 1",
                            e.value.source,
                        )
                    }
                }
            }
        }

        // ----- attribute lifecycle (D-67) -----

        fun lifecycle(
            entity: EntityDef,
            attr: AttributeDef,
        ) {
            if (attr.transitions.isEmpty()) return
            val name = "${entity.name}.${attr.name}"
            if (attr.states.isEmpty()) {
                report(
                    "ttr/states-transitions-without-states",
                    "$name declares `transitions:` without `states:`",
                    attr.source,
                    "warning",
                )
                return
            }
            val states = attr.states.toSet()
            val froms = mutableSetOf<String>()
            for (t in attr.transitions) {
                if (!froms.add(t.from)) {
                    report("ttr/states-duplicate-transition", "$name: `transitions:` names '${t.from}' twice", t.source)
                }
                for (s in listOf(t.from) + t.to) {
                    if (s !in states) {
                        report(
                            "ttr/states-unknown-state",
                            "$name: transition names '$s', which is not in its states",
                            t.source,
                        )
                    }
                }
            }
        }

        // ----- shared checks -----

        /** Unknown free-form keys, and a typed property that fell through to a free-form entry. */
        private fun commonEntries(
            kind: String,
            what: String,
            body: AutoBody,
        ) {
            val known = KNOWN[kind] ?: emptySet()
            val seen = mutableSetOf<String>()
            for (e in body.entries) {
                if (!seen.add(e.key)) {
                    report("ttr/automation-duplicate-property", "$what: `${e.key}:` is written twice", e.source)
                }
                if (e.key == "transition" || e.key == "set") {
                    report(
                        "ttr/automation-malformed-property",
                        "$what: `${e.key}:` is `${if (e.key == "set") "<entity>.<attribute> = <column>" else "<entity>.<attribute> -> <state>"}`",
                        e.source,
                    )
                } else if (e.key !in known && !RemovedConstructs.isRemovedKey(kind, e.key)) {
                    unknownKey(what, e.key, e.source)
                }
            }
        }

        private fun attributeRef(
            what: String,
            path: String,
            source: SourceLocation,
        ): Pair<EntityDef?, AttributeDef?> {
            val (entity, attr) = ix.attribute(path)
            if (entity == null) {
                report(
                    "ttr/automation-unknown-attribute",
                    "$what: '$path' names no entity of the project",
                    source,
                    "warning",
                )
            } else if (attr == null) {
                report(
                    "ttr/automation-unknown-attribute",
                    "$what: '${entity.name}' has no attribute '${path.substringAfterLast('.')}'",
                    source,
                )
            }
            return entity to attr
        }

        fun schemaRef(
            what: String,
            key: String,
            v: AutoValue.Id,
        ) {
            if (schemaName(v) !in ix.schemas) {
                report("ttr/automation-event-not-schema", "$what: $key '${v.ref.path}' is no `def schema`", v.source)
            }
        }

        fun roleRef(
            what: String,
            key: String,
            v: AutoValue,
        ) {
            val id = v as? AutoValue.Id
            if (id == null || id.parts.size != 2 || id.parts[0] != "role") {
                shape(what, key, "`role.<name>`", v)
                return
            }
            if (id.parts[1] !in ix.roles) unknownRef(what, key, "role", id.parts[1], v.source)
        }

        private fun identityRef(
            what: String,
            key: String,
            v: AutoValue.Id,
        ) {
            if (v.parts.size != 2 || world?.identities?.none { it.name == v.parts[1] } != false) {
                unknownRef(what, key, "identity", v.parts.drop(1).joinToString("."), v.source)
            }
        }

        private fun duration(
            what: String,
            key: String,
            v: AutoValue,
        ) {
            if (v !is AutoValue.Duration) {
                shape(what, key, "a duration (`2 working_days`)", v)
            } else if (v.unit !in DURATION_UNITS) {
                invalid(what, "$key unit", v.unit, DURATION_UNITS, v.source)
            } else if (v.amount < 0 || v.amount != kotlin.math.floor(v.amount)) {
                report("ttr/automation-invalid-value", "$what: `$key:` must be a whole, non-negative amount", v.source)
            }
        }

        /** A [duration] of more than nothing (a timeout, a deadline, an interval). */
        fun positiveDuration(
            what: String,
            key: String,
            v: AutoValue,
        ) {
            if (v is AutoValue.Duration && v.amount == 0.0) {
                report("ttr/automation-invalid-value", "$what: `$key:` must be more than nothing", v.source)
            } else {
                duration(what, key, v)
            }
        }

        /** A typed property the kind does not take (`transition:` on a program, `target:` on an action, …). */
        private fun misplaced(
            kind: String,
            what: String,
            body: AutoBody,
            source: SourceLocation,
        ) {
            val allowed = TYPED.getValue(kind)
            val present =
                listOfNotNull(
                    body.label?.let { "label" },
                    body.type?.let { "type" },
                    body.columns.takeIf { it.isNotEmpty() }?.let { "columns" },
                    body.target?.let { "target" },
                    body.transition?.let { "transition" },
                    body.set?.let { "set" },
                )
            for (key in present.filter { it !in allowed }) {
                val at =
                    when (key) {
                        "transition" -> body.transition?.source
                        "set" -> body.set?.source
                        "target" -> body.target?.source
                        "columns" -> body.columns.firstOrNull()?.source
                        else -> null
                    } ?: source
                report(
                    "ttr/automation-misplaced-property",
                    "$what: ${if (kind.first() in "aeio") "an" else "a"} $kind takes no `$key:`",
                    at,
                )
            }
        }

        fun bool(
            what: String,
            key: String,
            v: AutoValue,
        ) {
            if (v !is AutoValue.Bool) shape(what, key, "`true` or `false`", v)
        }

        fun enumId(
            what: String,
            key: String,
            v: AutoValue,
            allowed: Set<String>,
        ) {
            val id = (v as? AutoValue.Id)?.ref?.path
            if (id == null || id !in allowed) invalid(what, key, render(v), allowed, v.source)
        }

        fun isPositiveInt(v: AutoValue): Boolean = v is AutoValue.Num && v.raw >= 1 && v.raw == kotlin.math.floor(v.raw)

        fun missing(
            what: String,
            key: String,
            source: SourceLocation,
        ) = report("ttr/automation-missing-property", "$what: `$key:` is required", source)

        private fun missingOr(
            what: String,
            key: String,
            expected: String,
            v: AutoValue?,
            source: SourceLocation,
        ) = if (v == null) missing(what, key, source) else shape(what, key, expected, v)

        fun shape(
            what: String,
            key: String,
            expected: String,
            v: AutoValue,
        ) = report("ttr/automation-invalid-value", "$what: `$key:` must be $expected, not ${render(v)}", v.source)

        private fun invalid(
            what: String,
            key: String,
            value: String,
            allowed: Set<String>,
            source: SourceLocation,
        ) = report(
            "ttr/automation-invalid-value",
            "$what: $key '$value' is not one of ${allowed.joinToString()}",
            source,
        )

        fun unknownKey(
            what: String,
            key: String,
            source: SourceLocation,
        ) = report("ttr/automation-unknown-property", "$what: unknown property `$key:`", source, "warning")

        fun unknownRef(
            what: String,
            key: String,
            kind: String,
            name: String,
            source: SourceLocation,
        ) = report("ttr/automation-unknown-reference", "$what: $key names no $kind '$name'", source)
    }

    /** `block_in`, also written `schema.block_in`. */
    internal fun schemaName(v: AutoValue.Id): String =
        if (v.parts.size == 2 && v.parts[0] == "schema") v.parts[1] else v.ref.path

    /**
     * Why a parameter of the [type] cannot have the [value]: `value "x" does not fit its type 'int'`. Null where it
     * can, and where [type] is none that a parameter has, which is an error of its own.
     */
    fun parameterValueError(
        type: String?,
        value: AutoValue,
    ): String? {
        val fits =
            when (ParameterType.of(type)) {
                null -> true
                ParameterType.DECIMAL -> value is AutoValue.Num
                ParameterType.INT, ParameterType.DAYS, ParameterType.WORKING_DAYS ->
                    value is AutoValue.Num && value.raw == kotlin.math.floor(value.raw)
                ParameterType.BOOL -> value is AutoValue.Bool
                ParameterType.TEXT, ParameterType.DATE -> value is AutoValue.Str
            }
        return if (fits) null else "value ${render(value)} does not fit its type '$type'"
    }

    /** A value as written (for messages and the grant triple key). */
    fun render(v: AutoValue): String =
        when (v) {
            is AutoValue.Str -> "\"${v.raw}\""
            is AutoValue.Num -> if (v.raw == kotlin.math.floor(v.raw)) v.raw.toLong().toString() else v.raw.toString()
            is AutoValue.Bool -> v.raw.toString()
            is AutoValue.Null -> "null"
            is AutoValue.Id -> v.ref.path
            is AutoValue.Duration -> "${if (v.amount ==
                kotlin.math.floor(
                    v.amount,
                )
            ) {
                v.amount.toLong()
            } else {
                v.amount
            }} ${v.unit}"
            is AutoValue.Tagged -> "${v.tag} \"${v.value}\""
            is AutoValue.Call -> "${v.name} { … }"
            is AutoValue.Star -> "*"
            is AutoValue.Obj ->
                v.entries.joinToString(
                    ", ",
                    "{ ",
                    " }",
                ) { e: AutoEntry -> "${e.key}: ${render(e.value)}" }
            is AutoValue.ListV -> v.items.joinToString(", ", "[", "]") { render(it) }
        }
}
