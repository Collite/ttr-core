// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.source

import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationListItem
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.CallRetry
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.LlmReturns
import org.tatrman.ttr.metadata.model.OperationAsync
import org.tatrman.ttr.metadata.model.OperationHttp
import org.tatrman.ttr.metadata.model.OperationReturn
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.source.AutomationBuilder.bool
import org.tatrman.ttr.metadata.source.AutomationBuilder.duration
import org.tatrman.ttr.metadata.source.AutomationBuilder.int
import org.tatrman.ttr.metadata.source.AutomationBuilder.text
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.parser.model.AutomationDef

/**
 * Grammar 0.23 — operations, LLM calls and their lists, from the parser's AST to the typed tier. Lenient, as
 * [AutomationBuilder] is: a malformed value reads as absent, the validator reports it, `properties` carry it.
 */
internal object OperationBuilder {
    /** The kinds that only read, whatever `write:` says or leaves out. */
    private val READS = setOf("query", "golem", "llm")

    fun operation(
        def: AutomationDef,
        q: QualifiedName,
        id: String,
        sourceFile: String,
    ): AutomationOperation {
        val b = def.body
        val kind = text(b["kind"])
        return AutomationOperation(
            id,
            q,
            b.description ?: "",
            b.descriptionLocalized.toLocalizedText(),
            b.tags,
            sourceFile,
            label = b.label.toLocalizedText(),
            properties = b.entries.map { it.key to it.value },
            sourceLocation = def.source,
            operationKind = kind,
            write = bool(b["write"]) ?: if (b["write"] == null && kind in READS) false else null,
            request = schemaName(b["request"]),
            response = schemaName(b["response"]),
            timeout = duration(b["timeout"]),
            retry = retry(b["retry"]),
            connection = text(b["connection"]),
            procedure = text(b["procedure"]),
            code = text(b["code"]),
            onError = text(b["on_error"]),
            idempotency = text(b["idempotency"])?.takeIf { it != "none" },
            returns = returns(b["returns"]),
            query = text(b["query"]),
            llmCall = named(b["llm_call"], "llm_call"),
            agent = (b["agent"] as? AutoValue.Str)?.raw,
            question = (b["question"] as? AutoValue.Str)?.raw,
            async =
                if (text(b["mode"]) == "async") {
                    OperationAsync(
                        accepted = (b["accepted"] as? AutoValue.ListV)?.items?.mapNotNull(::code) ?: emptyList(),
                        reference = text(b["reference"]),
                        completion = text(b["completion"]),
                        completionTimeout = duration(b["completion_timeout"]),
                        completionToken = text(b["completion_token"]),
                        completionClient = named(b["completion_client"], "client"),
                        status = named(b["status"], "operation"),
                        pollEvery = duration(b["poll_every"]),
                    )
                } else {
                    null
                },
            http =
                if (kind == "http") {
                    OperationHttp(
                        method = text(b["method"]),
                        url = text(b["url"]),
                        headers = texts(b["headers"]),
                        body = schemaName(b["body"]),
                        credential = text(b["credential"]),
                    )
                } else {
                    null
                },
        )
    }

    fun llmCall(
        def: AutomationDef,
        q: QualifiedName,
        id: String,
        sourceFile: String,
    ): AutomationLlmCall {
        val b = def.body
        return AutomationLlmCall(
            id,
            q,
            b.description ?: "",
            b.descriptionLocalized.toLocalizedText(),
            b.tags,
            sourceFile,
            label = b.label.toLocalizedText(),
            properties = b.entries.map { it.key to it.value },
            sourceLocation = def.source,
            model = text(b["model"]),
            prompt = text(b["prompt"]),
            params = texts(b["params"]),
            returns = llmReturns(b["returns"]),
            timeout = duration(b["timeout"]),
            retry = retry(b["retry"]),
        )
    }

    fun closedList(
        def: AutomationDef,
        q: QualifiedName,
        id: String,
        sourceFile: String,
    ): AutomationClosedList {
        val b = def.body
        return AutomationClosedList(
            id,
            q,
            b.description ?: "",
            b.descriptionLocalized.toLocalizedText(),
            b.tags,
            sourceFile,
            label = b.label.toLocalizedText(),
            properties = b.entries.map { it.key to it.value },
            sourceLocation = def.source,
            items = items(b["items"]),
        )
    }

    fun templateList(
        def: AutomationDef,
        q: QualifiedName,
        id: String,
        sourceFile: String,
    ): AutomationTemplateList {
        val b = def.body
        return AutomationTemplateList(
            id,
            q,
            b.description ?: "",
            b.descriptionLocalized.toLocalizedText(),
            b.tags,
            sourceFile,
            label = b.label.toLocalizedText(),
            properties = b.entries.map { it.key to it.value },
            sourceLocation = def.source,
            items = items(b["items"]),
        )
    }

    private fun items(v: AutoValue?): List<AutomationListItem> =
        (v as? AutoValue.Obj)?.entries.orEmpty().map { e ->
            val item = e.value as? AutoValue.Obj
            AutomationListItem(
                name = e.key,
                description = (item?.get("description") as? AutoValue.Str)?.raw ?: "",
                params = texts(item?.get("params")),
            )
        }

    private fun retry(v: AutoValue?): CallRetry? =
        if (text(v) == "none") CallRetry.None else int(v)?.takeIf { it >= 1 }?.let(CallRetry::Sends)

    private fun returns(v: AutoValue?): Map<String, OperationReturn> =
        (v as? AutoValue.Obj)
            ?.entries
            .orEmpty()
            .mapNotNull { e ->
                val value = e.value
                when {
                    value is AutoValue.Id && value.ref.path == "done" -> e.key to OperationReturn.Done
                    value is AutoValue.Tagged && value.tag == "refused" ->
                        e.key to OperationReturn.Refused(value.value)
                    else -> null
                }
            }.toMap()

    private fun llmReturns(v: AutoValue?): LlmReturns? {
        val entries =
            when {
                v is AutoValue.Obj -> v.entries
                v is AutoValue.Call && v.name == "rows" -> v.entries
                else -> return null
            }
        val fields =
            entries.mapNotNull { e ->
                val parts = (e.value as? AutoValue.Id)?.parts ?: return@mapNotNull null
                when {
                    parts == listOf("free_text") -> e.key to LlmFieldClass.FreeText
                    parts.size != 2 -> null
                    parts[0] == "closed_list" -> e.key to LlmFieldClass.ClosedList(parts[1])
                    parts[0] == "template_list" -> e.key to LlmFieldClass.TemplateList(parts[1])
                    else -> null
                }
            }
        return LlmReturns(rows = v is AutoValue.Call, fields = fields.toMap())
    }

    private fun texts(v: AutoValue?): Map<String, String> =
        (v as? AutoValue.Obj)
            ?.entries
            .orEmpty()
            .mapNotNull { e -> text(e.value)?.let { e.key to it } }
            .toMap()

    /** A code as text: `7` for `7` and `"7"`, as the keys of `returns:` are. */
    private fun code(v: AutoValue): String? = (v as? AutoValue.Num)?.let { int(it)?.toString() ?: it.text } ?: text(v)

    private fun schemaName(v: AutoValue?): String? = named(v, "schema")

    /** `x` for `x` and `<kind>.x`. */
    private fun named(
        v: AutoValue?,
        kind: String,
    ): String? = text(v)?.removePrefix("$kind.")
}
