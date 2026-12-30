// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.model

import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.semantics.AutomationValidator

// Grammar 0.23 — what a workflow calls (operations, LLM calls and the lists those answer from) and the world members
// that put a workflow to work (clients, deployments, grants). The automation objects read leniently, as the others of
// their tier do; the world members load fail-closed, each a type of its own, so a reader of programs never sees one.

/** `retry:` as written; absent means the service's default. */
sealed interface CallRetry {
    /** `none` — sent once, never again. */
    data object None : CallRetry

    /** A number of sends. */
    data class Sends(
        val count: Int,
    ) : CallRetry
}

/** What one code of `returns:` means. */
sealed interface OperationReturn {
    data object Done : OperationReturn

    data class Refused(
        val reason: String,
    ) : OperationReturn
}

/** `mode: async`: the target accepts the request now and the outcome comes later. */
data class OperationAsync(
    /** The codes of the first answer that mean "accepted". */
    val accepted: List<String> = emptyList(),
    /** The field of the first answer that holds the target's reference of the job. */
    val reference: String? = null,
    /** `callback` or `poll`. */
    val completion: String? = null,
    val completionTimeout: AutomationDuration? = null,
    /** `callback`: the parameter that takes the address to report to, and the client that must report. */
    val completionToken: String? = null,
    val completionClient: String? = null,
    /** `poll`: the read operation that is asked, and how often. */
    val status: String? = null,
    val pollEvery: AutomationDuration? = null,
)

/** The request of an `http` operation. */
data class OperationHttp(
    val method: String? = null,
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    /** The `def schema` sent as JSON. */
    val body: String? = null,
    val credential: String? = null,
)

/** `def operation <n> { kind, write, request, response, … }` — what a workflow's `call` names. */
data class AutomationOperation(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    override val label: LocalizedText = LocalizedText.EMPTY,
    override val properties: List<Pair<String, AutoValue>> = emptyList(),
    override val sourceLocation: SourceLocation? = null,
    /** `procedure · query · golem · llm · http`. */
    val operationKind: String? = null,
    /** Whether it writes; null when it is not said and the kind does not say it (a `procedure`, an `http`). */
    val write: Boolean? = null,
    /** The request / response `def schema` names. */
    val request: String? = null,
    val response: String? = null,
    val timeout: AutomationDuration? = null,
    val retry: CallRetry? = null,
    /** `procedure`: the connection, the schema-qualified name, where the code is read, what a raised error means. */
    val connection: String? = null,
    val procedure: String? = null,
    val code: String? = null,
    val onError: String? = null,
    /** The parameter (or header) that takes the key of a write; null for `none` and when absent. */
    val idempotency: String? = null,
    /** Return code (or HTTP status) → what it means, in authored order. */
    val returns: Map<String, OperationReturn> = emptyMap(),
    /** `query`: a `def query`. */
    val query: String? = null,
    /** `llm`: a `def llm_call`. */
    val llmCall: String? = null,
    /** Present for `mode: async`. */
    val async: OperationAsync? = null,
    /** Present for `kind: http`. */
    val http: OperationHttp? = null,
    /** `golem`: the agent that is asked, and the question with its `{slot}`s, each a column of the request. */
    val agent: String? = null,
    val question: String? = null,
) : AutomationObject {
    override val kind: String = "operation"
}

/** The class of one field an LLM call answers. */
sealed interface LlmFieldClass {
    /** An item of a `def closed_list`, or `unknown`. */
    data class ClosedList(
        val name: String,
    ) : LlmFieldClass

    /** An item of a `def template_list` with its parameters. */
    data class TemplateList(
        val name: String,
    ) : LlmFieldClass

    data object FreeText : LlmFieldClass
}

/** `returns:` of an LLM call: one value or [rows], each with these fields. */
data class LlmReturns(
    val rows: Boolean,
    val fields: Map<String, LlmFieldClass>,
)

/** `def llm_call <n> { model, prompt, params, returns, timeout, retry }`. */
data class AutomationLlmCall(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    override val label: LocalizedText = LocalizedText.EMPTY,
    override val properties: List<Pair<String, AutoValue>> = emptyList(),
    override val sourceLocation: SourceLocation? = null,
    /** The gateway's name of the model. */
    val model: String? = null,
    /** The template, its parameters written `{name}`. */
    val prompt: String? = null,
    /** Parameter → type, in authored order. */
    val params: Map<String, String> = emptyMap(),
    val returns: LlmReturns? = null,
    val timeout: AutomationDuration? = null,
    val retry: CallRetry? = null,
) : AutomationObject {
    override val kind: String = "llm_call"
}

/** One item of a closed or a template list; [params] (name → type) only in a template list. */
data class AutomationListItem(
    val name: String,
    val description: String = "",
    val params: Map<String, String> = emptyMap(),
)

/** `def closed_list <n> { items }`. `unknown` is always a member and never among [items]. */
data class AutomationClosedList(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    override val label: LocalizedText = LocalizedText.EMPTY,
    override val properties: List<Pair<String, AutoValue>> = emptyList(),
    override val sourceLocation: SourceLocation? = null,
    val items: List<AutomationListItem> = emptyList(),
) : AutomationObject {
    override val kind: String = "closed_list"
}

