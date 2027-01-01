// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.project

import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttr.metadata.LoadOptions
import org.tatrman.ttr.metadata.LoadReport
import org.tatrman.ttr.metadata.LoadReportIssue
import org.tatrman.ttr.metadata.LoadResult
import org.tatrman.ttr.metadata.MetadataLoader
import org.tatrman.ttr.metadata.PackageLayout
import org.tatrman.ttr.metadata.PackagesManifest
import org.tatrman.ttr.metadata.SchemaBinding
import org.tatrman.ttr.metadata.SchemaBindings
import org.tatrman.ttr.metadata.WrittenNames
import org.tatrman.ttr.metadata.source.BuiltinStockSource
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadedFile
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.parser.model.QueryDef
import java.nio.file.Files
import java.nio.file.Path

/**
 * AU-export S1.5.4 (D-173): a TTR-P project's model, loaded as the services load it. Every model root the manifest
 * declares (`models/` and `[ttrp] extra-model-roots`, a missing one skipped) is one file source; the built-in stock
 * roles load ahead of them (`roles: [fact]` resolves as it does in Metadata); the automation stdlib is the
 * reconciler's own injection. The verdict is the [LoadReport] under the manifest's `[packages].layout`, read by
 * [PackagesManifest.read] (the reading the ttr-metadata CLI uses) — so a hartland-shaped repository
 * (`model/er/x.ttrm` declaring `package hartland` under `layout = "off"`) loads, and `strict` still refuses the
 * mismatch.
 */
object ProjectModel {
    /** The source id of root [index]: `ttrp` for the first, `ttrp-<i>` after it (the ids `ModelRepo` always used). */
    fun sourceId(index: Int): String = if (index == 0) "ttrp" else "ttrp-$index"

    /** The manifest's existing model roots, in declaration order, symlinks resolved (`Files.walk` does not follow a root link). */
    fun roots(manifest: TtrpManifest): List<Path> =
        existing(
            listOf(manifest.modelsRoot()) + manifest.extraModelRootPaths(),
        )

    /** `[packages].layout` of the manifest's `modeler.toml` and its issues; no file → `flexible`, no issue. */
    fun layout(manifest: TtrpManifest): Pair<PackageLayout, List<LoadReportIssue>> {
        val file = manifest.manifestDir.resolve("modeler.toml")
        return if (Files.isRegularFile(file)) {
            PackagesManifest.read(file)
        } else {
            PackageLayout.Flexible to
                emptyList()
        }
    }

    /** Where the schemas of the models are in the database, `[schemas.<handle>]` of `modeler.toml`, and its issues. */
    fun schemas(manifest: TtrpManifest): Pair<Map<String, SchemaBinding>, List<LoadReportIssue>> =
        SchemaBindings.read(manifest.manifestDir.resolve("modeler.toml"))

