// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest
import org.tatrman.ttrp.emit.spi.WorkflowNode

/**
 * A workflow as BPMN, binding 1: what this file and the automation service agree on. A step is a task that asks the
 * service's one delegate, and the gateway after it reads what the step came to. The file holds the names of steps and
 * branches, and no value. Every id that is no step's begins with `ttr_`, or with the step and two underscores.
 */
internal class WorkflowRenderer(
    private val request: WorkflowEmitRequest,
) {
    private var waits = false

    fun render(): String {
        val processes = main()
        val message = Xml("message", mapOf("id" to MESSAGE, "name" to MESSAGE))
        val definitions =
            Xml(
                "definitions",
                mapOf(
                    "xmlns" to BPMN,
                    "xmlns:camunda" to "http://camunda.org/schema/1.0/bpmn",
                    "xmlns:xsi" to "http://www.w3.org/2001/XMLSchema-instance",
                    "targetNamespace" to "http://tatrman.org/ttr-w",
                ),
                listOfNotNull(message.takeIf { waits }) + processes,
            )
        val ids = definitions.ids()
        val twice = ids.groupBy { it }.filterValues { it.size > 1 }.keys
        require(twice.isEmpty()) { "the workflow ${request.name} would have two elements ${twice.first()}" }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + definitions.write()
    }

    /** The workflow's own process, with the timer that ends its steps, and then those of its loops. */
    private fun main(): List<Xml> {
        val steps = Steps("ttr_end")
        steps.run("ttr_start", "ttr_f_start", request.steps)
        val timer =
            Xml(
                "timerEventDefinition",
                // Not exclusive: it fires while a step of the same run still works.
                mapOf("id" to "ttr_timer", "camunda:exclusive" to "false"),
                listOf(Xml("timeDuration", FORMAL, text = "\${ttr_deadline}")),
            )
        val process =
            process(
                request.processKey,
                listOf(
                    event("startEvent", "ttr_begin"),
                    flow("ttr_f_begin", "ttr_begin", "ttr_steps"),
                    Xml("subProcess", mapOf("id" to "ttr_steps"), steps.elements),
                    flow("ttr_f_finish", "ttr_steps", "ttr_finish"),
                    event("endEvent", "ttr_finish"),
                    Xml(
                        "boundaryEvent",
                        mapOf("id" to "ttr_expired", "attachedToRef" to "ttr_steps", "cancelActivity" to "true"),
                        listOf(timer),
                    ),
                    flow("ttr_f_too_late", "ttr_expired", "ttr_too_late"),
                    end("ttr_too_late", failed("deadline", "")),
                ),
            )
        return listOf(process) + steps.bodies
    }

    /** One round of a loop: no timer, for the caller's ends it with the call activity. */
    private fun body(loop: WorkflowNode.Loop): List<Xml> {
        val steps = Steps("${loop.name}__done")
        steps.run("${loop.name}__start", "${loop.name}__f_start", loop.steps)
        return listOf(process(loop.processKey, steps.elements)) + steps.bodies
    }

    /** The steps of one process, which comes to its normal end at [done]. */
    private inner class Steps(
        private val done: String,
    ) {
        val elements = mutableListOf<Xml>()
        val bodies = mutableListOf<Xml>()

        fun run(
            start: String,
            first: String,
            nodes: List<WorkflowNode>,
        ) {
            elements += event("startEvent", start)
            elements += flow(first, start, nodes.firstOrNull()?.name ?: done)
            nodes(nodes, done)
            if (elements.any { it.attrs["targetRef"] == done }) elements += end(done, DONE)
        }

        /** [nodes] one after another, and [next] after the last one. */
        private fun nodes(
            nodes: List<WorkflowNode>,
            next: String,
        ) = nodes.forEachIndexed { i, node -> node(node, nodes.getOrNull(i + 1)?.name ?: next) }

        private fun node(
            node: WorkflowNode,
            next: String,
        ) {
            val name = node.name
            when (node) {
                is WorkflowNode.Task -> {
                    elements += task(name)
                    if (node.waits) waiting(name, next) else gate(name, next)
                }
                is WorkflowNode.Choice -> {
                    elements += task(name)
                    val branches =
                        node.branches.map { b ->
                            val first = b.steps.firstOrNull()?.name ?: next
                            Way("branch_${b.name}", first, "\${ttr_${name}_branch == '${b.name}'}")
                        }
                    gate(name, node.otherwise.firstOrNull()?.name ?: next, branches)
                    node.branches.forEach { nodes(it.steps, next) }
                    nodes(node.otherwise, next)
                }
                is WorkflowNode.Do -> {
                    elements += call(name, "\${ttrRuns.called(execution)}")
                    gate(name, next)
                }
                is WorkflowNode.Loop -> {
                    val rounds =
                        mapOf(
                            "isSequential" to "true",
                            "camunda:collection" to "\${ttrSets.of(execution)}",
                            "camunda:elementVariable" to "ttr_item",
                        )
                    elements += call(name, node.processKey, Xml("multiInstanceLoopCharacteristics", rounds))
                    elements += flow("${name}__f_close", name, "${name}__close")
                    elements += task("${name}__close")
                    gate(name, next, after = "${name}__close")
                    bodies += body(node)
                }
                is WorkflowNode.Return -> elements += end(name, DONE)
                is WorkflowNode.Fail -> elements += end(name, failed("fail", name))
            }
        }

        /** The request is sent, and the target reports later: the run waits, and a task takes what was reported. */
        private fun waiting(
            step: String,
            next: String,
        ) {
            waits = true
            gate(step, next, listOf(Way("wait", "${step}__wait", outcome(step, "wait"))))
            elements += Xml("receiveTask", mapOf("id" to "${step}__wait", "messageRef" to MESSAGE))
            elements += flow("${step}__f_done", "${step}__wait", "${step}__done")
            elements += task("${step}__done")
            ways("${step}__done_gate", step, "${step}__done", next, emptyList())
        }

        /** What follows the step [step], and the end its failure leads to. */
        private fun gate(
            step: String,
            next: String,
            more: List<Way> = emptyList(),
            after: String = step,
        ) {
            ways("${step}__gate", step, after, next, more)
            elements += end("${step}__failed", failed("step", step))
        }

        /**
         * The gateway [id] after [after]. Its ways are tried in this order, and a step that failed has named no branch:
         * so the failure stands before [more].
         */
        private fun ways(
            id: String,
            step: String,
            after: String,
            next: String,
            more: List<Way>,
        ) {
            elements += flow("${id}_in", after, id)
            elements += Xml("exclusiveGateway", mapOf("id" to id, "default" to "${id}_ok"))
            val first =
                listOf(
                    Way("failed", "${step}__failed", outcome(step, "failed")),
                    Way("end", done, outcome(step, "end")),
                )
            (first + more).forEach { elements += flow("${id}_${it.name}", id, it.to, it.condition) }
            elements += flow("${id}_ok", id, next)
        }
    }

    private class Way(
        val name: String,
        val to: String,
        val condition: String,
    )

    private companion object {
        const val MESSAGE = "ttr_done"
        const val DONE = "\${ttrRuns.done(execution)}"
        val FORMAL = mapOf("xsi:type" to "tFormalExpression")

        fun failed(
            kind: String,
            step: String,
        ) = "\${ttrRuns.end(execution, '$kind', '$step')}"

        fun outcome(
            step: String,
            value: String,
        ) = "\${ttr_${step}_outcome == '$value'}"

        fun process(
            key: String,
            elements: List<Xml>,
        ) = Xml(
            "process",
            // The engine takes no process without a time to live.
            mapOf("id" to key, "isExecutable" to "true", "camunda:historyTimeToLive" to "P30D"),
            elements,
        )

        fun event(
            tag: String,
            id: String,
        ) = Xml(tag, mapOf("id" to id))

        fun end(
            id: String,
            listener: String,
        ) = Xml(
            "endEvent",
            mapOf("id" to id),
            listOf(extensions(Xml("camunda:executionListener", mapOf("event" to "start", "expression" to listener)))),
        )

        fun task(id: String) =
            Xml(
                "serviceTask",
                mapOf("id" to id, "camunda:asyncBefore" to "true", "camunda:delegateExpression" to "\${ttrStep}"),
            )

        /** Another process, under the same business key: the run's id. */
        fun call(
            id: String,
            process: String,
            rounds: Xml? = null,
        ) = Xml(
            "callActivity",
            mapOf(
                "id" to id,
                "calledElement" to process,
                "camunda:variableMappingDelegateExpression" to "\${ttrRound}",
            ),
            listOfNotNull(
                extensions(Xml("camunda:in", mapOf("businessKey" to "\${execution.processBusinessKey}"))),
                rounds,
            ),
        )

        fun extensions(element: Xml) = Xml("extensionElements", children = listOf(element))

        fun flow(
            id: String,
            from: String,
            to: String,
            condition: String? = null,
        ) = Xml(
            "sequenceFlow",
            mapOf("id" to id, "sourceRef" to from, "targetRef" to to),
            listOfNotNull(condition?.let { Xml("conditionExpression", FORMAL, text = it) }),
        )

        fun Xml.ids(): List<String> = listOfNotNull(attrs["id"]) + children.flatMap { it.ids() }
    }
}
