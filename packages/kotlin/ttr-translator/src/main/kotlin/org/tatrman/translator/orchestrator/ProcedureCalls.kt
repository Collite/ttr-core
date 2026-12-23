// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import com.google.protobuf.Message
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.Row

/**
 * The two refusals of `PlanNode.procedure_call`. A procedure call is a whole plan: it reads no model and has no
 * input, so at the root it passes the translator as it came. Under another node it is refused, and so is a text form.
 */
internal object ProcedureCalls {
    const val NESTED: String = "procedure_call_nested"
    const val NO_TEXT: String = "procedure_call_no_text"

    const val NESTED_MESSAGE: String = "A procedure call is a whole plan; it cannot stand under another node"

    fun noTextMessage(plan: PlanNode): String =
        "The call of procedure '${plan.procedureCall.procedure}' has no text form; the executor binds and runs it"

    /**
     * Does a procedure call stand below [plan]'s root? Walks the message itself, so that every field that can hold a
     * plan is reached: inputs, and subqueries inside expressions.
     */
    fun nestedIn(plan: PlanNode): Boolean = plan.allFields.values.any(::holdsCall)

    private fun holdsCall(value: Any?): Boolean =
        when (value) {
            is List<*> -> value.any(::holdsCall)
            is Row -> false // Literal cells only, and there can be many.
            is Message -> (value is PlanNode && value.hasProcedureCall()) || value.allFields.values.any(::holdsCall)
            else -> false
        }
}
