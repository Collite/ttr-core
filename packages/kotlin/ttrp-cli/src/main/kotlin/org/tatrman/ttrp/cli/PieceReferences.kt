// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.GrantObject
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.model.World
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.ast.WorkflowHeaderKind
import org.tatrman.ttrp.bundle.RecipeReads
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.resolve.ModelRepo
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.rules.RuleSetChecker

/**
 * Who names whom in a project that compiled without an error, for every kind of reference the grammar and the model have:
 *
 * | the user | names |
 * |---|---|
 * | recipe | rule sets, shared queries, LLM calls and their lists (its bundle's `uses`); the entity of a shared query (its bundle's `objectsRead`, or its `key:`); a list, as a type of a schema it is given |
 * | workflow | operations with their LLM calls and lists, recipes, workflows (its bundle's `uses`); a list, as a type of its request or result |
 * | program | a list, as a type of a schema |
 * | rule set | rule sets; a list, as a type of an input or of a value |
 * | operation | an LLM call, a shared query, the operation that is polled for its end; a list, as a type of its schemas |
 * | LLM call | the lists it answers from |
 * | shared query | another one, by its name or by its entity; one over tables by `er.entity.<name>` in its text |
 *
 * A new kind of reference in the language needs a line here and a case in `ImpactReferencesSpec`.
 */
