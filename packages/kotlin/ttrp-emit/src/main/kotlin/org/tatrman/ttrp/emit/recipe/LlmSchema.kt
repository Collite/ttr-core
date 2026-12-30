// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationListItem
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.LlmFieldClass

/**
 * The JSON schema an answer of a `def llm_call` is asked for in. A field that is an item of a closed list is an `enum`
 * of the items and `unknown`; a templated field is a `oneOf` over the templates, `{ template, params }`; an answer of
 * several rows is an array.
 */
object LlmSchema {
    /** Always a member of a closed list, and never written there. */
    const val UNKNOWN = "unknown"

    fun of(
        call: AutomationLlmCall,
        closed: (String) -> AutomationClosedList,
        templates: (String) -> AutomationTemplateList,
    ): JsonObject {
        val returns = requireNotNull(call.returns) { "llm_call '${call.qname.name}' returns nothing" }

        fun template(item: AutomationListItem): JsonObject =
            record(
                mapOf(
                    "template" to obj("const" to str(item.name)),
                    "params" to record(item.params.mapValues { plain(it.value) }),
                ),
            )
        val row =
            record(
                returns.fields.mapValues { (_, c) ->
                    when (c) {
                        is LlmFieldClass.ClosedList -> items(closed(c.name))
                        is LlmFieldClass.TemplateList ->
                            obj("oneOf" to JsonArray(templates(c.name).items.map { template(it) }))
                        LlmFieldClass.FreeText -> obj("type" to str("string"))
                    }
                },
            )
        return if (returns.rows) obj("type" to str("array"), "items" to row) else row
    }

    private fun items(list: AutomationClosedList) =
        obj(
            "type" to str("string"),
            "enum" to JsonArray((list.items.map { it.name } + UNKNOWN).distinct().map { str(it) }),
        )

    /** A template's parameter; the checks refuse every other type before. */
    private fun plain(type: String): JsonObject =
        when (type) {
            "int" -> obj("type" to str("integer"))
            "decimal" -> obj("type" to str("number"))
            "bool" -> obj("type" to str("boolean"))
            "date" -> obj("type" to str("string"), "format" to str("date"))
            "timestamp" -> obj("type" to str("string"), "format" to str("date-time"))
            else -> error("a template has a parameter of the type '$type'")
        }

    /** An object with exactly these fields, each required. */
    private fun record(fields: Map<String, JsonObject>) =
        obj(
            "type" to str("object"),
            "additionalProperties" to JsonPrimitive(false),
            "required" to JsonArray(fields.keys.map { str(it) }),
            "properties" to JsonObject(fields),
        )

    private fun obj(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>) =
        JsonObject(linkedMapOf(*pairs))

    private fun str(s: String) = JsonPrimitive(s)
}
