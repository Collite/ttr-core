// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadedFile
import org.tatrman.ttr.metadata.source.SourceSnapshot
import org.tatrman.ttr.metadata.source.underRoot
import org.tatrman.ttr.semantics.duplicateDefinitions
import org.tatrman.ttr.semantics.SymbolTable

/** Package-declaration mismatch policy from `modeler.toml`, matching the TypeScript lint. */
enum class PackageLayout { Flexible, Strict, Off }

/** Opt-in validation for a checkout gate; does not change model construction or registry swap policy. */
data class LoadOptions(
    val strict: Boolean = false,
    val packageLayout: PackageLayout = PackageLayout.Flexible,
    /** What the project's documents write; null when the caller has no documents, and then every name is accepted. */
    val written: WrittenNames? = null,
)

/** The workflows and the recipes of a project by name. No model file holds them, and its worlds name them. */
data class WrittenNames(
    val workflows: Set<String>,
    val recipes: Set<String>,
)

data class LoadReportIssue(
    val file: String?,
    val line: Int,
    val code: String,
    val severity: LoadIssue.Severity,
    val message: String,
    /** 1-based where the issue knows one (MW S3.5, `lint --format github`); -1 otherwise. */
    val column: Int = -1,
)

/** A successfully parsed input document. [objects] counts its authored top-level definitions. */
data class LoadSource(
    val sourceId: String,
    val path: String,
    val objects: Int,
)