    /** The project model with its report; the manifest's own issues lead the report's. [written]: see [LoadOptions]. */
    fun load(
        manifest: TtrpManifest,
        written: WrittenNames? = null,
    ): Loaded {
        val (layout, layoutIssues) = layout(manifest)
        val (schemas, schemaIssues) = schemas(manifest)
        // Both read one file, so a file that is no TOML is one issue.
        val manifestIssues = (layoutIssues + schemaIssues).distinct()
        val roots = roots(manifest)
        val result = load(roots, layout, written, schemas)
        val report = requireNotNull(result.report)
        val sharedQueries = sharedQueryNames(result.files)
        val shared =
            sharedQueries.map { (name, found) ->
                val (_, last) = found.last()
                LoadReportIssue(
                    last.source.file,
                    last.source.line,
                    "duplicate-query",
                    LoadIssue.Severity.ERROR,
                    "the packages ${found.map { "`${it.first}`" }.distinct().joinToString(
                        " and ",
                    )} each have a query " +
                        "`$name`, and a recipe names a query without its package; give one of them another name",
                    last.source.column + 1,
                )
            }
        val twice = twiceInOneText(result.files)
        // The loader warns of every name that one text or two packages define twice; of a query it is an error already.
        val said =
            twice.map { it.file to it.line }.toSet() +
                sharedQueries.values.flatten().map { (_, query) -> query.source.file to query.source.line }
        val others = report.issues.filterNot { it.severity == LoadIssue.Severity.WARNING && isTwice(it, said) }
        val issues = manifestIssues + others + shared + twice
        return Loaded(result, report.copy(issues = issues), roots)
    }

    private fun isTwice(
        issue: LoadReportIssue,
        said: Set<Pair<String?, Int>>,
    ) = issue.code == "duplicate-qname" && (issue.file to issue.line) in said

    /** A query written again in the same text; the last one is what the model has, and the loader reports only other texts. */
    private fun twiceInOneText(files: Collection<LoadedFile>): List<LoadReportIssue> =
        files.flatMap { f ->
            f.definitions.filterIsInstance<QueryDef>().groupBy { it.name }.values.filter { it.size > 1 }.map { same ->
                val lines = same.joinToString(" and ") { "${it.source.line}" }
                val last = same.last().source
                LoadReportIssue(
                    last.file,
                    last.line,
                    "duplicate-query",
                    LoadIssue.Severity.ERROR,
                    "the query `${same.first().name}` is written ${same.size} times in this text, in the lines $lines",
                    last.column + 1,
                )
            }
        }

    /**
     * [roots] (existing directories) plus the stock roles, every root a peer, reported under [layout]. The tables get
     * the address in the database that [schemas] gives their handle.
     */
    fun load(
        roots: List<Path>,
        layout: PackageLayout,
        written: WrittenNames? = null,
        schemas: Map<String, SchemaBinding> = emptyMap(),
    ): LoadResult =
        MetadataLoader(
            listOf(BuiltinStockSource()) +
                existing(roots).mapIndexed { i, root ->
                    val id = sourceId(i)
                    FileBasedSource(
                        sourceId = id,
                        priority = ROOT_PRIORITY,
                        storage = LocalFsStorage(id = id, rootPath = root),
                        schemaBindings = schemas,
                    )
                },
        ).load(LoadOptions(strict = true, packageLayout = layout, written = written))

    /**
     * The queries of one name in more than one package, each with its package. A query's name in the model has no package,
     * so the loader keeps one of them; two in one package are a duplicate that it reports.
     */
    internal fun sharedQueryNames(files: Collection<LoadedFile>): Map<String, List<Pair<String, QueryDef>>> =
        queriesAgain(files).filterValues { found -> found.map { it.first }.distinct().size > 1 }

    /** The queries whose name is written more than once, each writing with its package. */
    internal fun queriesAgain(files: Collection<LoadedFile>): Map<String, List<Pair<String, QueryDef>>> =
        files
            .sortedBy { it.storageFile.path }
            .flatMap { f ->
                val space = if (f.schemaCode.equals("er", ignoreCase = true)) "er" else "${f.schemaCode}.${f.namespace}"
                f.definitions.filterIsInstance<QueryDef>().map {
                    (space.lowercase() to it.name) to ((f.declaredPackage ?: f.computedPackage) to it)
                }
            }.groupBy({ it.first }, { it.second })
            // Two roots of which one holds the other read a text twice.
            .mapValues { (_, found) -> found.distinctBy { (_, q) -> q.source.file to q.source.offsetStart } }
            .filterValues { it.size > 1 }
            .mapKeys { it.key.second }

    /** The roots' priority: one for all, as the services give theirs, so a qname two roots define is a duplicate. */
    const val ROOT_PRIORITY = 100

    private fun existing(roots: List<Path>): List<Path> =
        roots
            .filter { Files.isDirectory(it) }
            .map { runCatching { it.toRealPath() }.getOrDefault(it.toAbsolutePath().normalize()) }
            .distinct()

    data class Loaded(
        val result: LoadResult,
        val report: LoadReport,
        val roots: List<Path>,
    ) {
        val ok: Boolean get() = result.model != null && report.ok

        /** The report's errors, one per line, paths relative to [base]. */
        fun errors(base: Path): String {
            val real = runCatching { base.toRealPath() }.getOrDefault(base)
            return report.issues
                .filter { it.severity == LoadIssue.Severity.ERROR }
                .joinToString("\n") { issue ->
                    val file =
                        issue.file?.let { f ->
                            runCatching {
                                val p = Path.of(f)
                                if (p.isAbsolute && p.startsWith(real)) real.relativize(p).toString() else f
                            }.getOrDefault(f)
                        } ?: "<loader>"
                    val at = if (issue.line > 0) ":${issue.line}" else ""
                    "$file$at: ${issue.code}: ${issue.message}"
                }
        }
    }
}
