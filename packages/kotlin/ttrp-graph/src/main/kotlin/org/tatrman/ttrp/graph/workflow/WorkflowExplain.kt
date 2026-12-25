// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttrp.workflow.WorkflowText

/** A workflow for a reader: its canonical text, and what each of its writes depends on. */
object WorkflowExplain {
    fun render(w: CheckedWorkflow): String =
        buildString {
            append(WorkflowText.render(w.decl))
            for (call in w.allSteps.filterIsInstance<CheckedStep.Call>().filter { it.writes }) {
                append("\nwrite ${call.path} · ${call.operation.qname.name} · depends on ")
                append(DEPENDS.getValue(w.taints.getValue(call.path)))
                if (w.needsApproval(call)) append(" · waits for an approval")
            }
            for (run in w.allSteps.filterIsInstance<CheckedStep.Do>().filter { it.workflow.writes }) {
                append("\nwrite ${run.path} · in the workflow ${run.workflow.name}")
            }
        }

    private val DEPENDS =
        mapOf(
            Taint.NONE to "no value of an LLM",
            Taint.CLOSED to "an item an LLM chose from a closed list",
            Taint.TEMPLATED to "a template an LLM filled",
            Taint.FREE to "text an LLM wrote",
        )
}
