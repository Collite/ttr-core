// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttrp.graph.recipe.RecipeModel
import org.tatrman.ttrp.graph.recipe.RecipeRuleInput

/** What a value depends on of what LLMs answered. */
internal data class Dependence(
    val taint: Taint,
    /** The recipes in between that type with an LLM and do not say that a write may follow. */
    val silent: Set<String> = emptySet(),
) {
    operator fun plus(other: Dependence) = Dependence(maxOf(taint, other.taint), silent + other.silent)

    companion object {
        val NONE = Dependence(Taint.NONE)

        fun sum(of: Iterable<Dependence>): Dependence = of.fold(NONE) { a, b -> a + b }
    }
}

/**
 * Follows what an LLM answered through the steps of a workflow. A step depends on its arguments, on the condition of
 * every branch and on the set of every loop it stands in, and on the condition of every earlier branch that can end the
 * run. A workflow run with `do` is followed again for each caller, with what the caller hands it.
 */
internal class WorkflowTaint(
    private val llmCall: (CheckedStep.Call) -> AutomationLlmCall?,
) {
    data class Write(
        val step: CheckedStep.Call,
        val dependence: Dependence,
        /** What its arguments alone depend on. */
        val arguments: Dependence,
        /** The workflows it is reached through, the one that holds it last; empty for a write of the workflow itself. */
        val through: List<CheckedWorkflow> = emptyList(),
        /** The `do` of the workflow itself that leads to it. */
        val via: CheckedStep.Do? = null,
    )

    /** The set [ref] that [step] hands to a recipe. */
    data class Handed(
        val step: CheckedStep.Decide,
        val ref: WorkflowRef,
        val through: List<CheckedWorkflow> = emptyList(),
        val via: CheckedStep.Do? = null,
    )

    data class Found(
        val calls: Map<String, Dependence>,
        val writes: List<Write>,
        val result: Map<String, Dependence>,
        /** The conditions under which the workflow fails; null when no `fail` is written. */
        val fails: Dependence?,
        /** A set handed to a recipe whose rule set reads free text of it. */
        val freeText: List<Handed>,
    )

    fun follow(
        w: CheckedWorkflow,
        request: Map<String, Dependence> = emptyMap(),
        control: Dependence = Dependence.NONE,
    ): Found = Run(w, request).follow(control)

    private inner class Run(
        private val w: CheckedWorkflow,
        private val request: Map<String, Dependence>,
    ) {
        private val outputs = mutableMapOf<String, Map<String?, Dependence>>()
        private val calls = mutableMapOf<String, Dependence>()
        private val writes = mutableListOf<Write>()
        private val result = mutableMapOf<String, Dependence>()
        private val freeText = mutableListOf<Handed>()
        private var fails: Dependence? = null

        fun follow(control: Dependence): Found {
            steps(w.steps, control)
            return Found(calls, writes, result, fails, freeText)
        }

        private fun of(ref: WorkflowRef): Dependence {
            if (ref.source == WorkflowChecker.REQUEST) return request[ref.column] ?: Dependence.NONE
            val columns = outputs.getValue(ref.source)
            // Which rows a set has, an LLM may have said as well: the whole set is what its strongest column is.
            return if (ref.set) Dependence.sum(columns.values) else columns.getValue(ref.column)
        }

        private fun of(refs: Map<String, WorkflowRef>) = Dependence.sum(refs.values.map { of(it) })

        private fun of(e: WorkflowExpr) = Dependence.sum(e.inputs.map { of(it.ref) })

        /** Follows one block; the conditions under which it ends the run, null when it never does. */
        private fun steps(
            steps: List<CheckedStep>,
            around: Dependence,
        ): Dependence? {
            var control = around
            var ends: Dependence? = null

            fun ending(d: Dependence?) {
                if (d == null) return
                ends = (ends ?: Dependence.NONE) + d
                control += d
            }
            for (s in steps) {
                when (s) {
                    is CheckedStep.Call -> call(s, control)
                    is CheckedStep.Decide -> decide(s, control)
                    is CheckedStep.Do -> ending(run(s, control))
                    is CheckedStep.Let -> outputs[s.name] = mapOf(null to of(s.value) + control)
                    is CheckedStep.ForEach -> {
                        val rows = of(s.over) + control
                        outputs[s.item] = outputs.getValue(s.over.source).mapValues { it.value + control }
                        ending(steps(s.steps, rows))
                    }
                    is CheckedStep.Choice -> {
                        val inside = of(s.on) + control
                        s.branches.mapNotNull { steps(it.steps, inside) }.forEach { ending(it) }
                    }
                    is CheckedStep.Return -> {
                        s.value.forEach { (field, ref) ->
                            result[field] = (result[field] ?: Dependence.NONE) + of(ref) + control
                        }
                        ending(control)
                    }
                    is CheckedStep.Fail -> {
                        fails = (fails ?: Dependence.NONE) + control
                        ending(control)
                    }
                }
            }
            return ends
        }

        private fun call(
            s: CheckedStep.Call,
            control: Dependence,
        ) {
            val arguments = of(s.args)
            val all = arguments + control
            calls[s.path] = all
            if (s.writes) writes += Write(s, all, arguments)
            val answered = llmCall(s)?.returns?.fields.orEmpty()
            // The call declares the class of each answer, whatever was asked; a recipe that lets no write follow its
            // typing is still in between.
            val asked = control + Dependence(Taint.NONE, arguments.silent)
            outputs[s.name] =
                s.out.columns.associate { c ->
                    c.name to
                        when (s.operation.operationKind) {
                            "llm" -> asked + Dependence(answered[c.name]?.let { classOf(it) } ?: Taint.FREE)
                            // An agent's words are an LLM's, and no list holds them.
                            "golem" -> all + Dependence(Taint.FREE)
                            else -> all
                        }
                } + if (s.writes) WorkflowChecker.WRITE_OUTPUTS.associateWith { all } else emptyMap()
        }

        private fun decide(
            s: CheckedStep.Decide,
            control: Dependence,
        ) {
            val model = requireNotNull(s.recipe.recipe)
            val typing = typing(model)
            var all = control + of(s.key) + Dependence(typing)
            if (typing != Taint.NONE && !model.writeMayFollowTyping) all += Dependence(Taint.NONE, setOf(model.name))
            for ((context, ref) in s.given) {
                val columns = outputs.getValue(ref.source)
                val read = read(model, context)
                if (read.any { columns[it]?.taint == Taint.FREE }) freeText += Handed(s, ref)
                all += if (read.isEmpty()) of(ref) else Dependence.sum(read.mapNotNull { columns[it] })
            }
            outputs[s.name] = s.out.columns.associate { it.name to all }
        }

        private fun run(
            s: CheckedStep.Do,
            control: Dependence,
        ): Dependence? {
            val found = follow(s.workflow, s.args.mapValues { of(it.value) }, control)
            writes += found.writes.map { it.copy(through = listOf(s.workflow) + it.through, via = s) }
            freeText += found.freeText.map { it.copy(through = listOf(s.workflow) + it.through, via = s) }
            // What lets the called workflow fail ends this one too, and so every workflow above it.
            found.fails?.let { fails = (fails ?: Dependence.NONE) + it }
            outputs[s.name] =
                s.workflow.result.columns
                    .associate { it.name to (found.result[it.name] ?: control) }
            return found.fails
        }
    }

    private fun classOf(f: LlmFieldClass): Taint =
        when (f) {
            is LlmFieldClass.ClosedList -> Taint.CLOSED
            is LlmFieldClass.TemplateList -> Taint.TEMPLATED
            LlmFieldClass.FreeText -> Taint.FREE
        }

    /** The columns of the recipe's context [context] that its decision reads. */
    private fun read(
        model: RecipeModel,
        context: String,
    ): Collection<String> =
        model.rules
            ?.inputs
            ?.values
            .orEmpty()
            .filterIsInstance<RecipeRuleInput.Rows>()
            .filter { it.context == context }
            .flatMap { it.columns.values }

    /** The strongest class among the answers of the recipe's own LLM calls that its decision reads. */
    private fun typing(model: RecipeModel): Taint =
        model.llmCalls
            .flatMap { c -> read(model, c.island).mapNotNull { c.fields[it] } }
            .maxOfOrNull { classOf(it) } ?: Taint.NONE
}