/** `def template_list <n> { items }` — each item a template with typed parameters. */
data class AutomationTemplateList(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    override val label: LocalizedText = LocalizedText.EMPTY,
    override val properties: List<Pair<String, AutoValue>> = emptyList(),
    override val sourceLocation: SourceLocation? = null,
    val items: List<AutomationListItem> = emptyList(),
) : AutomationObject {
    override val kind: String = "template_list"

    /** The first parameter of a type that no template takes, `<template>.<parameter>` and its type; null for none. */
    fun wrongParameter(): Pair<String, String>? {
        val templates = (properties.firstOrNull { it.first == "items" }?.second as? AutoValue.Obj)?.entries.orEmpty()
        return templates
            .flatMap { t ->
                val params = (t.value as? AutoValue.Obj)?.get("params") as? AutoValue.Obj
                params?.entries.orEmpty().map { "${t.key}.${it.key}" to AutomationValidator.render(it.value) }
            }.firstOrNull { it.second !in AutomationValidator.TEMPLATE_PARAMETER_TYPES }
    }
}

/**
 * `def client <n> { keycloak_client, delivery, … }` — an application that asks for runs. Loaded FAIL-CLOSED: one
 * without a readable `keycloak_client:` or `delivery:`, or with a malformed `may_impersonate:`, `user_roles:` or
 * `callback_addresses:`, is not loaded (a load error says so): what narrows a client never reads as absent.
 */
data class WorldClient(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    /** The client id in the realm. */
    val keycloakClient: String,
    /** `poll` or `callback`. */
    val delivery: String,
    /** `webhook` or `camunda7_message`. */
    val callbackFormat: String? = null,
    val callbackAddresses: List<String> = emptyList(),
    /** The credential's env var name, as written. */
    val callbackCredential: String? = null,
    val callbackMessage: String? = null,
    /** `process_instance` or `business_key`. */
    val correlateBy: String? = null,
    val mayImpersonate: Boolean = false,
    /** The roles of which a user must hold one; null when the client names none. */
    val userRoles: List<String>? = null,
    val properties: List<Pair<String, AutoValue>> = emptyList(),
    val sourceLocation: SourceLocation? = null,
) : ModelObject {
    override val kind: String = "client"
}

/** Whom a run of a workflow runs as. */
sealed interface WorkflowRunAs {
    data class Identity(
        val name: String,
    ) : WorkflowRunAs

    /** The user the client names. */
    data object OnBehalfOf : WorkflowRunAs

    data object Caller : WorkflowRunAs

    data object Author : WorkflowRunAs
}

/**
 * `def deployment <n> { workflow | recipe, run_as, … }`. Loaded FAIL-CLOSED: anything but exactly one readable
 * `workflow:` or `recipe:`, a missing or malformed `run_as:`, a non-boolean flag, a `user:` beside anything but a named identity, or a malformed `user:`, `deadline:`, `review:` or
 * `target:` drops it (a load error says so).
 */
data class WorkflowDeployment(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    /** The workflow that is deployed; null for the deployment of a [recipe]. */
    val workflow: String?,
    val runAs: WorkflowRunAs,
    /** An executor of the world; null when it is not written, for a workflow has one place to run. */
    val target: String? = null,
    /** `user: gates_writes` — a request may carry a user, whose rights gate the writes of [runAs]. */
    val userGatesWrites: Boolean = false,
    /** The one deadline of a run. */
    val deadline: AutomationDuration? = null,
    /** Route → the parameter that holds the share of its rows a person reviews. */
    val review: Map<String, String> = emptyMap(),
    val dryRun: Boolean = false,
    val enabled: Boolean = true,
    val properties: List<Pair<String, AutoValue>> = emptyList(),
    val sourceLocation: SourceLocation? = null,
    /** The recipe that is asked for by itself; null for the deployment of a [workflow]. One of the two is set. */
    val recipe: String? = null,
) : ModelObject {
    override val kind: String = "deployment"
}

/** What a grant of the workflow generation names. */
enum class GrantObject { WORKFLOW, RECIPE }

/**
 * `def grant { who, workflow | recipe, as }`. Loaded FAIL-CLOSED, as [WorldGrant] is; [name] is null only when the
 * object was written `*` (or `"*"`).
 */
data class WorkflowGrant(
    override val internalId: String,
    override val qname: QualifiedName,
    override val description: String = "",
    override val descriptionLocalized: LocalizedText = LocalizedText.EMPTY,
    override val tags: List<String> = emptyList(),
    override val sourceFile: String = "",
    override val binding: Binding = Binding.BoundReal,
    val who: GrantWho,
    val on: GrantObject,
    val name: String?,
    /** The `run_as` of the deployments it opens. */
    val runAs: WorkflowRunAs,
    val sourceLocation: SourceLocation? = null,
) : ModelObject {
    override val kind: String = "grant"
}
