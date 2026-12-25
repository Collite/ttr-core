// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import org.tatrman.ttrp.emit.spi.EmitRequest
import org.tatrman.ttrp.emit.spi.EmitResult
import org.tatrman.ttrp.emit.spi.TtrEmitPlugin
import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest

/** The process of a workflow, for the engine inside the automation service: `bpmn/<workflow>.bpmn` of its bundle. */
class WorkflowEnginePlugin : TtrEmitPlugin {
    override val spiRevision = TtrEmitPlugin.SPI_REVISION
    override val targetId = "workflow_engine"
    override val supportsWorkflows = true

    /** No world names it as an executor: the service that loads the bundle runs the process. */
    override fun executorTypeManifest(): String =
        throw UnsupportedOperationException("$targetId is no executor of a world")

    override fun emit(request: EmitRequest): EmitResult =
        throw UnsupportedOperationException("$targetId runs workflows only")

    override fun emitWorkflow(request: WorkflowEmitRequest): EmitResult =
        EmitResult(
            sortedMapOf("bpmn/${request.name}.bpmn" to WorkflowRenderer(request).render().toByteArray(Charsets.UTF_8)),
        )
}
