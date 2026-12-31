// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.ttr.metadata.model.AutomationDuration
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationSchema
import org.tatrman.ttr.metadata.model.CallRetry
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttrp.bundle.NamedFingerprint
import org.tatrman.ttrp.bundle.RecipeFingerprints
import org.tatrman.ttrp.bundle.UsedPiece
import org.tatrman.ttrp.bundle.WorkflowBpmn
import org.tatrman.ttrp.bundle.WorkflowBranchEntry
import org.tatrman.ttrp.bundle.WorkflowCalled
import org.tatrman.ttrp.bundle.WorkflowDuration
import org.tatrman.ttrp.bundle.WorkflowInputEntry
import org.tatrman.ttrp.bundle.WorkflowManifest
import org.tatrman.ttrp.bundle.WorkflowStepEntry
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.emit.spi.TtrEmitPlugin
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.graph.workflow.CheckedWorkflow
import org.tatrman.ttrp.graph.workflow.WorkflowExpr
import org.tatrman.ttrp.graph.workflow.WorkflowRef
import org.tatrman.ttrp.graph.workflow.WorkflowSchema
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.CheckedInput
import org.tatrman.ttrp.rules.RuleExpr
import org.tatrman.ttrp.rules.RuleType
import org.tatrman.ttrp.workflow.WorkflowText

/**
 * A checked workflow as its manifest records it, with the pieces it names. [recipe] answers the fingerprint a recipe is
 * approved on, and [plugin] writes the processes.
 */
