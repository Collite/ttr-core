// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.spi

/**
 * What the process of a workflow is generated from: the names of its steps, their branches, their order and which calls
 * wait for a completion. Never a value, a schema or SQL: those are in the manifest.
 */
data class WorkflowEmitRequest(
    /** The workflow's name, which its file has too. */
    val name: String,
    /** The id of its process. */
    val processKey: String,
    val steps: List<WorkflowNode>,
)

/** A step, or an end the workflow states. [name] is the id its element has; no two in one workflow are the same. */
sealed interface WorkflowNode {
    val name: String

    /** What the service performs in one go: a call, a decision, an expression. */
    data class Task(
        override val name: String,
        /** The target answers later, and the step is over when its completion has come. */
        val waits: Boolean = false,
    ) : WorkflowNode

    /** An `if` or a `switch`: the branch the service names is taken, and [otherwise] when it is none of [branches]. */
    data class Choice(
        override val name: String,
        val branches: List<WorkflowNodeBranch>,
        val otherwise: List<WorkflowNode>,
    ) : WorkflowNode

    /** Each round runs [steps] as a process of its own, [processKey]. */
    data class Loop(
        override val name: String,
        val processKey: String,
        val steps: List<WorkflowNode>,
    ) : WorkflowNode

    /** Runs another workflow. Which one is no part of this request: the service answers it from the manifest. */
    data class Do(
        override val name: String,
    ) : WorkflowNode

    data class Return(
        override val name: String,
    ) : WorkflowNode

    data class Fail(
        override val name: String,
    ) : WorkflowNode
}

data class WorkflowNodeBranch(
    val name: String,
    val steps: List<WorkflowNode>,
)
