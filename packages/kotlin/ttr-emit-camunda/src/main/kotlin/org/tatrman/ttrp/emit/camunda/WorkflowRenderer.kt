// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

import org.tatrman.ttrp.emit.spi.WorkflowEmitRequest

internal class WorkflowRenderer(
    private val request: WorkflowEmitRequest,
) {
    fun render(): String = TODO("the process of ${request.name}")
}
