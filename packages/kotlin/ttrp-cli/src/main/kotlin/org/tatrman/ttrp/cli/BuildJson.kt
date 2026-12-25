// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.ttrp.bundle.BundleAssembler
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic

/**
 * `ttrp build --json` (AU-core-P2, contracts §9): `{ "bundle": <dir>, "manifest": <manifest.json>, "diagnostics": [ … ] }`
 * on success; `{ "diagnostics": [ … ] }` when the build refuses — every diagnostic of the compile, an emit failure as
 * one with its TTRP-EMT id (review-119 M8). A diagnostic is `{ id, severity, message, file, line, column }`,
 * one of a Markdown document with a `suggestion` beside them where there is one.
 */
object BuildJson {
    private val pretty = Json { prettyPrint = true }

    fun success(r: BundleAssembler.BundleResult): String =
        pretty.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("bundle", r.dir.toString())
                put("manifest", Json.parseToJsonElement(r.manifest.toJson()))
                put("diagnostics", JsonArray(r.diagnostics.map { diagnostic(it) }))
            },
        )

    @JvmOverloads
    fun failure(
        diagnostics: List<TtrpDiagnostic>,
        suggestion: Boolean = false,
    ): String =
        pretty.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("diagnostics", JsonArray(diagnostics.map { diagnostic(Finding.of(it), suggestion) }))
            },
        )

    /** What is no finding of a text: the disk refused. */
    fun failure(
        file: String,
        message: String,
    ): String =
        pretty.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put(
                    "diagnostics",
                    JsonArray(listOf(diagnostic(Finding("disk", Severity.ERROR, message, file, 0, 0)))),
                )
            },
        )

    /** An emit failure (no checker id): its TTRP-EMT code, at its location when it has one. */
    fun failure(e: org.tatrman.ttrp.emit.TtrpEmitException): String =
        pretty.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put(
                    "diagnostics",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("id", e.id.code)
                                put("severity", "ERROR")
                                put("message", e.message ?: e.detail)
                                put("file", JsonPrimitive(e.location?.file))
                                put("line", JsonPrimitive(e.location?.line))
                                put("column", JsonPrimitive(e.location?.column))
                            },
                        ),
                    ),
                )
            },
        )

    /** A project: `{ "bundles": [ { bundle, manifest } … ], "diagnostics": [ … ] }`; no bundles when it was refused. */
    fun project(r: ModelRepository.Built): String =
        pretty.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put(
                    "bundles",
                    JsonArray(
                        r.compiled.pieces.zip(r.bundles).map { (piece, dir) ->
                            buildJsonObject {
                                put("bundle", dir.toString())
                                put("manifest", Json.parseToJsonElement(piece.bundle.manifest.toJson()))
                            }
                        },
                    ),
                )
                put("diagnostics", JsonArray(r.compiled.findings.map { diagnostic(it) }))
            },
        )

    private fun diagnostic(d: TtrpDiagnostic) = diagnostic(Finding.of(d))

    private fun diagnostic(
        f: Finding,
        suggestion: Boolean = false,
    ) = buildJsonObject {
        put("id", f.id)
        put("severity", f.severity.name)
        put("message", f.message)
        put("file", JsonPrimitive(f.file))
        put("line", f.line)
        put("column", f.column)
        if (suggestion) f.suggestion?.let { put("suggestion", it) }
    }
}
