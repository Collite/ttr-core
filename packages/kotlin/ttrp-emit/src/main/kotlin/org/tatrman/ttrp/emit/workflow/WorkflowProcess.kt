// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.workflow

import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttrp.emit.spi.TtrEmitPlugin
import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest
import org.tatrman.ttrp.emit.spi.WorkflowNode
import org.tatrman.ttrp.emit.spi.WorkflowNodeBranch
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.graph.workflow.CheckedWorkflow

/** The generated process of a workflow. */
class WorkflowProcess private constructor(
    /**
     * `wf_<name>_<12 hex>`: the start of a `sha256` over [file] with twelve zeros in the place of the digits. So one key
     * never names two files, whatever made them differ. The key of a workflow it runs is not in the file.
     */
    val key: String,
    /** Where the file is in the bundle. */
    val path: String,
    val file: String,
) {
    companion object {
        /** The most characters the engine's tables take for a key. */
        const val LONGEST_KEY = 255

        private const val DIGITS = 12

        fun of(
            w: CheckedWorkflow,
            plugin: TtrEmitPlugin,
        ): WorkflowProcess {
            fun emit(key: String) =
                plugin
                    .emitWorkflow(request(w, key))
                    .files.entries
                    .single()
            val unnamed = emit(key(w)).value.decodeToString()
            val key = key(w, AutomationFingerprints.sha256(unnamed).substringAfter(':').take(DIGITS))
            val (path, file) = emit(key)
            return WorkflowProcess(key, path, file.decodeToString())
        }

        /** The process of one round of [loop], in the workflow whose process is [key]. */
        fun bodyKey(
            key: String,
            loop: CheckedStep.ForEach,
        ): String = "${key}__${loop.name}"

        /** The keys the engine would not take, each with the loop it is of, or null for the workflow's own. */
        fun tooLong(w: CheckedWorkflow): List<Pair<CheckedStep.ForEach?, Int>> {
            val loops = w.allSteps.filterIsInstance<CheckedStep.ForEach>().map { it to bodyKey(key(w), it).length }
            return (listOf(null to key(w).length) + loops).filter { it.second > LONGEST_KEY }
        }

        private fun key(
            w: CheckedWorkflow,
            digits: String = "0".repeat(DIGITS),
        ) = "wf_${w.name}_$digits"

        private fun request(
            w: CheckedWorkflow,
            key: String,
        ) = WorkflowEmitRequest(w.name, key, Projection(key).nodes(w.steps))
    }

    /** Names the ends as they are met in the text: the first `return` is `ttr_return_1`, the first `fail` `ttr_fail_1`. */
    private class Projection(
        private val key: String,
    ) {
        private var returns = 0
        private var fails = 0

        fun nodes(steps: List<CheckedStep>): List<WorkflowNode> = steps.map(::node)

        private fun node(s: CheckedStep): WorkflowNode =
            when (s) {
                is CheckedStep.Call -> WorkflowNode.Task(s.name, waits = s.operation.async != null)
                is CheckedStep.Decide -> WorkflowNode.Task(s.name)
                is CheckedStep.Let -> WorkflowNode.Task(s.name)
                is CheckedStep.Do -> WorkflowNode.Do(s.name)
                is CheckedStep.ForEach -> WorkflowNode.Loop(s.name, bodyKey(key, s), nodes(s.steps))
                is CheckedStep.Choice -> {
                    val written = s.branches.map { WorkflowNodeBranch(it.name, nodes(it.steps)) }
                    val last = s.branches.last()
                    check(last.value == null) { "the last branch of `${s.name}` is the one without a value" }
                    WorkflowNode.Choice(s.name, written.dropLast(1), written.last().steps)
                }
                is CheckedStep.Return -> WorkflowNode.Return("ttr_return_${++returns}")
                is CheckedStep.Fail -> WorkflowNode.Fail("ttr_fail_${++fails}")
            }
    }
}