data class LoadReport(
    val issues: List<LoadReportIssue> = emptyList(),
    val droppedFiles: List<String> = emptyList(),
    val sources: List<LoadSource> = emptyList(),
) {
    val ok: Boolean get() = issues.none { it.severity == LoadIssue.Severity.ERROR }

    companion object {
        internal fun collect(
            snapshots: List<SourceSnapshot>,
            issues: List<LoadIssue>,
            options: LoadOptions,
        ): LoadReport {
            val dropped =
                snapshots
                    .flatMap { it.droppedFiles }
                    .map { it.file }
                    .distinct()
                    .sorted()
            val reportIssues =
                issues.mapNotNull { issue ->
                    val severity =
                        if (issue.category == LoadIssue.Category.PACKAGE_MISMATCH) {
                            when (options.packageLayout) {
                                PackageLayout.Off -> return@mapNotNull null
                                PackageLayout.Flexible -> LoadIssue.Severity.WARNING
                                PackageLayout.Strict -> LoadIssue.Severity.ERROR
                            }
                        } else {
                            issue.severity
                        }
                    LoadReportIssue(
                        issue.file,
                        issue.line,
                        if (issue.file in
                            dropped
                        ) {
                            "dropped-file"
                        } else {
                            issue.category.name
                                .lowercase()
                                .replace('_', '-')
                        },
                        severity,
                        issue.message,
                        issue.column,
                    )
                }
            // A FileBasedSource stores objects in maps, so duplicates within it have already been
            // overwritten before ModelReconciler sees them. Reuse the canonical symbol identities and
            // the Validator's inline-binding / concept-sugar exemptions over the retained ASTs.
            // Different source priorities deliberately override each other; only peers are duplicates.
            val byPriority = snapshots.groupBy { it.priority }.values
            val duplicates =
                byPriority.flatMap { peers ->
                    val symbols = SymbolTable()
                    peers.flatMap { it.loadedFiles }.forEach { file ->
                        symbols.upsertDocument(
                            file.storageFile.path,
                            file.definitions,
                            file.schemaCode,
                            file.namespace,
                            packageName = file.declaredPackage ?: file.computedPackage,
                        )
                    }
                    val sourceNames =
                        peers.flatMap { it.loadedFiles }.associate { it.storageFile.path to shown(it) }
                    duplicateDefinitions(symbols.duplicates()) { entry ->
                        "${sourceNames[entry.documentUri] ?: entry.documentUri}:${entry.source.line}"
                    }.map { diagnostic ->
                        LoadReportIssue(
                            diagnostic.source.file,
                            diagnostic.source.line,
                            "duplicate-qname",
                            LoadIssue.Severity.ERROR,
                            diagnostic.message,
                            diagnostic.source.column + 1,
                        )
                    }
                }
            // Of a schema, and in two texts of one package, it is an error already, and one name is not both.
            val errors =
                (reportIssues + duplicates)
                    .filter { it.code == "duplicate-qname" && it.severity == LoadIssue.Severity.ERROR }
                    .map { it.file to it.line }
                    .toSet()
            val again =
                (snapshots.flatMap { twiceInOneText(it) } + byPriority.flatMap { inSeveralPackages(it) })
                    .filterNot { (it.file to it.line) in errors }
            return LoadReport(
                issues = (reportIssues + duplicates + again).distinct(),
                droppedFiles = dropped,
                sources =
                    snapshots
                        .flatMap { snapshot ->
                            snapshot.loadedFiles.map {
                                LoadSource(snapshot.sourceId, it.storageFile.path, it.definitions.size)
                            }
                        }.sortedBy { it.path },
            )
        }

        /** Where a message says that [file] is: below the directory of its root. */
        private fun shown(file: LoadedFile): String =
            file.storageFile.let { listOfNotNull(it.rootPath?.fileName?.toString(), it.underRoot()).joinToString("/") }

        /** The kinds of which the reconciler refuses one name in two sources of one priority, in whatever packages. */
        private val REFUSED_BETWEEN_SOURCES = setOf("table", "entity", "role", "drill map")

        /**
         * One name in several packages of [peers], of which the model has one, for it keeps no package in the name of a
         * table, an entity and most other objects. The symbol table tells the packages apart, so [duplicateDefinitions]
         * does not see it. The message has no line, for a line that moves is no new finding.
         */
        private fun inSeveralPackages(peers: List<SourceSnapshot>): List<LoadReportIssue> {
            // Two roots of which one holds the other read a text twice.
            val read =
                peers
                    .flatMap { source -> source.loadedFiles.map { it to source.sourceId } }
                    .distinctBy { (file, _) -> file.storageFile.path to file.definitions }
            val sourceOf = read.associate { (file, source) -> file.storageFile to source }
            return FileBasedSource
                .inSeveralPackages(read.map { it.first })
                .filterNot { found ->
                    found.first().kind in REFUSED_BETWEEN_SOURCES &&
                        found.map { sourceOf[it.file.storageFile] }.distinct().size > 1
                }.map { found ->
                    val last = found.last()
                    val files = found.joinToString(", ") { shown(it.file) }
                    val packages =
                        found.joinToString(" and ") {
                            if (it.pkg.isEmpty()) "a text without a package" else "the package `${it.pkg}`"
                        }
                    LoadReportIssue(
                        last.definition.source.file,
                        last.definition.source.line,
                        "duplicate-qname",
                        LoadIssue.Severity.WARNING,
                        "$packages each define the ${last.kind} `${last.definition.name}` ($files); the model keeps " +
                            "no package in this name and has one of them, so give one another name",
                        last.definition.source.column + 1,
                    )
                }
        }

        /**
         * The definitions of one name in one text, of which the model has one. A symbol table has one entry of a name for
         * each document as well, so every definition is a document of its own here. A model text that loads today still
         * does, so this is a warning; it is to become an error.
         */
        private fun twiceInOneText(snapshot: SourceSnapshot): List<LoadReportIssue> =
            snapshot.loadedFiles.flatMap { file ->
                val symbols = SymbolTable()
                file.definitions.forEachIndexed { i, definition ->
                    symbols.upsertDocument(
                        "$i",
                        listOf(definition),
                        file.schemaCode,
                        file.namespace,
                        packageName = file.declaredPackage ?: file.computedPackage,
                    )
                }
                val whole = symbols.duplicates().filter { d -> d.entries.all { it.parent == null } }
                whole.filter { duplicateDefinitions(listOf(it)).isNotEmpty() }.map { d ->
                    val same = d.entries.filter { it.cnOrigin == null }
                    val lines = same.map { "${it.source.line}" }
                    val last = same.last()
                    LoadReportIssue(
                        last.source.file,
                        last.source.line,
                        "duplicate-qname",
                        LoadIssue.Severity.WARNING,
                        "`${last.name}` is defined ${same.size} times in this text, in the lines " +
                            "${lines.dropLast(
                                1,
                            ).joinToString(", ")} and ${lines.last()}, and the model has one of them; " +
                            "keep one, for this will be an error in a later version",
                        last.source.column + 1,
                    )
                }
            }
    }
}