class WorkflowPieces(
    private val index: ModelIndex,
    private val plugin: TtrEmitPlugin,
    private val recipe: (TtrpPipeline.PlanResult) -> String,
) {
    private val automation = AutomationSchema(index.automationAll().associateBy { it.qname })
    private val recipes = mutableMapOf<String, String>()
    private val processes = mutableMapOf<String, WorkflowProcess>()

    fun manifest(w: CheckedWorkflow): WorkflowManifest =
        WorkflowManifest(record(w.request), record(w.result), w.llm.spelling, bpmn(process(w)), steps(w, w.steps))

    /** The process of [w] or of a workflow it runs; a project has one workflow of a name. */
    fun process(w: CheckedWorkflow): WorkflowProcess = processes.getOrPut(w.name) { WorkflowProcess.of(w, plugin) }

    private fun bpmn(p: WorkflowProcess) = WorkflowBpmn(p.path, p.sha256, WorkflowProcess.BINDING, p.key)

    /**
     * What a workflow is approved on:
     *
     * - **text** — `sha256` over `ttrp-workflow-text/1`, its canonical text and the columns of its request and result;
     * - **values** — over `ttrp-workflow-values/1` and, by name, each operation it calls: the fingerprint of its
     *   definition with what that names, and the columns of the schemas it is asked and answered with;
     * - **labels** — over `ttrp-workflow-labels/1`: a workflow has no text that only explains.
     *
     * Each part ends with a newline. A recipe or a workflow it names moves none of them: `uses` holds theirs.
     */
    fun fingerprints(w: CheckedWorkflow): RecipeFingerprints {
        val text =
            listOf("ttrp-workflow-text/1", WorkflowText.render(w.decl), columns(w.request), columns(w.result))
        val values =
            listOf("ttrp-workflow-values/1") +
                w.calls().sortedBy { it.operation.qname.name }.distinctBy { it.operation.qname }.map { c ->
                    val schemas = listOfNotNull(c.request, c.out).joinToString(" ") { columns(it) }
                    "${c.operation.qname.name} ${print(c.operation)} $schemas"
                }
        return RecipeFingerprints(sha256(text), sha256(values), sha256(listOf("ttrp-workflow-labels/1")))
    }

    fun uses(w: CheckedWorkflow): List<UsedPiece> =
        w.allSteps
            .flatMap { s ->
                when (s) {
                    is CheckedStep.Call -> operation(s.operation)
                    is CheckedStep.Decide -> listOf(UsedPiece("recipe", s.recipeName, fingerprint(s)))
                    is CheckedStep.Do ->
                        listOf(UsedPiece("workflow", s.workflow.name, fingerprints(s.workflow).text))
                    else -> emptyList()
                }
            }.distinct()
            .sortedWith(compareBy({ it.kind }, { it.name }))

    /** The LLM calls that the steps of [w] ask; those of its recipes and of the workflows it runs are theirs. */
    fun llmCalls(w: CheckedWorkflow): List<AutomationLlmCall> =
        w.allSteps
            .filterIsInstance<CheckedStep.Call>()
            .mapNotNull { s -> s.operation.llmCall?.let { named<AutomationLlmCall>("llm_call", it, s.operation) } }
            .distinctBy { it.qname }

    private fun print(o: AutomationOperation) = AutomationFingerprints.operation(o, index.snapshot.model)

    private fun operation(o: AutomationOperation): List<UsedPiece> {
        val own = UsedPiece("operation", o.qname.name, print(o))
        val call = o.llmCall?.let { named<AutomationLlmCall>("llm_call", it, o) } ?: return listOf(own)
        val lists =
            call.returns?.fields?.values.orEmpty().mapNotNull {
                when (it) {
                    is LlmFieldClass.ClosedList -> named<AutomationObject>("closed_list", it.name, call)
                    is LlmFieldClass.TemplateList -> named<AutomationObject>("template_list", it.name, call)
                    LlmFieldClass.FreeText -> null
                }
            }
        return listOf(own, UsedPiece("llm_call", call.qname.name, AutomationFingerprints.llmCall(call, automation))) +
            lists.map { UsedPiece(it.kind, it.qname.name, AutomationFingerprints.list(it)) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : AutomationObject> named(
        kind: String,
        name: String,
        near: AutomationObject,
    ): T {
        val found = automation.objects.values.filter { it.kind == kind && it.qname.name == name }
        val one = found.firstOrNull { it.qname.`package` == near.qname.`package` } ?: found.firstOrNull()
        return requireNotNull(one) {
            "the ${near.kind} `${near.qname.name}` names the $kind `$name`, which the model does not have"
        } as T
    }

    private fun steps(
        w: CheckedWorkflow,
        steps: List<CheckedStep>,
    ): List<WorkflowStepEntry> = steps.map { step(w, it) }

    private fun step(
        w: CheckedWorkflow,
        s: CheckedStep,
    ): WorkflowStepEntry =
        when (s) {
            is CheckedStep.Call ->
                WorkflowStepEntry(
                    "call",
                    s.name,
                    s.path,
                    operation = s.operation.qname.name,
                    write = s.writes,
                    retryable = s.retryable,
                    input = args(s.args),
                    output = answer(s.out, s.set),
                    timeout = s.timeout?.let(::duration),
                    retry = s.retry?.let(::retry),
                    approval = if (w.needsApproval(s)) "required" else "none",
                    taint = w.taints.getValue(s.path).spelling,
                    mode = if (s.operation.async == null) "sync" else "async",
                )
            is CheckedStep.Decide ->
                WorkflowStepEntry(
                    "decide",
                    s.name,
                    s.path,
                    recipe = NamedFingerprint(s.recipeName, fingerprint(s)),
                    key = s.key.mapValues { it.value.text },
                    given = s.given.mapValues { it.value.text },
                    output = answer(s.out, s.set),
                )
            is CheckedStep.Do ->
                WorkflowStepEntry(
                    "do",
                    s.name,
                    s.path,
                    workflow =
                        WorkflowCalled(s.workflow.name, fingerprints(s.workflow).text, process(s.workflow).key),
                    input = args(s.args),
                    output = record(s.workflow.result),
                )
            is CheckedStep.ForEach ->
                WorkflowStepEntry(
                    "for_each",
                    s.name,
                    s.path,
                    over = s.over.text,
                    item = s.item,
                    bodyProcessKey = WorkflowProcess.bodyKey(process(w).key, s),
                    steps = steps(w, s.steps),
                )
            is CheckedStep.Let ->
                WorkflowStepEntry(
                    "let",
                    s.name,
                    s.path,
                    expr = sql(s.value),
                    input = inputs(s.value),
                    output = JsonObject(scalar(s.value.expr.type ?: RuleType.TEXT)),
                )
            is CheckedStep.Choice ->
                WorkflowStepEntry(
                    if (s.isSwitch) "switch" else "if",
                    s.name,
                    s.path,
                    expr = sql(s.on),
                    input = inputs(s.on),
                    branches =
                        s.branches.map { b ->
                            WorkflowBranchEntry(b.value?.let(::constant) ?: ELSE, b.name, steps(w, b.steps))
                        },
                )
            is CheckedStep.Return ->
                WorkflowStepEntry("return", id = process(w).end(s), value = s.value.mapValues { it.value.text })
            is CheckedStep.Fail -> WorkflowStepEntry("fail", id = process(w).end(s), message = s.message)
        }

    private fun CheckedWorkflow.calls() = allSteps.filterIsInstance<CheckedStep.Call>()

    private val CheckedStep.Decide.recipeName get() = requireNotNull(recipe.recipe).name

    private fun fingerprint(s: CheckedStep.Decide) = recipes.getOrPut(s.recipeName) { recipe(s.recipe) }

    /** What a step answers that may answer several rows. */
    private fun answer(
        out: WorkflowSchema,
        set: Boolean,
    ) = buildJsonObject {
        put("schema", record(out))
        put("set", set)
    }

    private fun args(args: Map<String, WorkflowRef>) = args.mapValues { (_, r) -> WorkflowInputEntry(r.text, r.set) }

    private fun inputs(e: WorkflowExpr) = e.inputs.associate { it.name to WorkflowInputEntry(it.ref.text, it.ref.set) }

    private fun sql(e: WorkflowExpr) =
        RuleSetSql.scalar(e.expr, e.inputs.map { CheckedInput(it.name, it.columns, it.ref.type) })

    private fun constant(c: RuleExpr.Const): JsonElement {
        val text = c.text ?: return JsonNull
        return when (c.type?.column?.kind) {
            ColumnType.Kind.BOOL -> JsonPrimitive(text.toBoolean())
            ColumnType.Kind.BIGINT -> JsonPrimitive(text.toLong())
            ColumnType.Kind.DECIMAL, ColumnType.Kind.FLOAT -> JsonPrimitive(text.toBigDecimal())
            else -> JsonPrimitive(text)
        }
    }

    private fun duration(d: AutomationDuration): WorkflowDuration {
        val whole = d.amount.toLong()
        val amount = if (whole.toDouble() == d.amount) JsonPrimitive(whole) else JsonPrimitive(d.amount)
        return WorkflowDuration(amount, d.unit)
    }

    private fun retry(r: CallRetry): JsonPrimitive =
        when (r) {
            CallRetry.None -> JsonPrimitive("none")
            is CallRetry.Sends -> JsonPrimitive(r.count)
        }

    companion object {
        private val ELSE = JsonPrimitive("else")

        private fun sha256(lines: List<String>) = AutomationFingerprints.sha256(lines.joinToString("") { "$it\n" })

        private fun columns(s: WorkflowSchema) =
            "schema ${s.name} { " +
                s.columns.joinToString(", ") { "${it.name}: ${it.type}${if (it.optional) " optional" else ""}" } + " }"

        /** An object with the columns of [s]; an optional one may be null or absent. */
        private fun record(s: WorkflowSchema): JsonObject =
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", JsonArray(s.columns.filterNot { it.optional }.map { JsonPrimitive(it.name) }))
                put(
                    "properties",
                    JsonObject(
                        s.columns.associate { c ->
                            val of = scalar(c.type)
                            val type = of.getValue("type")
                            c.name to
                                JsonObject(
                                    if (c.optional) {
                                        of + ("type" to JsonArray(listOf(type, JsonPrimitive("null"))))
                                    } else {
                                        of
                                    },
                                )
                        },
                    ),
                )
            }

        /** The type of one value. A decimal says how many digits it has, in all and after the point: a number without is a float. */
        private fun scalar(t: RuleType): Map<String, JsonElement> =
            when (t.column.kind) {
                ColumnType.Kind.BIGINT -> mapOf("type" to JsonPrimitive("integer"))
                ColumnType.Kind.DECIMAL ->
                    mapOf(
                        "type" to JsonPrimitive("number"),
                        "precision" to JsonPrimitive(t.column.precision),
                        "scale" to JsonPrimitive(t.column.scale),
                    )
                ColumnType.Kind.FLOAT -> mapOf("type" to JsonPrimitive("number"))
                ColumnType.Kind.BOOL -> mapOf("type" to JsonPrimitive("boolean"))
                ColumnType.Kind.DATE -> formatted("date")
                ColumnType.Kind.TIMESTAMP -> formatted("date-time")
                else -> mapOf("type" to JsonPrimitive("string"))
            }

        private fun formatted(format: String) =
            mapOf("type" to JsonPrimitive("string"), "format" to JsonPrimitive(format))
    }
}
