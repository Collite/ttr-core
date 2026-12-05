// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import org.tomlj.TomlTable
import java.nio.file.Files
import java.nio.file.Path

/**
 * One `[schemas.<handle>]` of a `modeler.toml` (SB-C1; qname-redesign contracts §1–§2): where the TTR-side [handle] that
 * refs write (`db.dbo.Studium`) lives physically. [database] and [dbSchema] are null when the key is absent or empty;
 * [dialect] is one of [SchemaBindings.DIALECTS], `tsql` when absent (the editor's reading, `semantics/src/manifest.ts`).
 */
data class SchemaBinding(
    val handle: String,
    val database: String?,
    val dbSchema: String?,
    val dialect: String,
)

/**
 * `[schemas.<handle>]` of a `modeler.toml` and the manifest's own issues (SB-C1), read beside [PackagesManifest]. Kotlin
 * reads the bindings only — not package defaults, not slot resolution, which stay the editor's.
 *
 * A missing file, or a manifest without `[schemas.<handle>]`, is no binding and no issue; the legacy `[schemas]` keys
 * `declared` and `namespaces` are not bindings. Malformed TOML or an unreadable file is the `manifest-invalid` error
 * [PackagesManifest] reports; a binding that is not a table, or whose `database` / `db-schema` / `dialect` is not a
 * string, is a `manifest-invalid` error on its line and is dropped, so its handle stays unbound. `dialect = "mssql"`
 * is read as `tsql` with a `manifest-schema-dialect` warning; any other unknown dialect warns and falls back to `tsql`.
 */
object SchemaBindings {
    /** The dialects a binding names (`semantics/src/manifest.ts` `VALID_DIALECTS`). */
    val DIALECTS: Set<String> = setOf("tsql", "postgres", "duckdb", "mysql", "bigquery")

    private val RESERVED = setOf("declared", "namespaces")
    private val KEYS = listOf("database", "db-schema", "dialect")

    fun read(manifest: Path): Pair<Map<String, SchemaBinding>, List<LoadReportIssue>> {
        if (Files.notExists(manifest)) return emptyMap<String, SchemaBinding>() to emptyList()
        val (parsed, invalid) = parseManifest(manifest)
        if (parsed == null) return emptyMap<String, SchemaBinding>() to invalid
        val schemas = parsed.get(listOf("schemas")) ?: return emptyMap<String, SchemaBinding>() to emptyList()
        val file = manifest.toString()
        if (schemas !is TomlTable) {
            return emptyMap<String, SchemaBinding>() to
                listOf(error(file, parsed.inputPositionOf(listOf("schemas"))?.line(), "[schemas] is not a table"))
        }
        val issues = mutableListOf<LoadReportIssue>()
        val bindings = linkedMapOf<String, SchemaBinding>()
        val handles = schemas.keySet().filterNot { it in RESERVED }
        for (handle in handles.sortedBy { schemas.inputPositionOf(listOf(it))?.line() ?: Int.MAX_VALUE }) {
            val table = schemas.get(listOf(handle))
            if (table !is TomlTable) {
                issues +=
                    error(
                        file,
                        schemas.inputPositionOf(listOf(handle))?.line(),
                        "[schemas.$handle] is not a table of database, db-schema and dialect",
                    )
                continue
            }
            val wrong =
                KEYS.filter { key ->
                    val value: Any? = table.get(listOf(key))
                    value != null && value !is String
                }
            if (wrong.isNotEmpty()) {
                wrong.forEach { key ->
                    issues +=
                        error(
                            file,
                            table.inputPositionOf(listOf(key))?.line(),
                            "[schemas.$handle].$key is not a string",
                        )
                }
                continue
            }
            val dialect: String? = table.getString(listOf("dialect"))
            if (dialect != null && dialect !in DIALECTS) {
                issues +=
                    LoadReportIssue(
                        file,
                        table.inputPositionOf(listOf("dialect"))?.line() ?: -1,
                        "manifest-schema-dialect",
                        LoadIssue.Severity.WARNING,
                        if (dialect == "mssql") {
                            "[schemas.$handle].dialect 'mssql' is read as 'tsql'."
                        } else {
                            "Unknown [schemas.$handle].dialect '$dialect'; expected ${DIALECTS.joinToString(", ")}. " +
                                "Falling back to tsql."
                        },
                    )
            }
            bindings[handle] =
                SchemaBinding(
                    handle = handle,
                    database = table.text("database"),
                    dbSchema = table.text("db-schema"),
                    dialect = dialect?.takeIf { it in DIALECTS } ?: "tsql",
                )
        }
        return bindings to issues
    }

    private fun TomlTable.text(key: String): String? {
        val value: String? = getString(listOf(key))
        return value?.ifEmpty { null }
    }

    private fun error(
        file: String,
        line: Int?,
        message: String,
    ) = LoadReportIssue(file, line ?: -1, "manifest-invalid", LoadIssue.Severity.ERROR, message)
}
