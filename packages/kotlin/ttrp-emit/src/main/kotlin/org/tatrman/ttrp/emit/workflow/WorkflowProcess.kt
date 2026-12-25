// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.workflow

import org.tatrman.ttr.metadata.world.AutomationFingerprints
import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest
import org.tatrman.ttrp.emit.spi.WorkflowNode
import org.tatrman.ttrp.emit.spi.WorkflowNodeBranch
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.graph.workflow.CheckedWorkflow

/** What of a checked workflow its process is generated from, and the key that names exactly that. */
object WorkflowProcess {
    /**
     * Moves with the form of the generated file: a change of the emitter that writes another file for the same workflow
     * needs another number here, so that one key never names two files.
     */
    private const val FORM = "ttrp-workflow-process/1"

    /** What the manifest and the process call the `mode` of a call. */
    val CheckedStep.Call.mode: String get() = if (operation.async == null) "sync" else "async"

    /**
     * `wf_<name>_<12 hex>`: the start of a `sha256` over [FORM], [fingerprint] — the text fingerprint of [w] — and,
     * sorted, `operation=mode` of each operation that [w] calls. A workflow it runs moves nothing.
     */
    fun key(
        w: CheckedWorkflow,
        fingerprint: String,
    ): String {
        val modes = w.allSteps.filterIsInstance<CheckedStep.Call>().map { "${it.operation.qname.name}=${it.mode}" }
        val lines = listOf(FORM, fingerprint) + modes.distinct().sorted()
        val hash = AutomationFingerprints.sha256(lines.joinToString("") { "$it\n" }).substringAfter(':')
        return "wf_${w.name.replace('.', '_')}_${hash.take(12)}"
    }

    /** The process of one round of [loop], in the workflow whose process is [key]. */
    fun bodyKey(
        key: String,
        loop: CheckedStep.ForEach,
    ): String = "${key}__${loop.name}"

    fun request(
        w: CheckedWorkflow,
        fingerprint: String,
    ): WorkflowEmitRequest {
        val key = key(w, fingerprint)
        return WorkflowEmitRequest(w.name, key, Projection(key).nodes(w.steps))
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
