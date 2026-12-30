// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.LlmFieldClass

/**
 * The JSON schema an answer of a `def llm_call` is asked for in. A field that is an item of a closed list is an `enum`
 * of the items and `unknown`; a templated field is a `oneOf` over the templates and `unknown`, `{ template, params }`,
 * and a parameter that the text does not give is null; an answer of several rows is an array.
 */
object LlmSchema {
    /** Always a member of a closed and of a template list, and never written there. */
    const val UNKNOWN = "unknown"

    fun of(
        call: AutomationLlmCall,
        closed: (String) -> AutomationClosedList,
        templates: (String) -> AutomationTemplateList,
    ): JsonObject {
        val returns = requireNotNull(call.returns) { "llm_call '${call.qname.name}' returns nothing" }

        fun type(t: String): JsonObject =
            when {
                t.startsWith(CLOSED) -> items(closed(t.removePrefix(CLOSED)))
                else -> scalar(t)
            }

        fun template(
            name: String,
            params: Map<String, String>,
        ): JsonObject =
            record(
                mapOf(
                    "template" to obj("const" to str(name)),
                    "params" to record(params.mapValues { orNull(type(it.value)) }),
                ),
            )

        fun oneOf(list: AutomationTemplateList): JsonObject {
            val templates = list.items.associate { it.name to it.params } - UNKNOWN + (UNKNOWN to emptyMap())
            return obj("oneOf" to JsonArray(templates.map { (name, params) -> template(name, params) }))
        }
        val row =
            record(
                returns.fields.mapValues { (_, c) ->
                    when (c) {
                        is LlmFieldClass.ClosedList -> items(closed(c.name))
                        is LlmFieldClass.TemplateList -> oneOf(templates(c.name))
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

    /** [schema] with null beside its type. */
    private fun orNull(schema: JsonObject): JsonObject {
        val items = schema["enum"] as? JsonArray
        return JsonObject(
            schema + ("type" to JsonArray(listOf(schema.getValue("type"), str("null")))) +
                listOfNotNull(items?.let { "enum" to JsonArray(it + JsonNull) }),
        )
    }

    private fun scalar(type: String): JsonObject =
        when (type.substringBefore('(').lowercase()) {
            "int", "integer", "bigint", "smallint" -> obj("type" to str("integer"))
            "decimal", "numeric", "float", "double", "number" -> obj("type" to str("number"))
            "bool", "boolean" -> obj("type" to str("boolean"))
            "date" -> obj("type" to str("string"), "format" to str("date"))
            "timestamp", "datetime" -> obj("type" to str("string"), "format" to str("date-time"))
            else -> obj("type" to str("string"))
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

    private const val CLOSED = "closed_list."
}