internal class PieceReferences(
    repository: ModelRepository,
    private val compiled: ModelRepository.Compiled,
) {
    private val index: ModelIndex? =
        ModelRepo.indexOf(repository.manifest.modelsRoot(), repository.manifest.extraModelRootPaths())
    private val sources = RuleProject.sources(repository.root, "")
    private val ruleSets =
        RuleSetChecker(index).check(RuleProject.sources(repository.root).map { it.document }).ruleSets.values
    private val automation: List<AutomationObject> = index?.automationAll().orEmpty()
    private val queries = objects<Query>()

    /** The entities over each shared query. */
    private val entities: Map<String, List<String>> =
        objects<Entity>()
            .mapNotNull { e -> (index?.bindingTarget(e) as? Query)?.let { it.qname.name to e.qname.name } }
            .groupBy({ it.first }, { it.second })

    /** A query that a recipe can ask per candidate: one of the entity level, or one that an entity is over. */
    private val shared = queries.filter { it.qname.schemaCode == SchemaCode.ER || it.qname.name in entities }
    private val overTables = shared.filter { it.qname.schemaCode != SchemaCode.ER }
    private val found = mutableMapOf<PieceRef, MutableMap<PieceRef, String?>>()

    /** What the answer may lack, each with the reason. */
    val passedOver = mutableListOf<String>()

    init {
        bundles()
        ruleSets()
        operations()
        documents()
        queries()
    }

    /** The users of [piece], each with the entity by which it reaches a shared query without naming it, or null. */
    fun users(piece: PieceRef): Map<PieceRef, String?> = found[piece].orEmpty()

    val pieces: Set<PieceRef> =
        found.keys + compiled.pieces.map { PieceRef(it.kind, it.name) } +
            ruleSets.map { PieceRef(RULE_SET, it.name) } +
            automation.filter { it.kind in MODEL }.map { PieceRef(it.kind, it.qname.name) } +
            shared.map { PieceRef(CONTEXT, it.qname.name) }

    /** What [name] is when it is no piece; null when the project does not have it. */
    fun noPiece(name: String): String? =
        automation.firstOrNull { it.qname.name == name }?.let { "a ${it.kind}" }
            ?: "a query over tables".takeIf { queries.any { it.qname.name == name } }
            ?: "a schema".takeIf {
                index?.rowSchemasNamed(name).orEmpty().isNotEmpty() ||
                    sources.any { s -> schemas(s.document).any { it.name == name } }
            }
            ?: "an entity".takeIf { objects<Entity>().any { it.qname.name == name } }
            ?: "a world".takeIf { objects<World>().any { it.qname.name == name } }

    /** What names [piece] and is no piece itself, or cannot be looked into. */
    fun beside(piece: PieceRef): List<String> {
        val programs = compiled.pieces.filter { it.kind == "program" }
        return when (piece.kind) {
            CONTEXT -> programs.map { "program ${it.name}: its bundle does not list what it reads" } + mentions(piece)
            "recipe", "workflow" -> objects<World>().mapNotNull { world(it, piece) }
            else -> emptyList()
        }
    }

    // Such a query is written for its engine and is not read here; its text may still name the entity.
    private fun mentions(piece: PieceRef): List<String> {
        val names = entities[piece.name].orEmpty() + piece.name
        val contexts =
            overTables
                .filter {
                    it.qname.name != piece.name &&
                        PieceRef(
                            CONTEXT,
                            it.qname.name,
                        ) !in users(piece)
                }.mapNotNull { q ->
                    names.firstOrNull { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(q.sourceText) }?.let {
                        "context ${q.qname.name}: it is over tables and not looked into, and its text names `$it`"
                    }
                }
        return contexts +
            automation.filterIsInstance<AutomationOperation>().mapNotNull { o ->
                val asked = o.query?.substringAfterLast('.')
                val query = queries.firstOrNull { it.qname.name == asked && it !in shared } ?: return@mapNotNull null
                val name = names.firstOrNull { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(query.sourceText) }
                name?.let {
                    "operation ${o.qname.name}: its query `$asked` is over tables and not looked into, and its text names `$it`"
                }
            }
    }

    private fun world(
        w: World,
        piece: PieceRef,
    ): String? {
        val on = if (piece.kind == "recipe") GrantObject.RECIPE else GrantObject.WORKFLOW
        val grants = w.workflowGrants.count { it.on == on && it.name == piece.name }
        val deployments =
            w.workflowDeployments.count { piece.name == if (on == GrantObject.RECIPE) it.recipe else it.workflow }
        val named =
            listOf(grants to "grant", deployments to "deployment")
                .filter { it.first > 0 }
                .joinToString(" and ") { (n, what) -> if (n == 1) "1 $what" else "$n ${what}s" }
        return "the world `${w.qname.name}` names it in $named".takeIf { named.isNotEmpty() }
    }

    private fun bundles() {
        val overEntity = entities.flatMap { (query, names) -> names.map { it to query } }
        for (p in compiled.pieces) {
            val user = PieceRef(p.kind, p.name)
            p.uses.forEach { add(PieceRef(it.kind, it.name), user) }
            val read =
                p.bundle.manifest.recipe
                    ?.objectsRead
                    .orEmpty()
            for ((entity, query) in overEntity) {
                if ("er.entity.$entity" in read) add(PieceRef(CONTEXT, query), user, entity)
            }
        }
    }

    // A bundle lists the rule sets behind a rule set, and not which of them names which.
    private fun ruleSets() {
        for (r in ruleSets) {
            val user = PieceRef(RULE_SET, r.name)
            r.uses.forEach { add(PieceRef(RULE_SET, it), user) }
            val types = r.inputs.flatMap { i -> listOfNotNull(i.type) + i.columns?.values.orEmpty() } + r.values.values
            types.mapNotNull { it.closedList }.forEach { add(PieceRef(CLOSED_LIST, it), user) }
        }
    }

    // An operation and an LLM call make no bundle; what they name is in the model.
    private fun operations() {
        for (o in automation) {
            val user = PieceRef(o.kind, o.qname.name)
            when (o) {
                is AutomationOperation -> {
                    o.llmCall?.let { add(PieceRef(LLM_CALL, it), user) }
                    o.async?.status?.let { add(PieceRef("operation", it), user) }
                    o.query?.substringAfterLast('.')?.let { q ->
                        if (shared.any { it.qname.name == q }) add(PieceRef(CONTEXT, q), user)
                    }
                    listOfNotNull(o.request, o.response, o.http?.body)
                        .flatMap { index?.rowSchemasNamed(it).orEmpty() }
                        .flatMap { it.columns }
                        .forEach { typed(it.type, user) }
                }
                is AutomationLlmCall ->
                    o.returns?.fields?.values.orEmpty().forEach {
                        when (it) {
                            is LlmFieldClass.ClosedList -> add(PieceRef(CLOSED_LIST, it.name), user)
                            is LlmFieldClass.TemplateList -> add(PieceRef("template_list", it.name), user)
                            LlmFieldClass.FreeText -> Unit
                        }
                    }
                else -> Unit
            }
        }
    }

    // A bundle has the types of a schema as they travel, and an item of a list travels as text.
    private fun documents() {
        val byPath = sources.associate { it.path.toRealPath() to it.document }
        for (p in compiled.pieces) {
            val document = byPath[p.document.toRealPath()] ?: continue
            val named = schemasOf(p.kind, document)
            val user = PieceRef(p.kind, p.name)
            // The key names an entity whose rows the recipe need not read, so its bundle does not list it.
            document.statements
                .filterIsInstance<RecipeDecl>()
                .flatMap { it.key }
                .mapNotNull { it.parts.dropLast(1).lastOrNull() }
                .forEach { key ->
                    entities.filterValues { key in it }.keys.forEach { add(PieceRef(CONTEXT, it), user, key) }
                }
            val own = schemas(document).filter { named == null || it.name in named }
            own.flatMap { it.columns }.forEach { typed(it.type, user) }
            (named.orEmpty() - own.map { it.name }.toSet())
                .flatMap { index?.rowSchemasNamed(it).orEmpty() }
                .flatMap { it.columns }
                .forEach { typed(it.type, user) }
        }
    }

    /** The schemas that the piece of [document] names; null for all of them. */
    private fun schemasOf(
        kind: String,
        document: TtrpDocument,
    ): Set<String>? =
        when (kind) {
            "workflow" ->
                document.statements
                    .filterIsInstance<WorkflowDecl>()
                    .flatMap { w ->
                        listOf(WorkflowHeaderKind.REQUEST, WorkflowHeaderKind.RESULT).map { w.header(it)?.text }
                    }.filterNotNull()
                    .toSet()
            "recipe" ->
                document.statements
                    .filterIsInstance<RecipeDecl>()
                    .flatMap { it.contexts }
                    .mapNotNull {
                        when (val form = it.form) {
                            is IslandForm.Given -> form.schema
                            is IslandForm.Foreign -> form.schema
                            else -> null
                        }
                    }.toSet()
            else -> null
        }

    private fun queries() {
        val index = index ?: return
        for (q in shared.filter { it.qname.schemaCode == SchemaCode.ER }) {
            val user = PieceRef(CONTEXT, q.qname.name)
            val reads =
                try {
                    RecipeReads(index).of(q)
                } catch (e: IllegalArgumentException) {
                    passedOver +=
                        "the query `${q.qname.name}` cannot be read, so what it reads is not in the answer: ${e.message}"
                    continue
                }
            for ((query, names) in entities) {
                val entity = names.firstOrNull { "er.entity.$it" in reads.entities }
                when {
                    query == q.qname.name -> Unit
                    entity != null -> add(PieceRef(CONTEXT, query), user, entity)
                }
            }
            // The query behind an entity is asked for too; that one is reached by the entity.
            (reads.queries - q.qname.name)
                .map { PieceRef(CONTEXT, it) }
                .filter { user !in found[it].orEmpty() }
                .forEach { add(it, user) }
        }
        // One over tables is not read here, and `er.entity.<name>` in its text can be nothing else than the entity.
        for (q in overTables) {
            for ((query, names) in entities - q.qname.name) {
                names.firstOrNull { names("er.entity.$it", q) }?.let {
                    add(PieceRef(CONTEXT, query), PieceRef(CONTEXT, q.qname.name), it)
                }
            }
        }
    }

    private fun names(
        what: String,
        query: Query,
    ) = Regex("(?<![\\w.])${Regex.escape(what)}\\b").containsMatchIn(query.sourceText)

    private fun typed(
        type: String,
        user: PieceRef,
    ) {
        if (type.startsWith("$CLOSED_LIST.")) add(PieceRef(CLOSED_LIST, type.removePrefix("$CLOSED_LIST.")), user)
    }

    /** A piece that names another and reads its entity too names it. */
    private fun add(
        piece: PieceRef,
        user: PieceRef,
        entity: String? = null,
    ) {
        val users = found.getOrPut(piece) { linkedMapOf() }
        if (entity == null || user !in users) users[user] = entity
    }

    private fun schemas(d: TtrpDocument) = d.statements.filterIsInstance<SchemaDecl>()

    private inline fun <reified T> objects(): List<T> =
        index
            ?.objectsByQname
            ?.values
            .orEmpty()
            .filterIsInstance<T>()

    companion object {
        const val CONTEXT = "context"
        private const val RULE_SET = "rule_set"
        private const val LLM_CALL = "llm_call"
        private const val CLOSED_LIST = "closed_list"

        /** The kinds of piece that the model's texts hold. */
        private val MODEL = setOf("operation", LLM_CALL, CLOSED_LIST, "template_list")
    }
}
