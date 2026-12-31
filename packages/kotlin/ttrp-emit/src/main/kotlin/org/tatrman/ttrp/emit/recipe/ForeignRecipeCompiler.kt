// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.ttr.semantics.ParameterType
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.Grain
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.bundle.RecipeFingerprints as BundleFingerprints
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.ExpressionTypechecker
import org.tatrman.ttrp.expr.Column
import org.tatrman.ttrp.bundle.RunManifest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.capability.BoundWorld
import org.tatrman.ttrp.graph.explain.NormalizedGraphJson
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.recipe.bound
import org.tatrman.ttrp.emit.sql.DialectRegistry
import org.tatrman.ttrp.emit.sql.EmitColumn
import org.tatrman.ttrp.emit.sql.SqlTextPlanner
import org.tatrman.ttrp.emit.sql.SqlTier
import java.security.MessageDigest

/** D-316: an explicit, approval-covered cut. Ordinary v3 never enters this compiler. */
object ForeignRecipeCompiler {
    data class Compilation(
        val statements: List<RecipeStatement>,
        val artifacts: Map<String, String>,
        val execution: JsonObject,
        val evidence: JsonObject,
        val fingerprints: BundleFingerprints,
    )

    fun active(plan: TtrpPipeline.PlanResult): Boolean =
        plan.recipe?.contexts.orEmpty().any {
            it.kind.startsWith("foreign:")
        }

    fun canonical(value: JsonElement): String =
        when (value) {
            is JsonObject ->
                value.toSortedMap().entries.joinToString(",", "{", "}") { (k, v) ->
                    JsonPrimitive(k).toString() +
                        ":" +
                        canonical(v)
                }
            is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
            else -> value.toString()
        }

    fun hash(text: String): String =
        "sha256:" +
            MessageDigest
                .getInstance(
                    "SHA-256",
                ).digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

    /** The engine of the storage that a [container] without inputs reads; a server makes the text for it. */
    private fun engineOf(
        world: BoundWorld,
        container: Container,
    ): SqlDialect {
        val engine = world.engines[container.target]?.engine
        return DialectRegistry.forEngine(engine?.type ?: "postgres", engine?.version)
    }

