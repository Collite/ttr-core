// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.ast

import org.tatrman.ttrp.expr.Expression

/**
 * `workflow <name> { … }` (TTRP 0.10) — steps in the order they run. A step names the earlier ones it reads, and each
 * name is written once, so the text says by itself what depends on what.
 */
data class WorkflowDecl(
    val name: String,
    val nameLocation: SourceLocation,
    /** As written, so the checker can say that one is written twice or not at all. */
    val headers: List<WorkflowHeader>,
    val steps: List<WorkflowStep>,
    override val location: SourceLocation,
    override val leadingTrivia: List<Trivia> = emptyList(),
    override val trailingTrivia: List<Trivia> = emptyList(),
) : Statement {
    fun header(kind: WorkflowHeaderKind): Name? = headers.firstOrNull { it.kind == kind }?.value

    /** Every step, those inside a branch or a loop too, in the order they are written. */
    val allSteps: List<WorkflowStep> get() = steps.flatMap { it.withInner() }
}

enum class WorkflowHeaderKind(
    val spelling: String,
) {
    /** The `def schema` of what the workflow is asked. */
    REQUEST("request"),

    /** The `def schema` of what it answers. */
    RESULT("result"),

    /** What a write may depend on of an LLM's answer. */
    LLM("llm"),
}

data class WorkflowHeader(
    val kind: WorkflowHeaderKind,
    val value: Name,
    override val location: SourceLocation,
) : TtrpNode

sealed interface WorkflowStep : TtrpNode {
    /** Null for a `return`, a `fail`, and an `if`, a `switch` or a loop without a written name. */
    val name: Name?

    /** The blocks of steps inside this one. */
    val blocks: List<List<WorkflowStep>> get() = emptyList()

    fun withInner(): List<WorkflowStep> = listOf(this) + blocks.flatten().flatMap { it.withInner() }

    /** `<name> := call | decide | do <target>(<argument>: <reference>, …)`, and after it `{ <setting>: <value>, … }`. */
    data class Invoke(
        override val name: Name,
        val kind: InvokeKind,
        val target: Name,
        val args: List<RuleSetArg>,
        val settings: List<StepSetting>,
        override val location: SourceLocation,
    ) : WorkflowStep

    /** `let <name> := <expression>`. */
    data class Let(
        override val name: Name,
        val value: Expression,
        override val location: SourceLocation,
    ) : WorkflowStep

    data class If(
        override val name: Name?,
        val condition: Expression,
        val then: List<WorkflowStep>,
        /** Null when no `else` is written. `else if` is an [If] alone in here. */
        val otherwise: List<WorkflowStep>?,
        override val location: SourceLocation,
    ) : WorkflowStep {
        override val blocks get() = listOfNotNull(then, otherwise)
    }

    data class Switch(
        override val name: Name?,
        val value: Expression,
        val cases: List<WorkflowCase>,
        val otherwise: List<WorkflowStep>?,
        override val location: SourceLocation,
    ) : WorkflowStep {
        override val blocks get() = cases.map { it.steps } + listOfNotNull(otherwise)
    }

    /** `for each <item> in <reference> { … }`, one round after another. */
    data class ForEach(
        override val name: Name?,
        val item: Name,
        val over: DottedRef,
        val steps: List<WorkflowStep>,
        override val location: SourceLocation,
    ) : WorkflowStep {
        override val blocks get() = listOf(steps)
    }

    /** `return { <field>: <reference>, … }`. */
    data class Return(
        val fields: List<RuleSetArg>,
        override val location: SourceLocation,
    ) : WorkflowStep {
        override val name get() = null
    }

    data class Fail(
        val message: String,
        override val location: SourceLocation,
    ) : WorkflowStep {
        override val name get() = null
    }

    /** `while` is read only so that the refusal can name what to write instead. */
    data class While(
        val condition: Expression,
        val steps: List<WorkflowStep>,
        override val location: SourceLocation,
    ) : WorkflowStep {
        override val name get() = null
        override val blocks get() = listOf(steps)
    }
}

enum class InvokeKind(
    val spelling: String,
) {
    /** A `def operation` of the model. */
    CALL("call"),

    /** A recipe of the project. */
    DECIDE("decide"),

    /** Another workflow of the project. */
    DO("do"),
}

/** `timeout: 30 seconds` · `retry: 2` · `retry: none`, as written. */
data class StepSetting(
    val name: Name,
    /** The number; null when the value is a word alone. */
    val amount: String?,
    /** The unit after the number, or the word that stands alone. */
    val word: String?,
    override val location: SourceLocation,
) : TtrpNode {
    override fun toString(): String = "${name.text}: ${listOfNotNull(amount, word).joinToString(" ")}"
}

data class WorkflowCase(
    val value: Expression,
    val steps: List<WorkflowStep>,
    override val location: SourceLocation,
) : TtrpNode
