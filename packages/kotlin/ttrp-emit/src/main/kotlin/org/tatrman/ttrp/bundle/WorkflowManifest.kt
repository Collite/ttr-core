// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The `workflow` object of a bundle of `kind: workflow`: what a run is asked, what it answers, and its steps. */
@Serializable
data class WorkflowManifest(
    /** The JSON schema of a request. */
    val request: JsonObject,
    /** The JSON schema of a result. */
    val result: JsonObject,
    /** `closed_static_list` · `closed_list_with_params`. */
    val llm: String,
    val bpmn: WorkflowBpmn,
    val steps: List<WorkflowStepEntry>,
)

/** The file with the process of the workflow, and of its loops. */
@Serializable
data class WorkflowBpmn(
    val file: String,
    val sha256: String,
    /** What the file and the service that runs it agree on. */
    val binding: Int,
    /** The id of the workflow's process. */
    val processKey: String,
)

/** The workflow a `do` runs. Its process is named here and not in the caller's file. */
@Serializable
data class WorkflowCalled(
    val name: String,
    val fingerprint: String,
    val processKey: String,
)

/** One step. [kind] says which of the fields it has; the others are left out. */
@Serializable
data class WorkflowStepEntry(
    /** `call` · `decide` · `do` · `for_each` · `let` · `if` · `switch` · `return` · `fail`. */
    val kind: String,
    val name: String? = null,
    /** The step's address in the run: the loops around it and its name; a branch is no part of it. */
    val path: String? = null,
    /** `return`, `fail`: its end event in the process. */
    val id: String? = null,
    /** `call`: the `def operation`. */
    val operation: String? = null,
    val write: Boolean? = null,
    /** It may be sent again after an attempt whose outcome is not known. */
    val retryable: Boolean? = null,
    val recipe: NamedFingerprint? = null,
    val workflow: WorkflowCalled? = null,
    /** `decide`: key attribute → reference; empty when the recipe is asked for every candidate. */
    val key: Map<String, String>? = null,
    /** `decide`: `given` context → reference to a set. */
    val given: Map<String, String>? = null,
    /** `for_each`: the reference to the set, and the name a round calls its row. */
    val over: String? = null,
    val item: String? = null,
    /** `for_each`: the id of the process of a round. */
    val bodyProcessKey: String? = null,
    /** SQL over the inputs of [input]: a value is the parameter `:<name>`, a set a relation of that name. */
    val expr: String? = null,
    @SerialName("in") val input: Map<String, WorkflowInputEntry>? = null,
    /** The JSON schema of what it answers; of a `call` and a `decide`, `{ schema, set }`. */
    @SerialName("out") val output: JsonObject? = null,
    val timeout: WorkflowDuration? = null,
    /** `none`, or the number of sends. */
    val retry: JsonPrimitive? = null,
    /** `none` · `required`. */
    val approval: String? = null,
    /** `none` · `closed` · `templated` · `free`: the strongest class of LLM value it depends on. */
    val taint: String? = null,
    /** `sync` · `async`. */
    val mode: String? = null,
    val branches: List<WorkflowBranchEntry>? = null,
    /** `for_each`: the steps of a round. */
    val steps: List<WorkflowStepEntry>? = null,
    /** `return`: field of the result → reference. */
    val value: Map<String, String>? = null,
    val message: String? = null,
)

@Serializable
data class WorkflowInputEntry(
    /** `request.<field>` · `<step>` · `<step>.<column>` · `<item>.<column>`. */
    val ref: String,
    /** The whole set; false for one value. */
    val set: Boolean,
)

@Serializable
data class WorkflowBranchEntry(
    /** The value of the step's expression that takes this branch, or `"else"`. */
    val value: JsonElement,
    val branch: String,
    val steps: List<WorkflowStepEntry>,
)

@Serializable
data class WorkflowDuration(
    val amount: JsonPrimitive,
    val unit: String,
)
