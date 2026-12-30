// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttr.metadata.model.AutomationDuration
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.CallRetry
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.rules.RuleExpr
import org.tatrman.ttrp.rules.RuleType

/** How much of an LLM's answer a write may depend on: the header `llm:`. */
enum class LlmPolicy(
    val spelling: String,
) {
    /** Items of closed lists only. */
    CLOSED_STATIC_LIST("closed_static_list"),

    /** Templates too; a write that depends on one needs an approval. */
    CLOSED_LIST_WITH_PARAMS("closed_list_with_params"),
}

/** The classes of what an LLM can answer, weakest first. */
enum class Taint(
    val spelling: String,
) {
    NONE("none"),
    CLOSED("closed"),
    TEMPLATED("templated"),
    FREE("free"),
}

data class WorkflowSchema(
    val name: String,
    val columns: List<WorkflowColumn>,
)

data class WorkflowColumn(
    val name: String,
    val type: RuleType,
    val optional: Boolean = false,
)

/** A reference as a step writes it: a field of the request, a column of an earlier step's output, or a whole set. */
data class WorkflowRef(
    /** `request.block` · `blocks` · `blocks.block_id` · `total`. */
    val text: String,
    /** `request`, the step, or the item of the loop. */
    val source: String,
    /** Null for a whole set and for the value of a `let`. */
    val column: String?,
    /** The whole set; false for one value, also for the one value of a set. */
    val set: Boolean,
    /** Null for a set. */
    val type: RuleType?,
    val location: SourceLocation,
    /** It can be null when the step runs. */
    val mayBeMissing: Boolean = false,
    /** It can be null because a write answers it, and may not have been done. */
    val ofWrite: Boolean = false,
    /** What is known of the text it holds; null when nothing is. */
    val held: HeldText? = null,
)

/** A text of which more is known than its type: it is the answer to a field of [templates], or one of [constants]. */
data class HeldText(
    /** The template list; null when only constants are held. */
    val templates: String?,
    val constants: Set<String> = emptySet(),
) {
    operator fun plus(other: HeldText) = HeldText(templates ?: other.templates, constants + other.constants)

    /**
     * Whether the two can be the same text. The answer to a templated field is the whole object, so it begins with `{`,
     * or it is `unknown`.
     */
    fun mayBe(other: HeldText): Boolean =
        constants.any { it in other.constants } ||
            (templates != null && other.templates != null) ||
            (templates != null && other.constants.any(::isAnswer)) ||
            (other.templates != null && constants.any(::isAnswer))

    companion object {
        const val UNKNOWN = "unknown"

        private fun isAnswer(text: String) = text == UNKNOWN || text.startsWith("{")

        /** What a value holds that is one of [all]; null when nothing is known of one of them. */
        fun oneOf(all: List<HeldText?>): HeldText? =
            if (all.isEmpty() || null in all) null else all.filterNotNull().reduce(HeldText::plus)
    }
}

/** What the SQL of an expression calls [ref]: `:name` for a value, a relation of that name for a set. */
data class WorkflowInput(
    val name: String,
    val ref: WorkflowRef,
    /** A set's columns. */
    val columns: Map<String, RuleType>? = null,
)

data class WorkflowExpr(
    val expr: RuleExpr,
    val inputs: List<WorkflowInput>,
)

sealed interface CheckedStep {
    val location: SourceLocation

    /** A step that has a name, and with it an address in the run. */
    sealed interface Named : CheckedStep {
        val name: String

        /** The step's address in its workflow: the loops around it and its name; a branch is no part of it. */
        val path: String
    }

    data class Call(
        override val name: String,
        override val path: String,
        val operation: AutomationOperation,
        val args: Map<String, WorkflowRef>,
        /** What the operation is asked with, the parameters the service itself writes included. */
        val request: WorkflowSchema?,
        val out: WorkflowSchema,
        /** The answer is a set. */
        val set: Boolean,
        /** The values in force: the step's own, else its operation's; null leaves them to the service. */
        val timeout: AutomationDuration?,
        val retry: CallRetry?,
        override val location: SourceLocation,
    ) : Named {
        val writes: Boolean get() = operation.write != false

        /** It may be sent again after an attempt whose outcome is not known. */
        val retryable: Boolean get() = !writes || (operation.idempotency != null && retry != CallRetry.None)
    }

    data class Decide(
        override val name: String,
        override val path: String,
        val recipe: TtrpPipeline.PlanResult,
        val key: Map<String, WorkflowRef>,
        val given: Map<String, WorkflowRef>,
        val out: WorkflowSchema,
        val set: Boolean,
        override val location: SourceLocation,
    ) : Named

    data class Do(
        override val name: String,
        override val path: String,
        val workflow: CheckedWorkflow,
        val args: Map<String, WorkflowRef>,
        override val location: SourceLocation,
    ) : Named

    data class ForEach(
        override val name: String,
        override val path: String,
        val over: WorkflowRef,
        val item: String,
        val steps: List<CheckedStep>,
        override val location: SourceLocation,
    ) : Named

    data class Let(
        override val name: String,
        override val path: String,
        val value: WorkflowExpr,
        override val location: SourceLocation,
    ) : Named

    /** An `if` or a `switch`: the branch whose value [on] has is taken, else the last one. */
    data class Choice(
        override val name: String,
        override val path: String,
        val isSwitch: Boolean,
        val on: WorkflowExpr,
        val branches: List<WorkflowBranch>,
        override val location: SourceLocation,
    ) : Named

    data class Return(
        val value: Map<String, WorkflowRef>,
        override val location: SourceLocation,
    ) : CheckedStep

    data class Fail(
        val message: String,
        override val location: SourceLocation,
    ) : CheckedStep
}

data class WorkflowBranch(
    /** Null for the `else`. */
    val value: RuleExpr.Const?,
    val name: String,
    val steps: List<CheckedStep>,
)

/** A workflow every check passed. */
data class CheckedWorkflow(
    val name: String,
    val decl: WorkflowDecl,
    val request: WorkflowSchema,
    val result: WorkflowSchema,
    val llm: LlmPolicy,
    val steps: List<CheckedStep>,
    /** The class of LLM value each `call` depends on, by its path. */
    val taints: Map<String, Taint> = emptyMap(),
) {
    val allSteps: List<CheckedStep> get() = steps.flatMap { inner(it) }

    /** A write of its own, or one of a workflow it runs. */
    val writes: Boolean
        get() =
            allSteps.any {
                (it is CheckedStep.Call && it.writes) || (it is CheckedStep.Do && it.workflow.writes)
            }

    fun needsApproval(call: CheckedStep.Call): Boolean =
        call.writes && llm == LlmPolicy.CLOSED_LIST_WITH_PARAMS && taints[call.path] == Taint.TEMPLATED

    private fun inner(s: CheckedStep): List<CheckedStep> =
        listOf(s) +
            when (s) {
                is CheckedStep.ForEach -> s.steps.flatMap { inner(it) }
                is CheckedStep.Choice -> s.branches.flatMap { b -> b.steps.flatMap { inner(it) } }
                else -> emptyList()
            }
}