    private fun obj(vararg pairs: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*pairs))

    private fun str(value: String) = JsonPrimitive(value)

    private fun array(values: Iterable<String>) = JsonArray(values.map(::str))

    fun compile(plan: TtrpPipeline.PlanResult): Compilation {
        val model = requireNotNull(plan.recipe)
        val report = requireNotNull(plan.frontendReport)
        val declaration =
            report.document.statements
                .filterIsInstance<RecipeDecl>()
                .single()
        val foreign = declaration.contexts.filter { it.form is IslandForm.Foreign }
        require(foreign.size == 1) { "a recipe has at most one foreign island" }
        require(model.rules == null) { "a recipe with a foreign island decides with a `switch`, not with a rule set" }
        val role = foreign.single()
        val form = role.form as IslandForm.Foreign
        require(form.language == "python" && form.grain == Grain.PER_CANDIDATE) {
            "a foreign island supports Python per candidate only"
        }
        require(
            model.contexts.all {
                it.kind in setOf("sql", "canonical", "foreign:python")
            },
        ) { "a recipe with a foreign island has an unsupported island kind" }
        require(
            model.contexts.none {
                it.window != null
            },
        ) { "a recipe with a foreign island does not support windowed contexts" }
        val body = (role.body as? FragmentBody)?.sourceText ?: error("foreign Python body is required")
        require('\u0000' !in body && Charsets.UTF_8.newEncoder().canEncode(body)) {
            "foreign Python body is not valid UTF-8 text"
        }
        val script = body.replace("\r\n", "\n").let { if (it.endsWith('\n')) it else "$it\n" }
        val graph = requireNotNull(plan.recipeExecutionGraph)
        val bound = requireNotNull(plan.bound)
        val containers = graph.containers.values.associateBy { it.label }
        val owner = containers.getValue(role.name)
        val inputPorts =
            owner.declaredPorts.filter {
                it.direction == PortDirection.IN &&
                    it.kind == org.tatrman.ttrp.graph.model.PortKind.DATA
            }
        val outputPorts =
            owner.declaredPorts.filter {
                it.direction == PortDirection.OUT &&
                    it.kind == org.tatrman.ttrp.graph.model.PortKind.DATA &&
                    it.name != "rejects"
            }
        require(
            inputPorts.size == 1 && outputPorts.size == 1,
        ) { "a recipe with a foreign island requires one named input and one named output" }
        val imported = report.modelIndex?.findRowSchemas(form.schema, report.imports).orEmpty()
        require(imported.size == 1) { "foreign output schema must resolve uniquely in imports" }
        val index = requireNotNull(report.modelIndex)
        val recipeKeyTypes =
            model.keyAttributes.associate { key ->
                val parts = key.split('.')
                val name = parts.last()
                val entity = index.findEntities(parts[parts.lastIndex - 1], report.imports).singleOrNull()
                val spelling = entity?.let(index::entityAttributes)?.singleOrNull { it.first == name }?.second
                val type = spelling?.let { TtrpType.parse(it) }
                require(
                    type == TtrpType.Integer || type == TtrpType.Double,
                ) { "unsupported or unresolved recipe key type for `$key`" }
                name to requireNotNull(type)
            }
        val outColumns =
            imported.single().columns.map { c ->
                val type =
                    if (c.name in model.keyColumns && c.type in model.keyAttributes) {
                        recipeKeyTypes.getValue(c.name).canonical
                    } else {
                        c.type
                    }
                require(
                    type.lowercase() in setOf("int", "integer", "double"),
                ) { "unsupported foreign scalar `$type` for `${c.name}`" }
                EmitColumn(c.name, type)
            }
        require(outColumns.map { it.name }.distinct().size == outColumns.size) { "duplicate foreign output column" }
        require(
            model.keyColumns.all { key ->
                outColumns.any { it.name == key }
            },
        ) { "foreign output must carry every key" }
        // Validate the bounded decision ordering slice through the existing expression typer.
        // ParamRefs become synthetic typed columns only in this validation copy, never in emitted code.
        val parameterPrefix = "_ttrp_foreign_parameter_"
        val parameterColumns =
            model.parameterDecls.map { p ->
                Column(parameterPrefix + p.name, ParameterType.checked(p.type).bound())
            } + listOf(Column(parameterPrefix + RecipeStatements.AS_OF, TtrpType.Datetime)) +
                model.derivedParams.map { Column(parameterPrefix + it.name, TtrpType.Datetime) }
        val rowColumns =
            model.routeRow.orEmpty().mapNotNull { (name, type) -> type?.let { Column(name, it) } } + parameterColumns

        fun typingCopy(e: Expression): Expression =
            when (e) {
                is ParamRef -> ColumnRef(null, parameterPrefix + e.name, e.location)
                is FunctionCall -> e.copy(args = e.args.map(::typingCopy))
                is Cast -> e.copy(expr = typingCopy(e.expr))
                is CaseWhen ->
                    e.copy(
                        branches =
                            e.branches.map {
                                typingCopy(it.first) to typingCopy(it.second)
                            },
                        elseExpr = e.elseExpr?.let(::typingCopy),
                    )
                is AggregateCall -> e.copy(args = e.args.map(::typingCopy))
                is InList -> e.copy(expr = typingCopy(e.expr), items = e.items.map(::typingCopy))
                is IsNull -> e.copy(expr = typingCopy(e.expr))
                else -> e
            }
        val decision = containers.getValue(requireNotNull(model.decision))
        val expressions =
            decision.memberIds
                .mapNotNull(
                    graph.nodes::get,
                ).flatMap(NodeExpressions::of)
                .flatMap(NodeExpressions::walk)
        val ports = expressions.filterIsInstance<ColumnRef>().mapNotNull { it.port }.toSet() + ""
        val typedSchema = ports.associateWith { rowColumns }
        val typer = ExpressionTypechecker()
        for (call in expressions.filterIsInstance<FunctionCall>()) {
            if (call.function !in setOf(CatalogId.GT, CatalogId.GTE, CatalogId.LT, CatalogId.LTE)) continue
            val operands = call.args.map { typer.check(typingCopy(it), typedSchema) }
            require(
                operands.all {
                    it.type != null &&
                        it.diagnostics.none { d -> d.severity == org.tatrman.ttrp.diagnostics.Severity.ERROR }
                },
            ) {
                "a recipe with a foreign island numeric predicate operand type cannot be proven"
            }
            val kinds = operands.mapNotNull { it.type?.kind }
            require(!(TtrpType.Kind.STRING in kinds && TtrpType.Kind.NUMERIC in kinds)) {
                "a recipe with a foreign island numeric predicate compares text with numeric"
            }
        }
        val artifacts = sortedMapOf<String, String>()
        val scriptPath = "islands/${role.name}.${outputPorts.single().name}.py"
        artifacts[scriptPath] = script
        val materialized = linkedMapOf<PortRef, Pair<String, List<EmitColumn>>>()
        val statements = mutableListOf<RecipeStatement>()
        val steps = mutableListOf<JsonElement>()
        val visiting = mutableSetOf<String>()
        val done = mutableSetOf<String>()
        val masked = RecipeFingerprints.masked(graph, model.reasonNodes)

        fun schema(
            columns: List<EmitColumn>,
            strict: Boolean,
        ): JsonArray =
            JsonArray(
                columns.map { c ->
                    val logical =
                        when (c.type.lowercase()) {
                            "int", "integer" -> "integer"
                            "double" -> "double"
                            else -> c.type
                        }
                    val physical =
                        when (logical) {
                            "integer" -> "int64"
                            "double" -> "float64"
                            else -> if (strict) error("unsupported foreign scalar `${c.type}`") else logical
                        }
                    obj(
                        "name" to str(c.name),
                        "type" to str(logical),
                        "physical" to str(physical),
                        "nullable" to JsonPrimitive(c.name !in model.keyColumns),
                        "required" to JsonPrimitive(true),
                    )
                },
            )

        fun emit(container: Container) {
            if (container.id in done) return
            require(visiting.add(container.id)) { "cyclic foreign execution graph" }
            val feeds =
                graph.edges.filter {
                    it.kind == EdgeKind.DATA &&
                        it.to.nodeId == container.id &&
                        it.from.nodeId in graph.containers
                }
            feeds
                .sortedBy {
                    graph.containers.getValue(it.from.nodeId).label + "." + it.from.port
                }.forEach { emit(graph.containers.getValue(it.from.nodeId)) }
            if (container.id != owner.id && feeds.isNotEmpty()) {
                require(
                    container.memberIds.none {
                        it in graph.loadSources
                    },
                ) { "a recipe with a foreign island materialized SQL cannot read additional model objects" }
            }
            val inputs =
                feeds.sortedBy { it.to.port }.map { edge ->
                    val source = graph.containers.getValue(edge.from.nodeId)
                    val mat = materialized[edge.from] ?: error("untyped input ${source.label}.${edge.from.port}")
                    val fields = schema(mat.second, container.id == owner.id)
                    val path = "schemas/${source.label}.${edge.from.port}.json"
                    artifacts[path] = canonical(fields) + "\n"
                    obj(
                        "name" to str(edge.to.port),
                        "source" to obj("island" to str(source.label), "port" to str(edge.from.port)),
                        "relation" to str(mat.first),
                        "schema" to str(path),
                        "schemaSha256" to str(hash(artifacts.getValue(path))),
                    )
                }
            if (container.id == owner.id) {
                val incoming = materialized.getValue(feeds.single().from).second
                for (key in model.keyColumns) {
                    val inputType = incoming.singleOrNull { it.name == key }?.type?.let(TtrpType::parse)
                    val outputType = outColumns.singleOrNull { it.name == key }?.type?.let(TtrpType::parse)
                    require(inputType != null && inputType == outputType && inputType == recipeKeyTypes[key]) {
                        "foreign output key type for `$key` must retain the checked input/recipe key type"
                    }
                }
            }
            val outputs = mutableListOf<JsonElement>()
            val ports =
                container.declaredPorts.filter {
                    it.direction == PortDirection.OUT &&
                        it.kind == org.tatrman.ttrp.graph.model.PortKind.DATA &&
                        it.name != "rejects"
                }
            for (port in ports) {
                val columns: List<EmitColumn>
                val file: String
                val contents: String
                if (container.id == owner.id) {
                    columns = outColumns
                    file = scriptPath
                    contents = script
                } else {
                    val planner =
                        SqlTextPlanner(
                            masked,
                            bound,
                            SqlDialect.DUCKDB,
                            RecipeStatements.params(model, graph),
                            fragmentsAsMembers = true,
                            tier = SqlTier.ER,
                            dropSynthesized = true,
                            textKeys = true,
                            materialized = materialized,
                            omitReason = container.label == model.decision,
                            runsOn = SqlDialect.DUCKDB.takeIf { inputs.isNotEmpty() } ?: engineOf(bound, container),
                        )
                    val output = planner.emit(masked.containers.getValue(container.id), port.name)
                    columns = output.columns
                    file = "islands/${container.label}.${port.name}.sql"
                    contents =
                        output.sql + "\n"
                    statements +=
                        RecipeStatement(
                            container.label,
                            port.name,
                            output.sql,
                            columns,
                            output.params,
                            emptyList(),
                            planner.storage,
                        )
                }
                artifacts[file] = contents
                val relation = "_ttrp_mat_${container.label}_${port.name}"
                materialized[PortRef(container.id, port.name)] = relation to columns
                val path = "schemas/${container.label}.${port.name}.json"
                artifacts[path] = canonical(schema(columns, container.id == owner.id)) + "\n"
                outputs +=
                    obj(
                        "name" to str(port.name),
                        "relation" to str(relation),
                        "file" to str(file),
                        "sha256" to str(hash(contents)),
                        "schema" to str(path),
                        "schemaSha256" to str(hash(artifacts.getValue(path))),
                    )
            }
            steps +=
                obj(
                    "name" to str(container.label),
                    "kind" to
                        str(
                            if (container.id ==
                                owner.id
                            ) {
                                "python"
                            } else {
                                "sql"
                            },
                        ),
                    "engine" to
                        str(
                            if (container.id ==
                                owner.id
                            ) {
                                "python"
                            } else if (inputs.isEmpty()) {
                                container.target
                            } else {
                                "duckdb"
                            },
                        ),
                    "invocation" to
                        str(
                            if (container.id ==
                                owner.id
                            ) {
                                "polars-frame-map/1"
                            } else if (inputs.isEmpty()) {
                                "sql-text"
                            } else {
                                "materialized-sql"
                            },
                        ),
                    "schema" to
                        str(
                            if (container.id ==
                                owner.id
                            ) {
                                "frame"
                            } else if (inputs.isEmpty()) {
                                "er"
                            } else {
                                "db"
                            },
                        ),
                    "inputs" to JsonArray(inputs),
                    "outputs" to JsonArray(outputs),
                )
            visiting.remove(container.id)
            done += container.id
        }
        val roles =
            (
                listOfNotNull(model.candidates) +
                    model.contexts.map {
                        it.name
                    } + listOfNotNull(model.decision)
            ).distinct()
        roles.sorted().forEach { emit(containers.getValue(it)) }
        val execution =
            obj(
                "version" to JsonPrimitive(1),
                "abi" to str("polars-frame-map/1"),
                "grain" to str("per-candidate"),
                "key" to array(model.keyColumns),
                "steps" to JsonArray(steps),
            )
        val inner =
            obj(
                "graph" to str(NormalizedGraphJson.write(masked)),
                "key" to array(model.keyAttributes),
                "mode" to str(model.mode.spelling),
                "asOf" to str(model.asOf),
                "protocol" to str(model.protocol),
                "objectsRead" to array(directReads(requireNotNull(plan.graph))),
                "bindings" to str(hash(RecipeFingerprints.reads(plan, model, statements))),
                "execution" to execution,
            )
        val evidence = evidence(inner, execution)
        val values =
            "ttrp-recipe-values/1\n" +
                model.parameterDecls.sortedBy { it.name }.joinToString("") {
                    "${escape(it.name)}\t${escape(it.type ?: "")}\t${escape(
                        it.value ?: "",
                    )}\n"
                }
        val labels =
            "ttrp-recipe-labels/1\n" +
                model.routes.sortedBy { it.name }.joinToString(
                    "",
                ) { "${escape(it.name)}\t${escape(it.because ?: "")}\n" }
        return Compilation(
            statements,
            artifacts,
            execution,
            evidence,
            BundleFingerprints(
                text(evidence),
                hash(values),
                hash(labels),
            ),
        )
    }

    /** Every load of the recipe, an entity as `er.entity.<name>`, a table by its qname. */
    fun directReads(graph: TtrpGraph): List<String> =
        graph.nodes.values
            .filterIsInstance<Load>()
            .mapNotNull { graph.loadSources[it.id]?.objectQname }
            .map { if (it.startsWith("er.")) "er.entity.${it.substringAfterLast('.')}" else it }
            .distinct()
            .sorted()

    /** Executable manifest semantics; excludes separate values/labels, presentation and live-world copies. */
    fun semanticProjection(manifest: RunManifest): JsonObject {
        val root = RunManifest.JSON.encodeToJsonElement(RunManifest.serializer(), manifest).jsonObject
        val recipe = root.getValue("recipe").jsonObject
        val roles = recipe.getValue("roles").jsonObject
        val routes = roles.getValue("routes").jsonArray.map { JsonObject(it.jsonObject - "because") }
        // a shared context is approved on its own fingerprint, as a rule set is
        val contexts =
            roles.getValue("contexts").jsonArray.map { c ->
                val shared = c.jsonObject["shared"]?.jsonObject ?: return@map c
                JsonObject(c.jsonObject + ("shared" to JsonObject(shared - "fingerprint")))
            }
        val projectedRecipe =
            JsonObject(
                recipe.filterKeys {
                    it !in
                        setOf(
                            "fingerprints",
                            // the loads are in the evidence; what a query of the model reads is approved with the query
                            "objectsRead",
                            "foreignEvidence",
                            "tests",
                            "document",
                            "deployments",
                            "executors",
                            "decision",
                        )
                } +
                    mapOf(
                        "parameters" to
                            JsonArray(
                                recipe.getValue("parameters").jsonArray.map { JsonObject(it.jsonObject - "value") },
                            ),
                        "roles" to
                            JsonObject(roles + ("routes" to JsonArray(routes)) + ("contexts" to JsonArray(contexts))),
                    ),
            )
        return JsonObject((root - PIECES - "files") + ("recipe" to projectedRecipe))
    }

    /** Seal after assembly so the approved preimage covers the actual ports, types, key and action bindings. */
    fun seal(manifest: RunManifest): RunManifest {
        val recipe = requireNotNull(manifest.recipe)
        val original = requireNotNull(recipe.foreignEvidence)
        val inner =
            JsonObject(
                original.getValue("innerLogic").jsonObject + ("manifestSemantics" to semanticProjection(manifest)),
            )
        val evidence = evidence(inner, original.getValue("execution"))
        val fingerprints = recipe.fingerprints.copy(text = text(evidence))
        return manifest.copy(
            recipe = recipe.copy(fingerprints = fingerprints, foreignEvidence = evidence),
            fingerprints = fingerprints,
        )
    }

    /** Version 2 of the evidence: the logic and its digest. Version 1 also had the wiring and a writer. */
    fun evidence(
        inner: JsonObject,
        execution: JsonElement,
    ): JsonObject =
        obj(
            "version" to JsonPrimitive(EVIDENCE_VERSION),
            "innerLogic" to inner,
            "innerBase" to str(base(inner)),
            "execution" to execution,
        )

    fun base(inner: JsonObject): String = hash("ttrp-recipe-foreign-base/2\n" + canonical(inner) + "\n")

    fun text(evidence: JsonObject): String = hash("ttrp-recipe-text/7\n" + canonical(evidence) + "\n")

    const val EVIDENCE_VERSION = 2

    /** Of the common head: what is approved apart from the logic, or is the approval. */
    private val PIECES = setOf("fingerprints", "uses", "tests")

    private fun escape(s: String): String =
        buildString {
            s.forEach { c ->
                append(
                    when (c) {
                        '\\' -> "\\\\"
                        '\t' -> "\\t"
                        '\n' -> "\\n"
                        '|' -> "\\|"
                        ',' -> "\\,"
                        '=' -> "\\="
                        else -> c.toString()
                    },
                )
            }
        }
}
