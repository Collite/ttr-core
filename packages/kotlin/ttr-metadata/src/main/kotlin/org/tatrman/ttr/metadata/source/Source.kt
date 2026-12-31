// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.source

import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.AreaRecord
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AttributeJoinPair
import org.tatrman.ttr.metadata.model.Cardinality
import org.tatrman.ttr.metadata.model.DbColumn
import org.tatrman.ttr.metadata.model.DbForeignKey
import org.tatrman.ttr.metadata.model.DbProcedure
import org.tatrman.ttr.metadata.model.DbProcedureParameter
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.DbView
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2CncRoleMapping
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.Er2DbRelationMapping
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.LocalizedText
import org.tatrman.ttr.metadata.model.LocalizedTextList
import org.tatrman.ttr.metadata.model.MappingSource
import org.tatrman.ttr.metadata.model.WhereFilter
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.ParameterDirection
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.QueryParameterDef
import org.tatrman.ttr.metadata.model.Relation
import org.tatrman.ttr.metadata.model.Role
import org.tatrman.ttr.metadata.model.SearchHints
import org.tatrman.ttr.metadata.model.TableChangeSemantics
import org.tatrman.ttr.parser.diagnostics.DiagnosticCode
import org.tatrman.ttr.parser.loader.ParseError
import org.tatrman.ttr.parser.loader.ParseWarning
import org.tatrman.ttr.parser.loader.TtrLoader
import org.tatrman.ttr.parser.model.AreaDef
import org.tatrman.ttr.parser.model.ColumnDef as TtrColumnDef
import org.tatrman.ttr.parser.model.Definition
import org.tatrman.ttr.parser.model.EntityDef
import org.tatrman.ttr.parser.model.Er2CncRoleDef
import org.tatrman.ttr.parser.model.Er2DbAttributeDef
import org.tatrman.ttr.parser.model.Er2DbEntityDef
import org.tatrman.ttr.parser.model.Er2DbRelationDef
import org.tatrman.ttr.parser.model.FkDef
import org.tatrman.ttr.parser.model.LocalizedStringValue
import org.tatrman.ttr.parser.model.BindingColumnBareId
import org.tatrman.ttr.parser.model.BindingColumnObject
import org.tatrman.ttr.parser.model.BindingPropertyBareId
import org.tatrman.ttr.parser.model.BindingPropertyBlock
import org.tatrman.ttr.parser.model.PropertyValue
import org.tatrman.ttr.parser.model.ProcedureDef
import org.tatrman.ttr.parser.model.QueryDef
import org.tatrman.ttr.parser.model.Reference as TtrReference
import org.tatrman.ttr.parser.model.RelationDef
import org.tatrman.ttr.parser.model.RoleDef
import org.tatrman.ttr.parser.model.TableDef
import org.tatrman.ttr.parser.model.TaggedBlockValue
import org.tatrman.ttr.parser.model.TargetObjectValue
import org.tatrman.ttr.parser.model.TargetReferenceValue
import org.tatrman.ttr.parser.model.TargetValue
import org.tatrman.ttr.parser.model.SemanticsBlock
import org.tatrman.ttr.parser.model.SourceLocation
import org.tatrman.ttr.parser.model.ViewDef
import org.tatrman.ttr.semantics.kindOf
import org.tatrman.ttr.semantics.modelForKind
import org.tatrman.ttr.semantics.semanticsblock.ResolvedAttributeSemantics
import org.tatrman.ttr.semantics.semanticsblock.ResolvedEntitySemantics
import org.tatrman.ttr.semantics.semanticsblock.SymbolRef
import org.tatrman.ttr.semantics.semanticsblock.ResolvedSemantics
import org.tatrman.ttr.semantics.semanticsblock.SemanticsAnalyzer
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.charset.CharacterCodingException
import java.nio.file.FileSystemException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * One contributor of model fragments.
 *
 * Round 4 §4.C: orthogonal Storage × Parser × LiveDatabase sources. The
 * Phase 1.2 v1.2 MVP ships [FileBasedSource] backed by [DslParser] over
 * [LocalFsStorage]. Future work plugs in `GitArchiveStorage`, `S3Storage`,
 * `LiveDatabaseSource`, `YamlImportParser` without changing this surface.
 */
fun interface ModelSource {
    fun load(): SourceSnapshot
}

/**
 * One source's contribution. Reconciler merges multiple snapshots into a
 * single [org.tatrman.ttr.metadata.model.Model].
 */
data class SourceSnapshot(
    val sourceId: String,
    val priority: Int,
    val version: String,
    val tables: Map<QualifiedName, DbTable> = emptyMap(),
    val views: Map<QualifiedName, DbView> = emptyMap(),
    val procedures: Map<QualifiedName, DbProcedure> = emptyMap(),
    val foreignKeys: Map<QualifiedName, DbForeignKey> = emptyMap(),
    val entities: Map<QualifiedName, Entity> = emptyMap(),
    val relations: Map<QualifiedName, Relation> = emptyMap(),
    val mappings: List<org.tatrman.ttr.metadata.model.Mapping> = emptyList(),
    val queries: Map<QualifiedName, Query> = emptyMap(),
    /** Phase 2.2 — `cnc.role.*` objects contributed by this source. */
    val roles: Map<QualifiedName, Role> = emptyMap(),
    /** v2.2 — `def drill_map` objects (namespace `query.drill.*`). */
    val drillMaps: Map<QualifiedName, org.tatrman.ttr.metadata.model.DrillMap> = emptyMap(),
    /** Golem P4 S4.2 — `def area` blocks from `.ttrm` files, keyed by bare area name. */
    val areas: Map<String, AreaRecord> = emptyMap(),
    /** Grammar 0.14 — `def schema` row schemas, keyed by package-qualified name. */
    val rowSchemas: Map<String, org.tatrman.ttr.metadata.model.RowSchemaRecord> = emptyMap(),
    /** v4.1 world model (M2) — `def world` objects, keyed by world qname. */
    val worlds: Map<QualifiedName, org.tatrman.ttr.metadata.model.World> = emptyMap(),
    /** Grammar 0.16 — the automation tier (`model automation` objects + automation roles), keyed by qname. */
    val automation: Map<QualifiedName, org.tatrman.ttr.metadata.model.AutomationObject> = emptyMap(),
    /** Grammar 0.17 — the conceptual tier, built over this source's files as one project ([CnBuilder]). */
    val cn: org.tatrman.ttr.metadata.model.CnSchema =
        org.tatrman.ttr.metadata.model
            .CnSchema(),
    val warnings: List<LoadWarning> = emptyList(),
    val errors: List<LoadWarning> = emptyList(),
    /**
     * Phase 2.2 — qnames this source treats as protected. The reconciler
     * rejects any later source that attempts to redefine one of these qnames.
     * Used by the built-in stock-roles source to lock `cnc.role.fact` etc.
     */
    val protectedQnames: Set<QualifiedName> = emptySet(),
    /**
     * Per-file context collected during load. Used by the reconciler to run
     * reference resolution across all files at once (post-load pass).
     * Each entry carries the computed package (from directory path),
     * declared package (from `package` directive, may be null), imports,
     * and the raw definitions before they are turned into model objects.
     */
    val loadedFiles: List<LoadedFile> = emptyList(),
    /**
     * VL contracts V-37 — the layout files under the model root: every `.ttrg` with its sibling `.ttrl`
     * when present, or a yaml source's authored `layouts/**/*.yaml` / `.yml` (MW S4.3). Collected and read
     * with the model files (one listing, one version) but never parsed as
     * model: they become the registry's `LayoutIndex` at the swap. Empty unless the source was asked for
     * them ([FileBasedSource]'s `layouts`).
     */
    val layoutFiles: List<LayoutFileRef> = emptyList(),
    /** Parse failures that removed an entire file; retained separately for strict load reports. */
    val droppedFiles: List<LoadWarning> = emptyList(),
    /**
     * The source's typed load issues, each with its own severity: the md-hop ones, and from SB S1.1 the INFO notice of a
     * namespace whose tables got no `db-schema` beside a bound one (SB-C2). [org.tatrman.ttr.metadata.MetadataLoader] reports them all.
     */
    val mdHopIssues: List<org.tatrman.ttr.metadata.LoadIssue> = emptyList(),
    val mdHopAnalysis: MdHopAnalysis? = null,
    /** Raw root export sidecars, captured with this source version; callers parse public fields only. */
    val exportSidecars: Map<String, String> = emptyMap(),
)

/**
 * One layout file (VL V-37): a native VL YAML document (MW S4.3), or a `.ttrg` and its optional `.ttrl` sidecar, read in
 * the same load as the model they lay out. [source] is the `.ttrg`'s path under the model root, `/`-separated
 * (`layouts/sales.ttrg`) — the form the catalog reports; [sidecarSource] the same for the `.ttrl`.
 */
data class LayoutFileRef(
    val path: String,
    val source: String,
    val content: String,
    val sidecarPath: String? = null,
    val sidecarContent: String? = null,
    val sidecarSource: String? = null,
    /** set when the `.ttrg` or its sidecar could not be read; [content] is then empty (V-38: an issue, not a failed load) */
    val unreadable: LayoutReadFailure? = null,
    /** MW S4.3: only yaml sources collect the native VL format. TTR/sidecar behaviour stays the default. */
    val format: LayoutFileFormat = LayoutFileFormat.TTRG,
) {
    /** The 0.22.10 JVM constructor, including its default-argument bridge (review-388 F5). */
    constructor(
        path: String,
        source: String,
        content: String,
        sidecarPath: String? = null,
        sidecarContent: String? = null,
        sidecarSource: String? = null,
        unreadable: LayoutReadFailure? = null,
    ) : this(path, source, content, sidecarPath, sidecarContent, sidecarSource, unreadable, LayoutFileFormat.TTRG)
}

enum class LayoutFileFormat { TTRG, YAML }

/** Why a layout file could not be read: [source] is the file's path under the model root (the `.ttrg` or the `.ttrl`). */
data class LayoutReadFailure(
    val source: String,
    val reason: String,
)

data class LoadWarning(
    val sourceId: String,
    val file: String,
    val line: Int,
    val column: Int,
    val message: String,
)

// =============================================================================
// Storage layer
// =============================================================================

interface ModelStorage {
    val id: String

    fun fetchVersion(): String

    /**
     * The version of what a load of the files with [extensions] reads. A storage whose version covers every
     * file (a git commit, an archive id) ignores [extensions]; one that hashes files ([LocalFsStorage]) hashes
     * only those, so a file nobody loads (a designer's `.ttrl` write) never makes a new version. An extension
     * matches by suffix (`endsWith(".$ext")`), so a dotted one such as `sources.json` names `<x>.sources.json` only.
     */
    fun fetchVersion(extensions: List<String>): String = fetchVersion()

    /** Files whose name ends in `.<ext>` for one of [extensions] (a suffix match, dotted extensions included). */
    fun listFiles(
        extensions: List<String>,
        prefixes: List<String> = emptyList(),
    ): List<StorageFile>

    fun read(file: StorageFile): String
}

data class StorageFile(
    val path: String,
    val sizeBytes: Long,
    val rootPath: Path? = null,
)

data class LoadedFile(
    val storageFile: StorageFile,
    val computedPackage: String,
    val declaredPackage: String?,
    val imports: List<org.tatrman.ttr.parser.model.ImportStatement>,
    val definitions: List<org.tatrman.ttr.parser.model.Definition>,
    val schemaCode: String,
    val namespace: String,
    /** v4.4 — a `model lexicon locale <id>` unit's locale (the cn lexicon links carry it); null otherwise. */
    val locale: String? = null,
)

/** A definition of [file], with its package and its [kind] as a message says it. */
internal data class PackagedDefinition(
    val pkg: String,
    val kind: String,
    val definition: Definition,
    val file: LoadedFile,
)

private fun listFilesMatching(
    rootPath: Path,
    extensions: List<String>,
    prefixes: List<String>,
): List<StorageFile> =
    filesUnder(rootPath, extensions)
        .filter { file ->
            prefixes.isEmpty() || prefixes.any { prefix -> file.fileName.toString().startsWith(prefix) }
        }.map { StorageFile(path = it.toString(), sizeBytes = Files.size(it), rootPath = rootPath) }

/**
 * The files under [root] whose name ends in `.<ext>` for one of [extensions], sorted by their path. A folder `.git` is
 * passed over, for Git makes and removes files there at any time: a walk that has seen one and then asks for it ends
 * with an error. A file that is gone anywhere else ends the walk, so nobody gets fewer files without a word.
 */
private fun filesUnder(
    root: Path,
    extensions: List<String>,
): List<Path> {
    val found = mutableListOf<Path>()

    fun isOfGit(path: Path) = path != root && path.fileName.toString() == ".git"

    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                dir: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult = if (isOfGit(dir)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                val isNamedSo = extensions.any { file.fileName.toString().endsWith(".$it") }
                // The [attrs] of a link are its own, so the disk is asked where it leads. For a file it is not asked
                // again: one that is gone by now ends the load when its size or its time is read.
                if (isNamedSo && (attrs.isRegularFile || Files.isRegularFile(file))) found.add(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(
                file: Path,
                exc: IOException,
            ): FileVisitResult =
                when {
                    isOfGit(file) -> FileVisitResult.CONTINUE
                    file == root -> throw exc
                    else -> throw UncheckedIOException(exc)
                }

            override fun postVisitDirectory(
                dir: Path,
                exc: IOException?,
            ): FileVisitResult = if (exc == null) FileVisitResult.CONTINUE else throw UncheckedIOException(exc)
        },
    )
    return found.sorted()
}

/** What a [FileBasedSource] load reads as model. */
internal val MODEL_EXTENSIONS = listOf("ttr", "ttrm")

/** What a [FileBasedSource] asked for layouts reads besides: the layout files (VL V-37). */
internal val MODEL_AND_LAYOUT_EXTENSIONS = MODEL_EXTENSIONS + listOf("ttrg", "ttrl")

internal fun StorageFile.extension(): String = path.substringAfterLast('/').substringAfterLast('.', "")

/** The file's path under its storage root, `/`-separated; the bare path when the storage has no root. */
internal fun StorageFile.underRoot(): String {
    val root = rootPath ?: return path
    return runCatching { root.relativize(Path.of(path)).joinToString("/") }.getOrDefault(path)
}

/**
 * Read every `.ttr`/`.ttrm` file under [rootPath] (and, when a load asks, the layout files, VL V-37). Recursive, but
 * for the folders `.git`.
 */
class LocalFsStorage(
    override val id: String,
    private val rootPath: Path,
) : ModelStorage {
    // M1 fix: the kantheon original hashed only `.ttr`, so a change to a
    // `.ttrm`-only file (the tatrman model extension, CLAUDE.md v3.0) would not
    // bump the version and the refresher would miss it. Hash both extensions.
    override fun fetchVersion(): String = fetchVersion(MODEL_EXTENSIONS)

    // VL: the layout files only when the load reads them — a designer's `.ttrg`/`.ttrl` write must not make a
    // new model version (and a `ttrm/modelChanged` to every client) where nobody serves layouts.
    // By suffix, as listing matches (review-260 F5): `sources.json` hashes sidecars, not every `.json`.
    override fun fetchVersion(extensions: List<String>): String =
        filesUnder(rootPath, extensions)
            .joinToString(separator = ";") { "$it=${Files.getLastModifiedTime(it).toMillis()}" }
            .let { it.hashCode().toString(16) }

    override fun listFiles(
        extensions: List<String>,
        prefixes: List<String>,
    ): List<StorageFile> = listFilesMatching(rootPath, extensions, prefixes)

    override fun read(file: StorageFile): String = Files.readString(Path.of(file.path))
}

/** The model text [file]; one that is no UTF-8 is refused by the name of its file. A layout file has words of its own. */
private fun ModelStorage.modelText(file: StorageFile): String =
    try {
        read(file)
    } catch (e: CharacterCodingException) {
        throw FileSystemException(file.path, null, "it is no UTF-8 text").initCause(e)
    }

/** Read every `.ttr` resource matching [resourcePrefix] from the classpath. */
class ClasspathStorage(
    override val id: String,
    private val resourcePrefix: String,
) : ModelStorage {
    override fun fetchVersion(): String = "$resourcePrefix-classpath-static"

    override fun listFiles(
        extensions: List<String>,
        prefixes: List<String>,
    ): List<StorageFile> {
        val cl = Thread.currentThread().contextClassLoader
        val rootUrl = cl.getResource(resourcePrefix) ?: return emptyList()
        if (rootUrl.protocol != "file") return emptyList()
        return listFilesMatching(Path.of(rootUrl.toURI()), extensions, prefixes)
    }

    override fun read(file: StorageFile): String = Files.readString(Path.of(file.path))
}

// =============================================================================
// File-based source — composes Storage + DslParser
// =============================================================================

class FileBasedSource(
    private val sourceId: String,
    private val priority: Int,
    private val storage: ModelStorage,
    private val schemaCodeOverride: String? = null,
    /**
     * VL V-37 — also collect the layout files (`.ttrg` + `.ttrl`) as [SourceSnapshot.layoutFiles]. Off by
     * default: only a process that serves layouts (Veles) asks, so no other consumer reads them, builds a layout
     * index from them, or gets a new version when one is written.
     */
    private val layouts: Boolean = false,
    private val allMdHopIssues: Boolean = false,
    /**
     * SB-C2/C3 — the `[schemas.<handle>]` bindings of this source's own `modeler.toml`
     * ([org.tatrman.ttr.metadata.SchemaBindings.read]), keyed by handle. Each db table takes the binding of its own
     * namespace as its `database` / `dbSchema`. Empty by default: every table stays unbound and the load is as before.
     */
    private val schemaBindings: Map<String, org.tatrman.ttr.metadata.SchemaBinding> = emptyMap(),
) : ModelSource {
    /** Null: the `.ttrm` path, unchanged. MW S3.4: the `yaml` source kind supplies its files' ASTs ([YamlFileSource]). */
    private var reader: ModelFileReader? = null

    /** The 0.22.18 JVM constructor, including its default-argument bridge: a source without bindings (SB-C7). */
    constructor(
        sourceId: String,
        priority: Int,
        storage: ModelStorage,
        schemaCodeOverride: String? = null,
        layouts: Boolean = false,
        allMdHopIssues: Boolean = false,
    ) : this(sourceId, priority, storage, schemaCodeOverride, layouts, allMdHopIssues, emptyMap())

    internal constructor(
        sourceId: String,
        priority: Int,
        storage: ModelStorage,
        layouts: Boolean,
        allMdHopIssues: Boolean,
        reader: ModelFileReader,
    ) : this(sourceId, priority, storage, null, layouts, allMdHopIssues, emptyMap()) {
        this.reader = reader
    }

    override fun load(): SourceSnapshot {
        val reader = reader
        val extensions =
            (if (layouts) MODEL_AND_LAYOUT_EXTENSIONS else MODEL_EXTENSIONS) + listOf("toml", "yaml") +
                reader?.extensions.orEmpty()
        val version = storage.fetchVersion(extensions)
        // Golem P4 S4.2 — area files carry a `.ttrm` extension (directive-less,
        // `def area` blocks). Walk both so they load alongside the model `.ttr` files.
        // VL V-37 — the layout files ride the same listing (a git storage fetches on every call, so a
        // second one could see another commit); they are collected, never parsed as model.
        val listed = storage.listFiles(extensions)
        val exportSidecars =
            listed
                .filter { it.underRoot() in setOf("connections.toml", "renames.yaml") }
                .associate { it.underRoot() to storage.read(it) }
        val read = reader?.read(listed, storage, sourceId)
        val layoutFiles =
            if (layouts) collectLayoutFiles(listed, storage, read?.includesLayout ?: { true }) else emptyList()
        val warnings = mutableListOf<LoadWarning>()
        val errors = mutableListOf<LoadWarning>()
        val loadedFiles = mutableListOf<LoadedFile>()
        val droppedFiles = mutableListOf<LoadWarning>()

        val tables = mutableMapOf<QualifiedName, DbTable>()
        val views = mutableMapOf<QualifiedName, DbView>()
        val procedures = mutableMapOf<QualifiedName, DbProcedure>()
        val foreignKeys = mutableMapOf<QualifiedName, DbForeignKey>()
        val entities = mutableMapOf<QualifiedName, Entity>()
        val relations = mutableMapOf<QualifiedName, Relation>()
        val mappings = mutableListOf<org.tatrman.ttr.metadata.model.Mapping>()
        val explicitBindingRefs = mutableMapOf<Int, ExplicitBindingRefs>()
        val queries = mutableMapOf<QualifiedName, Query>()
        val shortQueryTargets = mutableSetOf<String>()
        val unanchoredColumns = mutableMapOf<String, QualifiedName>()
        val roles = mutableMapOf<QualifiedName, Role>()
        val drillMaps = mutableMapOf<QualifiedName, org.tatrman.ttr.metadata.model.DrillMap>()
        val areas = mutableMapOf<String, AreaRecord>()
        val rowSchemas = mutableMapOf<String, org.tatrman.ttr.metadata.model.RowSchemaRecord>()
        val worlds = mutableMapOf<QualifiedName, org.tatrman.ttr.metadata.model.World>()
        val automation = mutableMapOf<QualifiedName, org.tatrman.ttr.metadata.model.AutomationObject>()

        val parsed =
            read?.let { read ->
                errors += read.errors
                warnings += read.warnings
                droppedFiles += read.dropped
                read.files.asSequence()
            } ?: listed.filter { it.extension() in MODEL_EXTENSIONS }.asSequence().map { file ->
                ParsedFile(file, TtrLoader.parseString(storage.modelText(file), fileLabel = file.path))
            }
        for ((file, pr) in parsed) {
            errors += pr.errors.map { it.toLoadWarning(sourceId) }
            warnings += pr.warnings.map { it.toLoadWarning(sourceId) }
            if (!pr.ok) {
                droppedFiles += pr.errors.first().toLoadWarning(sourceId)
                continue
            }

            // Grounding Phase 1 (grammar 4.2) — resolve `semantics { … }` blocks
            // document-locally. `resolved` carries only diagnostics-free elements
            // (degrade, don't fail); each TTR-SEM-2xx diagnostic surfaces as a load
            // error that LoadIssue categorizes as SEMANTICS_INVALID (T5.4).
            //
            // ⛑ …every one EXCEPT the MS deprecation. `SemanticsDiagnostic` carries no severity,
            // so this loop could assume all of them were errors — true until MS-P1·S1 added
            // TTR-SEM-218, which contracts §4 rules a WARNING ("a deprecation is advice about
            // style, not a defect in the model"). Left in `errors` it would fail the load of
            // every estate still writing `nameAttribute:` — the exact behaviour change MS
            // promises silent estates will not see.
            val semanticsAnalysis = SemanticsAnalyzer.analyzeSemantics(pr.definitions)
            for (d in semanticsAnalysis.diagnostics) {
                val issue =
                    LoadWarning(
                        sourceId = sourceId,
                        file = file.path,
                        line = d.source.line,
                        column = oneBased(d.source.column),
                        message = "${d.code.id}: ${d.message}",
                    )
                if (d.code == DiagnosticCode.SemLegacyMentionDeprecated) warnings += issue else errors += issue
            }
            val semanticsResolved = semanticsAnalysis.resolved

            // yaml-converter-inline-split Stage 3 / item 2: a file with no model
            // directive is directive-less — each def derives its schema+namespace from
            // its kind (see [schemaNamespaceForKind]). The published symbol table also
            // derives per-kind from an empty file schema, so LoadedFile carries "".
            // NOTE (2026-07-05, modeler 0.8.4 / grammar 4.0 qname-redesign): the AST
            // renamed `schemaDirective: SchemaDirective(schemaCode, namespace)` →
            // `modelDirective: ModelDirective(modelCode, schema)` — the directive is now
            // `model <code> (schema <id>)?`. Same semantics, new spelling.
            val directiveSchema = schemaCodeOverride ?: pr.modelDirective?.modelCode
            val directiveLess = directiveSchema == null
            val schemaCode = directiveSchema ?: ""
            val namespace =
                if (directiveLess) "" else (pr.modelDirective?.schema ?: defaultNamespaceFor(directiveSchema!!))
            val declaredPackage = pr.packageName
            val computedPackage = computePackageFromPath(file, storage)
            if (declaredPackage != null && declaredPackage != computedPackage) {
                errors +=
                    LoadWarning(
                        sourceId = sourceId,
                        file = file.path,
                        line = -1,
                        column = -1,
                        message =
                            "ttr/package-declaration-mismatch: declared '$declaredPackage' != directory computed '$computedPackage'",
                    )
            }

            declaredPackage?.let(Reference::schemaWord)?.let { word ->
                val at = pr.packageSource
                errors +=
                    LoadWarning(
                        sourceId = sourceId,
                        file = at?.file ?: file.path,
                        line = at?.line ?: -1,
                        column = at?.let { oneBased(it.column) } ?: -1,
                        message =
                            "ttr/package-schema-word: the part '$word' of the package '$declaredPackage' is the name " +
                                "of a schema, so a path with this package in front is read as another name; give " +
                                "that part another name",
                    )
            }

            // A5 Task 4 — wrong-file-kind: a def must belong to the model its file declares.
            // The model is `modelForKind` (Kinds.kt) — the one kind→model map the symbol table
            // keys on — so the check cannot drift from it: a `query` belongs under `model db`
            // (ttr-core#193) and under `model er` (a logical query, LQ L-1), a `drill_map` under
            // `model db`, an `er2cnc_role` under `model cnc`. Only the db/er/cnc models are
            // checked. See Stage 09 decision record.
            // Directive-less files (Stage 3) legitimately mix kinds (db.ttr holds tables +
            // queries; er.ttr holds entities + relations; cnc.ttr holds roles + er2cnc),
            // so the check applies only when a schema is declared.
            if (!directiveLess && schemaCode.lowercase() in setOf("db", "er", "cnc")) {
                val fileModel = schemaCode.lowercase()
                for (def in pr.definitions) {
                    // Tier-neutral defs are legal beside any directive, so they are never a
                    // wrong-file-kind: a `def schema` row schema (grammar 0.14), a `def area`
                    // (a model slice the loader does not load) and the `def project` file header.
                    if (def is org.tatrman.ttr.parser.model.SchemaDef ||
                        def is AreaDef ||
                        def is org.tatrman.ttr.parser.model.ProjectDef
                    ) {
                        continue
                    }
                    val defKind = definitionKind(def)
                    // A lexicon entry belongs to `model lexicon`, a model `modelForKind` does not know.
                    val defModel =
                        if (def is org.tatrman.ttr.parser.model.LexiconEntryDef) {
                            "lexicon"
                        } else {
                            modelForKind(kindOf(def), fileModel)
                        }
                    if (defModel != fileModel) {
                        errors +=
                            LoadWarning(
                                sourceId = sourceId,
                                file = file.path,
                                line = -1,
                                column = -1,
                                message =
                                    "ttr/wrong-file-kind: '$defKind' definition not allowed in 'schema $schemaCode' file",
                            )
                    }
                }
            }
            for (def in pr.definitions) {
                // Golem P4 S4.2 — `def area` blocks live in directive-less `.ttrm` files and
                // are not model objects (no qname / schema). Intercept them before the
                // schema/namespace derivation and stash them on the snapshot's `areas` map.
                if (def is AreaDef) {
                    areas[def.name] =
                        AreaRecord(
                            def.name,
                            def.description ?: "",
                            def.descriptionLocalized.toLocalizedText(),
                            def.tags,
                            def.packages,
                        )
                    continue
                }
                // Grammar 0.14 — `def schema` row schemas are not model objects either (no tier /
                // qname): stash them by package-qualified name for TTR-P's action displays.
                if (def is org.tatrman.ttr.parser.model.SchemaDef) {
                    val record =
                        org.tatrman.ttr.metadata.model.RowSchemaRecord(
                            name = def.name,
                            pkg = declaredPackage ?: computedPackage,
                            sourceFile = file.path,
                            columns =
                                def.columns.map { c ->
                                    org.tatrman.ttr.metadata.model.RowSchemaColumn(
                                        name = c.name,
                                        type = c.type?.name ?: "",
                                        optional = c.optional,
                                        description = c.description ?: "",
                                        length = c.type?.length,
                                        precision = c.type?.precision,
                                    )
                                },
                            description = def.description ?: "",
                            descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                            tags = def.tags,
                        )
                    if (rowSchemas.containsKey(record.qualifiedName)) {
                        errors +=
                            LoadWarning(
                                sourceId = sourceId,
                                file = file.path,
                                line = def.source.line,
                                column = oneBased(def.source.column),
                                message =
                                    "ttr/duplicate-schema: schema '${record.qualifiedName}' is declared more than once",
                            )
                    } else {
                        rowSchemas[record.qualifiedName] = record
                    }
                    continue
                }
                // v4.1 world model (M2) — `def world` becomes typed world objects.
                if (def is org.tatrman.ttr.parser.model.WorldDef) {
                    val pkg = declaredPackage ?: computedPackage
                    val world =
                        buildWorld(def, pkg, file.path) { at, message ->
                            errors += LoadWarning(sourceId, file.path, at.line, oneBased(at.column), message)
                        }
                    worlds[world.qname] = world
                    continue
                }
                // Grammar 0.16 — the automation tier: the six automation kinds, and a `def role` declared in a
                // `model automation` file (or carrying automation properties) — not a cnc role.
                if (def is org.tatrman.ttr.parser.model.AutomationDef) {
                    val obj = AutomationBuilder.automation(def, declaredPackage ?: computedPackage, file.path)
                    automation[obj.qname] = obj
                    continue
                }
                if (def is RoleDef && (schemaCode == "automation" || def.entries.isNotEmpty())) {
                    val obj = AutomationBuilder.role(def, declaredPackage ?: computedPackage, file.path)
                    automation[obj.qname] = obj
                    continue
                }
                // Grammar 0.17 — the conceptual tier is read over the whole source after this loop ([CnBuilder]):
                // a concept's grounding, its `concept { }` blocks and the elements it targets resolve across files.
                if (def is org.tatrman.ttr.parser.model.ConceptDef ||
                    def is org.tatrman.ttr.parser.model.ConceptBindingDef
                ) {
                    continue
                }
                // Directive-less ⇒ derive (schema, namespace) per def kind; otherwise use
                // the file-level directive values for every def (legacy behaviour).
                val (defSchema, defNs) = if (directiveLess) schemaNamespaceForKind(def) else (schemaCode to namespace)
                ingestDefinition(
                    def,
                    defSchema,
                    defNs,
                    file.path,
                    tables,
                    views,
                    procedures,
                    foreignKeys,
                    entities,
                    relations,
                    mappings,
                    queries,
                    roles,
                    drillMaps,
                    semanticsResolved,
                    shortQueryTargets,
                    explicitBindingRefs,
                    unanchoredColumns,
                ) { at, message ->
                    errors += LoadWarning(sourceId, at.file, at.line, oneBased(at.column), message)
                }
            }
            loadedFiles.add(
                LoadedFile(
                    storageFile = file,
                    computedPackage = computedPackage,
                    declaredPackage = declaredPackage,
                    imports = pr.imports,
                    definitions = pr.definitions,
                    schemaCode = schemaCode,
                    namespace = namespace,
                    locale = pr.modelDirective?.locale,
                ),
            )
        }

        resolveShortQueryTargets(mappings, queries, shortQueryTargets)
        resolveExplicitBindingRefs(mappings, explicitBindingRefs, loadedFiles)
        anchorToStandaloneEntityTables(mappings, unanchoredColumns)

        // Grammar 0.17 — the conceptual tier over the source as one project; its model-level `cn/…` errors and
        // warnings are load issues (the automation-validator precedent), its hygiene / advisory ones ride the
        // typed model (the grades) and are not repeated here.
        val cn = CnBuilder.build(loadedFiles, allMdHopIssues = allMdHopIssues)
        for (d in cn.diagnostics) {
            val issue =
                LoadWarning(sourceId, d.uri, d.source.line, oneBased(d.source.column), "${d.code.id}: ${d.message}")
            when (d.severity) {
                org.tatrman.ttr.parser.diagnostics.DiagnosticSeverity.Error -> errors += issue
                org.tatrman.ttr.parser.diagnostics.DiagnosticSeverity.Warning -> warnings += issue
                else -> {}
            }
        }

        return SourceSnapshot(
            sourceId = sourceId,
            priority = priority,
            version = version,
            tables = tables,
            views = views,
            procedures = procedures,
            foreignKeys = foreignKeys,
            entities = entities,
            relations = relations,
            mappings = mappings,
            queries = queries,
            roles = roles,
            drillMaps = drillMaps,
            areas = areas,
            rowSchemas = rowSchemas,
            worlds = worlds,
            automation = automation,
            cn = cn.schema,
            warnings = warnings,
            errors = errors,
            loadedFiles = loadedFiles.toList(),
            exportSidecars = exportSidecars,
            layoutFiles = layoutFiles,
            droppedFiles = droppedFiles,
            mdHopAnalysis = cn.mdHopAnalysis,
            mdHopIssues =
                cn.mdIssues.map { d ->
                    val parts = d.element.split('.')
                    val at = parts.indexOfLast { it == "md" || it == "er" }
                    val pkg = parts.take(at.coerceAtLeast(0)).joinToString(".")
                    org.tatrman.ttr.metadata.LoadIssue(
                        org.tatrman.ttr.metadata.LoadIssue.Category.BINDING_INCONSISTENCY,
                        if (d.severity ==
                            "warning"
                        ) {
                            org.tatrman.ttr.metadata.LoadIssue.Severity.WARNING
                        } else {
                            org.tatrman.ttr.metadata.LoadIssue.Severity.INFO
                        },
                        loadedFiles
                            .firstOrNull { file ->
                                file.schemaCode == parts.getOrNull(at) &&
                                    ((file.declaredPackage ?: file.computedPackage) == pkg) &&
                                    file.definitions.any { it.name == parts.getOrNull(at + 2) }
                            }?.storageFile
                            ?.path,
                        "${d.slug}: ${d.element}: ${d.message}",
                    )
                } + unboundNamespaces(tables.values),
        )
    }

    /**
     * SB-C2 — when this source has bindings, each namespace whose tables got no `db-schema` (no binding, or a binding
     * without one, review-563 F2) stays unbound and is reported once: an INFO notice on the first file that holds one of
     * its tables. No bindings, no notice (SB-C7).
     */
    private fun unboundNamespaces(tables: Collection<DbTable>): List<org.tatrman.ttr.metadata.LoadIssue> =
        if (schemaBindings.isEmpty()) {
            emptyList()
        } else {
            tables
                .filter { it.dbSchema == null }
                .groupBy { it.qname.namespace }
                .toSortedMap()
                .map { (namespace, unbound) ->
                    org.tatrman.ttr.metadata.LoadIssue(
                        org.tatrman.ttr.metadata.LoadIssue.Category.OTHER,
                        org.tatrman.ttr.metadata.LoadIssue.Severity.INFO,
                        unbound.minOf { it.sourceFile },
                        "ttr/schema-unbound: namespace '$namespace' has no db-schema in this source's modeler.toml " +
                            "([schemas.$namespace]); its ${unbound.size} table(s) keep the handle as their address",
                    )
                }
        }

    /**
     * Every `.ttrg` in [listed], paired with the `.ttrl` of the same stem in the same directory (V-37). A file
     * that cannot be read (not UTF-8, no permission) is marked [LayoutFileRef.unreadable] — that layout's issue
     * (V-38), never the load's failure.
     */
    private fun collectLayoutFiles(
        listed: List<StorageFile>,
        storage: ModelStorage,
        includesLayout: (String) -> Boolean,
    ): List<LayoutFileRef> {
        val yaml = reader is YamlTreeReader
        val candidates = listed.filter { !yaml || includesLayout(it.underRoot()) }
        val sidecars = candidates.filter { it.extension() == "ttrl" }.associateBy { it.path.removeSuffix(".ttrl") }
        return candidates
            .filter {
                val path = it.underRoot()
                it.extension() == "ttrg" ||
                    (
                        yaml &&
                            it.extension() in setOf("yaml", "yml") &&
                            path.startsWith("layouts/") &&
                            !path.startsWith("layouts/agent/") &&
                            TreeContent.includes(path.split('/'))
                    )
            }.map { file ->
                val sidecar = sidecars[file.path.removeSuffix(".ttrg")]
                val ref =
                    LayoutFileRef(
                        path = file.path,
                        source = file.underRoot(),
                        content = "",
                        sidecarPath = sidecar?.path,
                        sidecarSource = sidecar?.underRoot(),
                        format = if (file.extension() == "ttrg") LayoutFileFormat.TTRG else LayoutFileFormat.YAML,
                    )
                val content =
                    try {
                        storage.read(file)
                    } catch (e: Exception) {
                        return@map ref.copy(unreadable = LayoutReadFailure(ref.source, e.readFailure()))
                    }
                val sidecarContent =
                    try {
                        sidecar?.let { storage.read(it) }
                    } catch (e: Exception) {
                        return@map ref.copy(unreadable = LayoutReadFailure(ref.sidecarSource!!, e.readFailure()))
                    }
                ref.copy(content = content, sidecarContent = sidecarContent)
            }
    }

    private fun Exception.readFailure(): String =
        if (this is java.nio.charset.CharacterCodingException) {
            "not UTF-8 text"
        } else {
            "${this::class.java.simpleName}: $message"
        }

    /**
     * v4.1 (M2) — parser `WorldDef` → typed [org.tatrman.ttr.metadata.model.World]
     * (+ engine/executor/storage/schema children). Manifests are transported
     * verbatim (T6/MD5). Qname scheme: world = `pkg . world . <name>`; members =
     * `pkg . world . <world> . <member>` (world name as the namespace segment).
     */
    private fun buildWorld(
        def: org.tatrman.ttr.parser.model.WorldDef,
        pkg: String,
        sourceFile: String,
        /** Grammar 0.16 — a world member dropped fail-closed (a malformed grant / deployment) reports here. */
        dropped: (SourceLocation, String) -> Unit,
    ): org.tatrman.ttr.metadata.model.World {
        val worldQn = qname("world", "", def.name, pkg)

        fun memberQn(name: String) = qname("world", def.name, name, pkg)
        val engines =
            def.engines.map { e ->
                org.tatrman.ttr.metadata.model.WorldEngine(
                    internalId = idFor("engine", memberQn(e.name)),
                    qname = memberQn(e.name),
                    description = e.description ?: "",
                    descriptionLocalized = e.descriptionLocalized.toLocalizedText(),
                    tags = e.tags,
                    sourceFile = sourceFile,
                    type = e.type,
                    version = e.version,
                    extendsRef = e.extends,
                    manifest = e.manifest,
                    sourceLocation = e.source,
                )
            }
        val executors =
            def.executors.map { e ->
                org.tatrman.ttr.metadata.model.WorldExecutor(
                    internalId = idFor("executor", memberQn(e.name)),
                    qname = memberQn(e.name),
                    description = e.description ?: "",
                    descriptionLocalized = e.descriptionLocalized.toLocalizedText(),
                    tags = e.tags,
                    sourceFile = sourceFile,
                    type = e.type,
                    version = e.version,
                    extendsRef = e.extends,
                    manifest = e.manifest,
                    sourceLocation = e.source,
                )
            }
        val storages =
            def.storages.map { s ->
                val storageQn = memberQn(s.name)
                org.tatrman.ttr.metadata.model.WorldStorage(
                    internalId = idFor("storage", storageQn),
                    qname = storageQn,
                    description = s.description ?: "",
                    descriptionLocalized = s.descriptionLocalized.toLocalizedText(),
                    tags = s.tags,
                    sourceFile = sourceFile,
                    type = s.type,
                    extendsRef = s.extends,
                    via = s.via,
                    hosts = s.hosts,
                    staging = s.staging ?: false,
                    schemas =
                        s.schemas.map { sc ->
                            val scQn = qname("world", def.name, "${s.name}.${sc.name}", pkg)
                            org.tatrman.ttr.metadata.model.WorldSchemaObject(
                                internalId = idFor("worldSchema", scQn),
                                qname = scQn,
                                sourceFile = sourceFile,
                                fields = sc.fields.associate { it.name to it.type },
                                sourceLocation = sc.source,
                            )
                        },
                    manifest = s.manifest,
                    sourceLocation = s.source,
                    writable = AutomationBuilder.writable(s.manifest),
                )
            }
        return org.tatrman.ttr.metadata.model.World(
            internalId = idFor("world", worldQn),
            qname = worldQn,
            description = def.description ?: "",
            descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
            tags = def.tags,
            sourceFile = sourceFile,
            extendsRef = def.extends,
            engines = engines,
            executors = executors,
            storages = storages,
            sourceLocation = def.source,
            identities = AutomationBuilder.identities(def, pkg, sourceFile),
            grants = AutomationBuilder.grants(def, pkg, sourceFile, dropped),
            deployments = AutomationBuilder.deployments(def, pkg, sourceFile, dropped),
            removed = AutomationBuilder.removed(def),
            clients = WorkflowMembersBuilder.clients(def, pkg, sourceFile, dropped),
            workflowGrants = WorkflowMembersBuilder.grants(def, pkg, sourceFile, dropped),
            workflowDeployments = WorkflowMembersBuilder.deployments(def, pkg, sourceFile, dropped),
        )
    }

    private fun computePackageFromPath(
        file: StorageFile,
        storage: ModelStorage,
    ): String {
        val rootPath = file.rootPath ?: return ""
        val filePath = Path.of(file.path)
        val rootUri = rootPath.toUri()
        val fileUri = filePath.toUri()
        val relativized =
            try {
                rootUri.relativize(fileUri)
            } catch (e: Exception) {
                return ""
            }
        val pathStr = relativized.path ?: return ""
        val parts = pathStr.split("/")
        return parts.dropLast(1).joinToString(".")
    }

    private fun defaultNamespaceFor(schemaCode: String): String =
        when (schemaCode) {
            "db" -> "dbo"
            "er" -> "entity"
            "query" -> "query"
            "map" -> "map"
            else -> ""
        }

    private fun ingestDefinition(
        def: Definition,
        schemaCode: String,
        namespace: String,
        sourceFile: String,
        tables: MutableMap<QualifiedName, DbTable>,
        views: MutableMap<QualifiedName, DbView>,
        procedures: MutableMap<QualifiedName, DbProcedure>,
        foreignKeys: MutableMap<QualifiedName, DbForeignKey>,
        entities: MutableMap<QualifiedName, Entity>,
        relations: MutableMap<QualifiedName, Relation>,
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
        queries: MutableMap<QualifiedName, Query>,
        roles: MutableMap<QualifiedName, Role>,
        drillMaps: MutableMap<QualifiedName, org.tatrman.ttr.metadata.model.DrillMap>,
        semanticsResolved: Map<SourceLocation, ResolvedSemantics>,
        shortQueryTargets: MutableSet<String>,
        explicitBindingRefs: MutableMap<Int, ExplicitBindingRefs>,
        unanchoredColumns: MutableMap<String, QualifiedName>,
        refuse: (SourceLocation, String) -> Unit,
    ) {
        when (def) {
            is TableDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                val address = schemaBindings[namespace]
                tables[qn] =
                    DbTable(
                        internalId = idFor("db.table", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        primaryKey = def.primaryKey,
                        columns =
                            def.columns.map { col ->
                                val colQn = qname(schemaCode, namespace, "${def.name}.${col.name}")
                                ttrColumnToDbColumn(
                                    colQn,
                                    qn,
                                    col,
                                    sourceFile,
                                    attrSemanticsOf(col.semantics, semanticsResolved),
                                )
                            },
                        semanticsKind = entityKindOf(def.semantics, semanticsResolved),
                        mentionSemantics = mentionSemanticsOf(def.semantics, semanticsResolved),
                        managementMode = def.management,
                        changeSemantics =
                            def.changeSemantics?.let {
                                TableChangeSemantics(mode = it.mode, roleColumns = it.roles)
                            },
                        database = address?.database,
                        dbSchema = address?.dbSchema,
                    )
            }
            is ViewDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                views[qn] =
                    DbView(
                        internalId = idFor("db.view", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        columns =
                            def.columns.map {
                                ttrColumnToDbColumn(
                                    qname(schemaCode, namespace, "${def.name}.${it.name}"),
                                    qn,
                                    it,
                                    sourceFile,
                                )
                            },
                        definitionSql = def.definitionSql ?: "",
                    )
            }
            is ProcedureDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                procedures[qn] =
                    DbProcedure(
                        internalId = idFor("db.procedure", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        parameters = def.parameters.mapNotNull(::procedureParameter),
                        resultColumns =
                            def.resultColumns.map { col ->
                                ttrColumnToDbColumn(qn.copy(name = "${def.name}.${col.name}"), qn, col, sourceFile)
                            },
                    )
            }
            is FkDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                foreignKeys[qn] =
                    DbForeignKey(
                        internalId = idFor("db.fk", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        fromColumns = qnameList(def.from),
                        toColumns = qnameList(def.to),
                    )
            }
            is EntityDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                val entityMention = mentionSemanticsOf(def.semantics, semanticsResolved)
                entities[qn] =
                    Entity(
                        internalId = idFor("er.entity", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        labelPlural = def.labelPlural ?: "",
                        nameAttribute = mergedMention(entityMention?.name, def.nameAttribute),
                        codeAttribute = mergedMention(entityMention?.code, def.codeAttribute),
                        aliases = def.aliases,
                        attributes =
                            def.attributes.map { a ->
                                val attrQn = qname(schemaCode, namespace, "${def.name}.${a.name}")
                                Attribute(
                                    internalId = idFor("er.attribute", attrQn),
                                    qname = attrQn,
                                    description = a.description ?: "",
                                    descriptionLocalized = a.descriptionLocalized.toLocalizedText(),
                                    tags = a.tags,
                                    sourceFile = sourceFile,
                                    entity = qn,
                                    type = a.type?.name ?: "text",
                                    isKey = a.isKey,
                                    nullable = a.optional,
                                    aggregated = a.aggregation != null,
                                    displayLabel = a.displayLabel.toLocalizedText(),
                                    valueLabels = a.valueLabels.mapValues { (_, v) -> v.toLocalizedText() },
                                    search = a.search.toSearchHints(),
                                    semantics = attrSemanticsOf(a.semantics, semanticsResolved),
                                    states = a.states,
                                    transitions = a.transitions.associate { t -> t.from to t.to },
                                    length = a.type?.length,
                                    precision = a.type?.precision,
                                )
                            },
                        displayLabel = def.displayLabel.toLocalizedText(),
                        search = def.search.toSearchHints(),
                        semanticsKind = entityMention?.kind,
                        mentionSemantics = entityMention,
                    )
                // `roles: [fact, dimension]` shorthand desugars to one
                // Er2CncRoleMapping per listed role. Bare names resolve to the
                // 4-part `cnc.cnc.role.<name>` (package `cnc`); qname-prefixed
                // forms (e.g. `cnc.cnc.role.fact`) pass through unchanged.
                def.roles.forEach { roleRef ->
                    val roleQn =
                        if (roleRef.path.split(".").size == 1) {
                            qname("cnc", "role", roleRef.path, "cnc")
                        } else {
                            Reference.toQname(roleRef.path, "cnc", "role")
                        }
                    val mappingQn =
                        qname(
                            "map",
                            "er2cnc_role",
                            "${def.name}__${roleQn.name}",
                        )
                    mappings +=
                        Er2CncRoleMapping(
                            internalId = idFor("map.er2cnc_role", mappingQn),
                            qname = mappingQn,
                            description = "",
                            tags = emptyList(),
                            sourceFile = sourceFile,
                            entity = qn,
                            role = roleQn,
                        )
                }
                // v2.1 — synthesise er2db_* mappings from any inline `mapping:` blocks
                // on the entity itself and on its attributes. These coexist with any
                // explicit `def er2db_*` declarations; the duplicate-mapping validator
                // catches collisions where the inline and explicit forms target the
                // same qname.
                synthesiseInlineEntityMappings(
                    def,
                    qn,
                    sourceFile,
                    mappings,
                    shortQueryTargets,
                    unanchoredColumns,
                    refuse,
                )
                synthesiseInlineAttributeMappings(def, qn, sourceFile, mappings, unanchoredColumns, refuse)
            }
            is RelationDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                relations[qn] =
                    Relation(
                        internalId = idFor("er.relation", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        fromEntity =
                            (def.from as? PropertyValue.IdValue)?.ref?.path?.let {
                                Reference.toQname(
                                    it,
                                    schemaCode,
                                    namespace,
                                )
                            }
                                ?: qn,
                        toEntity =
                            (def.to as? PropertyValue.IdValue)?.ref?.path?.let {
                                Reference.toQname(
                                    it,
                                    schemaCode,
                                    namespace,
                                )
                            }
                                ?: qn,
                        cardinality = cardinalityOf(def.cardinality),
                        // A `join:` list on a relation carries the attribute join pairs
                        // (er attribute → er attribute) that ARE the join condition; each
                        // element is `{ from: <attrRef>, to: <attrRef> }`. Endpoint refs are
                        // resolved to er qnames the same way `from`/`to` are, so a downstream
                        // `erToDb(pair.fromAttr)` resolves each side to its db column (E-d).
                        joinPairs =
                            def.join.mapNotNull { pv ->
                                val obj = pv as? PropertyValue.ObjectValue ?: return@mapNotNull null
                                val fromRef =
                                    (obj.entries["from"] as? PropertyValue.IdValue)?.ref?.path
                                        ?: return@mapNotNull null
                                val toRef =
                                    (obj.entries["to"] as? PropertyValue.IdValue)?.ref?.path
                                        ?: return@mapNotNull null
                                AttributeJoinPair(
                                    fromAttr = Reference.toQname(fromRef, schemaCode, namespace),
                                    toAttr = Reference.toQname(toRef, schemaCode, namespace),
                                )
                            },
                    )
                // v2.1 — inline `mapping: <fkRef>` or `mapping: { fk: <fkRef> }` on a
                // relation synthesises an Er2DbRelationMapping with mappingSource=Inline.
                synthesiseInlineRelationMapping(def, schemaCode, namespace, sourceFile, mappings)
            }
            is QueryDef -> {
                // A query is a db-schema object (see [schemaNamespaceForKind]): it
                // registers under the same schema+namespace as the tables it wraps
                // (db.dbo by default) so that fully-qualified `db.dbo.<name>` binding
                // references resolve to it. Was hardcoded `qname("query","query",…)`,
                // which stranded queries at UNSPECIFIED.query.<name> and broke every
                // entity→query mapping (entity_query_mapping_unresolved).
                // LQ (L-1): declared in a `model er` file it is a logical query, written
                // over entities — `er.query.<name>`, whatever the file's namespace.
                val qn =
                    if (schemaCode.equals("er", ignoreCase = true)) {
                        qname("er", "query", def.name)
                    } else {
                        qname(schemaCode, namespace, def.name)
                    }
                // Prefer the structured tagged block (DESIGN §10): its tag carries
                // language + dialect. Fall back to the soft-deprecated `language:`
                // property only when no tagged block is present.
                val block = def.sourceTextBlock as? TaggedBlockValue
                queries[qn] =
                    Query(
                        internalId = idFor("query", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        sourceLanguage = block?.language ?: def.language ?: "SQL",
                        sourceText = block?.value ?: def.sourceText ?: "",
                        dialect = block?.dialect,
                        search = def.search.toSearchHints(),
                        skipSecurity = def.skipSecurity ?: false,
                        parameters =
                            def.parameters.mapNotNull { p ->
                                val obj = (p as? PropertyValue.ObjectValue)?.entries ?: return@mapNotNull null
                                QueryParameterDef(
                                    name = (obj["name"] as? PropertyValue.IdValue)?.ref?.path ?: return@mapNotNull null,
                                    type = (obj["type"] as? PropertyValue.IdValue)?.ref?.path ?: "text",
                                    label = (obj["label"] as? PropertyValue.StringValue)?.raw ?: "",
                                    defaultValue = (obj["defaultValue"] as? PropertyValue.StringValue)?.raw,
                                    binds =
                                        (obj["binds"] as? PropertyValue.ListValue)?.items.orEmpty().mapNotNull {
                                            (it as? PropertyValue.IdValue)?.ref?.path?.let { path ->
                                                when {
                                                    path.startsWith("er.entity.") -> path.removePrefix("er.entity.")
                                                    path.startsWith("er.") -> path.removePrefix("er.")
                                                    else -> path
                                                }
                                            }
                                        },
                                )
                            },
                    )
            }
            is Er2DbEntityDef -> {
                val qn = qname("binding", "er2db_entity", def.name)
                val entityRef = def.entity ?: return
                val entity = refToQname(entityRef, "er", "entity")
                val target =
                    entityTarget(def.target, idFor("map.er2db_entity", qn), shortQueryTargets, refuse) ?: return
                val yamlEntity = entityRef.path.takeIf { reader is YamlTreeReader }
                val table = targetRef(def.target).takeIf { target is MappingTarget.Table }
                if (yamlEntity != null || table != null) {
                    explicitBindingRefs[mappings.size] = ExplicitBindingRefs(yamlEntity, table)
                }
                mappings +=
                    Er2DbEntityMapping(
                        internalId = idFor("map.er2db_entity", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        entity = entity,
                        target = target,
                        whereFilter = def.whereFilter?.let(::whereFilterOf),
                    )
            }
            is Er2DbAttributeDef -> {
                val qn = qname("binding", "er2db_attribute", def.name)
                val target = attributeTarget(def.target, refuse) ?: return
                mappings +=
                    Er2DbAttributeMapping(
                        internalId = idFor("map.er2db_attribute", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        attribute = def.attribute?.path?.let { Reference.toQname(it, "er", "entity") } ?: return,
                        target = target,
                    )
            }
            is Er2DbRelationDef -> {
                val qn = qname("binding", "er2db_relation", def.name)
                mappings +=
                    Er2DbRelationMapping(
                        internalId = idFor("map.er2db_relation", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        relation = def.relation?.path?.let { Reference.toQname(it, "er", "entity") } ?: return,
                        foreignKey = def.fk?.path?.let { Reference.toQname(it, "db", "dbo") } ?: return,
                    )
            }
            is RoleDef -> {
                // `def role X` blocks live under `cnc.cnc.role.*` regardless of the
                // declaring file's schema directive — the conceptual layer is
                // always rooted at `cnc.cnc.role` (package + schema + namespace).
                val qn = qname("cnc", "role", def.name, "cnc")
                roles[qn] =
                    Role(
                        internalId = idFor("cnc.role", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        label = def.label.toLocalizedText(),
                        search = def.search.toSearchHints(),
                    )
            }
            is org.tatrman.ttr.parser.model.DrillMapDef -> {
                val qn = qname(schemaCode, namespace, def.name)
                // Drill-map endpoints reference queries, which live under db.dbo
                // (see [schemaNamespaceForKind]); bare refs default there too.
                val fromQn =
                    def.from?.path?.let { Reference.toQname(it, "db", "dbo") }
                        ?: return
                val toQn =
                    def.to?.path?.let { Reference.toQname(it, "db", "dbo") }
                        ?: return
                val rawDisplay = def.display.toLocalizedText()
                // OQ-03.A — when `display` is absent the loader supplies a default. We don't
                // yet have `to`'s description here (cross-package, resolved later); fall back
                // to plain "Detail" / "Detail" for now and let a later pass enrich if needed.
                val display =
                    if (rawDisplay.isEmpty) {
                        LocalizedText(byLanguage = mapOf("cs" to "Detail", "en" to "Detail"))
                    } else {
                        rawDisplay
                    }
                drillMaps[qn] =
                    org.tatrman.ttr.metadata.model.DrillMap(
                        internalId = idFor("query.drill_map", qn),
                        qname = qn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        fromPattern = fromQn,
                        toPattern = toQn,
                        argMapping = def.args,
                        explicit = true,
                        overrideAuto = def.overrideAuto,
                        display = display,
                    )
            }
            is Er2CncRoleDef -> {
                val mappingQn = qname("map", "er2cnc_role", def.name)
                mappings +=
                    Er2CncRoleMapping(
                        internalId = idFor("map.er2cnc_role", mappingQn),
                        qname = mappingQn,
                        description = def.description ?: "",
                        descriptionLocalized = def.descriptionLocalized.toLocalizedText(),
                        tags = def.tags,
                        sourceFile = sourceFile,
                        entity =
                            def.entity?.toQualifiedName(defaultSchema = "er", defaultNamespace = "entity")
                                ?: return,
                        role =
                            def.role?.let { ref ->
                                if (ref.path.split(".").size == 1) {
                                    qname("cnc", "role", ref.path, "cnc")
                                } else {
                                    Reference.toQname(ref.path, "cnc", "role")
                                }
                            } ?: return,
                    )
            }
            else -> Unit
        }
    }

    // ----- v2.1: inline-mapping synthesisers -----

    /**
     * Materialises an entity-level inline `mapping: { target: ..., columns: { ... } }`
     * block into an Er2DbEntityMapping (and one Er2DbAttributeMapping per columns
     * entry) tagged with [MappingSource.Inline]. Qnames mirror the explicit
     * `def er2db_*` shape (no package; `map` schema; `er2db_entity` / `er2db_attribute`
     * namespace) so the duplicate-mapping validator finds collisions.
     *
     * MW S3.2b T1b (✅D-MW-70, widened by ✅R245-A): with no inline `table`/`view` target, a bare
     * `columns:` entry is noted in [unanchoredColumns] like a bare attribute binding — see
     * [synthesiseInlineAttributeMappings].
     */
    private fun synthesiseInlineEntityMappings(
        def: EntityDef,
        entityQn: QualifiedName,
        sourceFile: String,
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
        shortQueryTargets: MutableSet<String>,
        unanchoredColumns: MutableMap<String, QualifiedName>,
        refuse: (SourceLocation, String) -> Unit,
    ) {
        val mapping = def.binding as? BindingPropertyBlock ?: return
        val mappingId = idFor("map.er2db_entity", qname("binding", "er2db_entity", def.name))
        val target = entityTarget(mapping.target, mappingId, shortQueryTargets, refuse)

        // Entity-level mapping: only synthesise if a target was provided. A pure
        // `columns: { ... }` block without a target wouldn't yield a usable entity
        // mapping; the column entries are still synthesised below.
        if (target != null) {
            val qn = qname("binding", "er2db_entity", def.name)
            mappings +=
                Er2DbEntityMapping(
                    internalId = idFor("map.er2db_entity", qn),
                    qname = qn,
                    description = "",
                    tags = emptyList(),
                    sourceFile = sourceFile,
                    mappingSource = MappingSource.Inline("entity"),
                    entity = entityQn,
                    target = target,
                )
        }

        // Each `columns: { sk: i_item_sk, ... }` entry → one Er2DbAttributeMapping.
        // Bare column refs are canonicalised to the table-embedded qname (see
        // [canonicaliseColumnTarget]); the entity target table is the one resolved above.
        val entityTable = entityTargetTable(def)
        for (col in mapping.columns) {
            val attrTarget =
                inlineColumnToAttributeTarget(col.value, refuse)
                    ?.let { canonicaliseColumnTarget(it, entityTable) } ?: continue
            val attrQn = qname("binding", "er2db_attribute", "${def.name}.${col.name}")
            val attrEntityQn =
                qname(entityQn.schemaCode.name.lowercase(), entityQn.namespace, "${def.name}.${col.name}")
            if (entityTable == null && isBareColumn(attrTarget)) {
                unanchoredColumns[idFor("map.er2db_attribute", attrQn)] = entityQn
            }
            mappings +=
                Er2DbAttributeMapping(
                    internalId = idFor("map.er2db_attribute", attrQn),
                    qname = attrQn,
                    description = "",
                    tags = emptyList(),
                    sourceFile = sourceFile,
                    mappingSource = MappingSource.Inline("entity"),
                    attribute = attrEntityQn,
                    target = attrTarget,
                )
        }
    }

    /**
     * Materialises `mapping:` on each `def attribute X { mapping: ... }` nested
     * inside an entity. Qname mirrors `<entityName>.<attrName>` to match the
     * explicit `def er2db_attribute <entity>.<attr>` convention.
     *
     * MW S3.2b T1b (✅D-MW-70, widened by ✅R245-A) — an entity with no inline `table`/`view` target (no block,
     * a `columns:`-only block, or a `query` target) may have its table on a standalone `def er2db_entity`,
     * which may sit in a file not read yet: its bare column refs are noted in [unanchoredColumns]
     * (mapping id → entity) and [anchorToStandaloneEntityTables] canonicalises them once every file is in.
     */
    private fun synthesiseInlineAttributeMappings(
        def: EntityDef,
        entityQn: QualifiedName,
        sourceFile: String,
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
        unanchoredColumns: MutableMap<String, QualifiedName>,
        refuse: (SourceLocation, String) -> Unit,
    ) {
        // Resolve the entity's physical table once so bare column refs
        // (`mapping: s_store_id`) can be canonicalised to the table-embedded qname.
        val entityTable = entityTargetTable(def)
        for (attr in def.attributes) {
            val attrMapping = attr.binding ?: continue
            val attrTarget =
                when (attrMapping) {
                    is BindingPropertyBareId ->
                        AttributeMappingTarget.Column(
                            refToQname(attrMapping.id, "db", "dbo"),
                        )
                    is BindingPropertyBlock -> attributeTarget(attrMapping.target, refuse)
                }?.let { canonicaliseColumnTarget(it, entityTable) } ?: continue
            val attrQn = qname("binding", "er2db_attribute", "${def.name}.${attr.name}")
            val attrEntityQn =
                qname(
                    entityQn.schemaCode.name.lowercase(),
                    entityQn.namespace,
                    "${def.name}.${attr.name}",
                )
            val attrMappingId = idFor("map.er2db_attribute", attrQn)
            if (entityTable == null && isBareColumn(attrTarget)) {
                unanchoredColumns[attrMappingId] = entityQn
            }
            mappings +=
                Er2DbAttributeMapping(
                    internalId = attrMappingId,
                    qname = attrQn,
                    description = "",
                    tags = emptyList(),
                    sourceFile = sourceFile,
                    mappingSource = MappingSource.Inline("attribute"),
                    attribute = attrEntityQn,
                    target = attrTarget,
                )
        }
    }

    /**
     * Materialises a relation-level `mapping: <fkRef>` (bare form) or
     * `mapping: { fk: <fkRef> }` (block form) into an Er2DbRelationMapping.
     */
    private fun synthesiseInlineRelationMapping(
        def: RelationDef,
        schemaCode: String,
        namespace: String,
        sourceFile: String,
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
    ) {
        val mapping = def.binding ?: return
        val fkRef =
            when (mapping) {
                is BindingPropertyBareId -> mapping.id
                is BindingPropertyBlock -> mapping.fk ?: return
            }
        val qn = qname("binding", "er2db_relation", def.name)
        mappings +=
            Er2DbRelationMapping(
                internalId = idFor("map.er2db_relation", qn),
                qname = qn,
                description = "",
                tags = emptyList(),
                sourceFile = sourceFile,
                mappingSource = MappingSource.Inline("relation"),
                relation = qname(schemaCode, namespace, def.name),
                foreignKey = Reference.toQname(fkRef.path, "db", "dbo"),
            )
    }

    /**
     * The physical table/view an entity maps to, or null when it maps to a
     * `query` (no single owning table) or declares no target. Used to
     * canonicalise *bare* attribute column refs — see [canonicaliseColumnTarget].
     */
    private fun entityTargetTable(def: EntityDef): QualifiedName? {
        val name =
            when (val target = (def.binding as? BindingPropertyBlock)?.target) {
                is TargetObjectValue -> targetName(target.obj.entries["table"] ?: target.obj.entries["view"])
                is TargetReferenceValue -> target.ref.path
                null -> null
            }
        return name?.let { Reference.toQname(it, "db", "dbo") }
    }

    /**
     * What the `target:` of an entity's binding says, inside the entity or in a `def` of its own; null for none.
     * [refuse] is told of one that is no name.
     */
    private fun entityTarget(
        target: TargetValue?,
        mappingId: String,
        shortQueryTargets: MutableSet<String>,
        refuse: (SourceLocation, String) -> Unit,
    ): MappingTarget? =
        when (target) {
            is TargetObjectValue -> {
                val entries = target.obj.entries
                entries["table"]?.let { MappingTarget.Table(named("table", it, refuse)) }
                    ?: entries["view"]?.let { MappingTarget.View(named("view", it, refuse)) }
                    ?: entries["query"]?.let { queryTarget(it, mappingId, shortQueryTargets, refuse) }
            }
            // v2.1: bare-ref form `target: db.dbo.T` ⇒ implicit table mapping.
            is TargetReferenceValue -> MappingTarget.Table(refToQname(target.ref, "db", "dbo"))
            null -> null
        }

    /** As [entityTarget], for the binding of an attribute. */
    private fun attributeTarget(
        target: TargetValue?,
        refuse: (SourceLocation, String) -> Unit,
    ): AttributeMappingTarget? =
        when (target) {
            is TargetObjectValue -> columnTarget(target.obj.entries, refuse)
            // v2.1: bare-ref form `target: db.dbo.T.COL` ⇒ implicit column mapping.
            is TargetReferenceValue -> AttributeMappingTarget.Column(refToQname(target.ref, "db", "dbo"))
            null -> null
        }

    private fun columnTarget(
        entries: Map<String, PropertyValue>,
        refuse: (SourceLocation, String) -> Unit,
    ): AttributeMappingTarget? =
        entries["column"]?.let { AttributeMappingTarget.Column(named("column", it, refuse)) }
            ?: entries["expression"]?.let {
                AttributeMappingTarget.Expression((it as? PropertyValue.StringValue)?.raw ?: "")
            }

    /**
     * The name that a target has after [word]. If [value] is none, [refuse] is told, and the binding leads to a name
     * that nothing has. It does not go missing: an attribute without a binding reads the column of its own name, and
     * not everybody who reads a model stops at its errors.
     */
    private fun named(
        word: String,
        value: PropertyValue,
        refuse: (SourceLocation, String) -> Unit,
    ): QualifiedName {
        targetName(value)?.let { return Reference.toQname(it, "db", "dbo") }
        val written = scalarText(value)
        refuse(
            value.source,
            "ttr/binding-target-name: ${written?.let { "'$it'" } ?: "this"} is not the name of a $word: its parts " +
                "have a dot between them, each is of letters, digits and `_`, and none begins with a digit",
        )
        return qname("db", "dbo", "<${written ?: "no name"}>")
    }

    /**
     * MW S3.2b T1b (✅D-MW-70, ✅R245-A) — the second half of [synthesiseInlineAttributeMappings] and
     * [synthesiseInlineEntityMappings]: a bare column ref of an entity with no inline `table`/`view` target is
     * canonicalised under the target of the first explicit `def er2db_entity` with a `table`/`view` target whose
     * `entity:` is that entity, in file-ingestion order (sorted paths, then document order) — the bridge
     * [PhysicalIndex] already makes for the entity → table edge. `query` mappings are skipped; with none, the ref
     * stays as-is. A package-qualified `entity:` ref is matched without its package:
     * ttr-metadata entity qnames carry none. Same-named entities in two packages therefore load clean and share one
     * entity qname, so a standalone `er2db_entity` naming either one anchors both (pre-existing; not T1b's).
     */
    private fun anchorToStandaloneEntityTables(
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
        unanchoredColumns: Map<String, QualifiedName>,
    ) {
        if (unanchoredColumns.isEmpty() && mappings.none { explicitBareAttributeEntity(it) != null }) return
        val explicitTable = mutableMapOf<QualifiedName, QualifiedName>()
        for (m in mappings) {
            if (m !is Er2DbEntityMapping || m.mappingSource != MappingSource.Explicit) continue
            val table =
                when (val t = m.target) {
                    is MappingTarget.Table -> t.qname
                    is MappingTarget.View -> t.qname
                    else -> continue
                }
            explicitTable.putIfAbsent(m.entity.copy(`package` = ""), table)
        }
        mappings.replaceAll { m ->
            val entity = unanchoredColumns[m.internalId] ?: explicitBareAttributeEntity(m) ?: return@replaceAll m
            val table = explicitTable[entity] ?: return@replaceAll m
            (m as Er2DbAttributeMapping).copy(target = canonicaliseColumnTarget(m.target, table))
        }
    }

    /**
     * MW S4.2a T3b (review-245 Found (d), ⚑MW-P4-S42-2): the explicit spelling of a bare attribute binding — a
     * `def er2db_attribute` whose `attribute:` is `<entity>.<attribute>` and whose target is a bare column — anchors
     * like the inline one: the entity (package-less, as [anchorToStandaloneEntityTables] keys it), else null.
     */
    private fun explicitBareAttributeEntity(m: org.tatrman.ttr.metadata.model.Mapping): QualifiedName? {
        if (m !is Er2DbAttributeMapping ||
            m.mappingSource != MappingSource.Explicit ||
            !isBareColumn(m.target)
        ) {
            return null
        }
        val name = m.attribute.name
        if (!name.contains('.')) return null
        return m.attribute.copy(name = name.substringBeforeLast('.'), `package` = "")
    }

    /**
     * MW S4.2a T3b — an `er2db_entity`'s `whereFilter` object as the typed model keeps it: `{sql: <text>}` is
     * [WhereFilter.Sql]; any other object is [WhereFilter.Fields], each entry's scalar text by key.
     */
    private fun whereFilterOf(value: PropertyValue.ObjectValue): WhereFilter {
        val line = value.source.line
        val column = value.source.column + 1
        val sql = value.entries["sql"]
        if (value.entries.size == 1 && sql != null) {
            scalarText(sql)?.let { return WhereFilter.Sql(it, line, column) }
        }
        return WhereFilter.Fields(value.entries.mapValues { (_, v) -> scalarText(v) ?: v.toString() }, line, column)
    }

    private fun scalarText(value: PropertyValue): String? =
        when (value) {
            is PropertyValue.StringValue -> value.raw
            is PropertyValue.TripleStringValue -> value.raw
            is PropertyValue.NumberValue ->
                if (value.raw % 1.0 == 0.0 && kotlin.math.abs(value.raw) < 1e15) {
                    value.raw.toLong().toString()
                } else {
                    value.raw.toString()
                }
            is PropertyValue.BoolValue -> value.raw.toString()
            is PropertyValue.IdValue -> value.ref.path
            else -> null
        }

    private fun isBareColumn(target: AttributeMappingTarget): Boolean =
        target is AttributeMappingTarget.Column && !target.qname.name.contains('.')

    /**
     * Canonicalises an attribute's column mapping target so its qname carries the
     * owning-table segment, matching how DbColumn qnames are keyed
     * (`qname(schema, ns, "<TABLE>.<COLUMN>")`, see [ttrColumnToDbColumn] callers).
     *
     * A *bare* column ref — `mapping: s_store_id`, which [Reference.toQname] resolves
     * table-less to `db.dbo.s_store_id` (qname name `"s_store_id"`, no dot) — is rewritten
     * to `db.dbo.store.s_store_id` under [entityTable]. Refs that already embed the
     * table (`db.dbo.store.s_store_id` → name `"store.s_store_id"`) and Expression
     * targets pass through unchanged; with no resolvable table the target is left as-is.
     *
     * Without this, a bare-ref column mapping points at a column qname that no
     * DbColumn / fuzzy-index / MAPS_TO edge / resolver-grouping key ever matches —
     * a dangling reference (GH #53 fixed the 4-part-path variant; this covers the
     * still-broken bare-ref form).
     */
    private fun canonicaliseColumnTarget(
        target: AttributeMappingTarget,
        entityTable: QualifiedName?,
    ): AttributeMappingTarget {
        if (target !is AttributeMappingTarget.Column) return target
        val col = target.qname
        if (entityTable == null || col.name.contains('.')) return target
        val canonical =
            col.copy(
                schemaCode = entityTable.schemaCode,
                namespace = entityTable.namespace,
                name = "${entityTable.name}.${col.name}",
                `package` = entityTable.`package`,
            )
        return AttributeMappingTarget.Column(canonical)
    }

    /**
     * Converts one entry in a `columns: { ... }` map into an
     * [AttributeMappingTarget]. Handles all three column-value shapes the walker
     * produces (bare id, wrapped `{ target: bareId }` / `{ target: { column: ... } }`,
     * and plain `{ column: ... }`).
     */
    private fun inlineColumnToAttributeTarget(
        value: org.tatrman.ttr.parser.model.BindingColumnValue,
        refuse: (SourceLocation, String) -> Unit,
    ): AttributeMappingTarget? =
        when (value) {
            is BindingColumnBareId ->
                AttributeMappingTarget.Column(refToQname(value.id, "db", "dbo"))
            is BindingColumnObject -> columnTarget(inlineColumnEntries(value), refuse)
        }

    private fun procedureParameter(value: PropertyValue): DbProcedureParameter? {
        val entries = (value as? PropertyValue.ObjectValue)?.entries ?: return null
        val name = (entries["name"] as? PropertyValue.IdValue)?.ref?.path ?: return null
        val type = (entries["type"] as? PropertyValue.IdValue)?.ref?.path ?: return null
        val direction = (entries["direction"] as? PropertyValue.IdValue)?.ref?.path
        val mode = ParameterDirection.entries.firstOrNull { it.name.equals(direction ?: "IN", ignoreCase = true) }
        return mode?.let { DbProcedureParameter(name, type, it) }
    }

    private fun ttrColumnToDbColumn(
        qn: QualifiedName,
        tableQn: QualifiedName,
        col: TtrColumnDef,
        sourceFile: String,
        semantics: ResolvedAttributeSemantics? = null,
    ): DbColumn =
        DbColumn(
            internalId = idFor("db.column", qn),
            qname = qn,
            description = col.description ?: "",
            descriptionLocalized = col.descriptionLocalized.toLocalizedText(),
            tags = col.tags,
            sourceFile = sourceFile,
            table = tableQn,
            dataType = col.type?.name ?: "varchar",
            nullable = col.optional,
            isPrimaryKey = col.isKey,
            search = col.search.toSearchHints(),
            semantics = semantics,
            length = col.type?.length,
            precision = col.type?.precision,
        )

    /**
     * Grounding Phase 1 (grammar 4.2) — the resolved entity/table `kind` for [block],
     * or null when the element declares no block or the block carried diagnostics
     * (absent from `resolved` — degrade, don't fail).
     */
    private fun entityKindOf(
        block: SemanticsBlock?,
        resolved: Map<SourceLocation, ResolvedSemantics>,
    ): String? = mentionSemanticsOf(block, resolved)?.kind

    /**
     * MS (vocabulary v3) — the WHOLE resolved entity/table block for [block], or null when the
     * element declares none or the block carried diagnostics (degrade, don't fail).
     */
    private fun mentionSemanticsOf(
        block: SemanticsBlock?,
        resolved: Map<SourceLocation, ResolvedSemantics>,
    ): ResolvedEntitySemantics? = block?.let { resolved[it.source] as? ResolvedEntitySemantics }

    /**
     * contracts §1.2 / MS-D2 — one legacy mention field, merged.
     *
     * The semantics block is the new spelling of `nameAttribute:`/`codeAttribute:`, so where it
     * declares one, THAT is the answer and consumers still reading the old string field keep
     * working on a model written only in the new surface. Where it does not, the legacy property
     * keeps today's path unchanged. The two never disagree here: a disagreement is an ERROR in the
     * analyzer and degrades the block, so `declared` is null by the time this runs and the legacy
     * value survives — MS-D2's "refuse to pick a winner" falls out of the degrade rather than
     * needing a rule of its own.
     */
    private fun mergedMention(
        declared: SymbolRef?,
        legacy: TtrReference?,
    ): String = declared?.path ?: legacy?.path ?: ""

    /** Grounding Phase 1 — the resolved attribute/column semantics for [block], or null. */
    private fun attrSemanticsOf(
        block: SemanticsBlock?,
        resolved: Map<SourceLocation, ResolvedSemantics>,
    ): ResolvedAttributeSemantics? = block?.let { resolved[it.source] as? ResolvedAttributeSemantics }

    private fun qnameList(v: PropertyValue?): List<QualifiedName> =
        when (v) {
            is PropertyValue.IdValue -> listOf(Reference.toQname(v.ref.path, "db", "dbo"))
            is PropertyValue.ListValue ->
                v.items.mapNotNull {
                    (it as? PropertyValue.IdValue)?.ref?.path?.let { p ->
                        Reference.toQname(p, "db", "dbo")
                    }
                }
            else -> emptyList()
        }

    /**
     * A `query:` binding target. A full reference (`er.query.x`, `db.dbo.x`) is taken as written. A short one
     * (`x`, `query.x`) defaults to the db lane here and is noted in [shortQueryTargets] by mapping id:
     * [resolveShortQueryTargets] points it at the loaded query of that name once every file is in — so a short
     * reference to a logical query (LQ L-1, `er.query.<name>`) resolves as it does in the editor.
     */
    private fun queryTarget(
        v: PropertyValue,
        mappingId: String,
        shortQueryTargets: MutableSet<String>,
        refuse: (SourceLocation, String) -> Unit,
    ): MappingTarget.SqlQuery {
        val name = targetName(v)
        if (name != null && name.split('.').size < 3) shortQueryTargets += mappingId
        return MappingTarget.SqlQuery(named("query", v, refuse))
    }

    /**
     * LQ (L-1) — the second half of [queryTarget]: a short `query:` target whose db-lane default names no loaded
     * query is pointed at the one loaded query of that name (a logical query, `er.query.<name>`). None, or more
     * than one, leaves the default — the query may come from another source, and an ambiguous name is not guessed.
     */
    private fun resolveShortQueryTargets(
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
        queries: Map<QualifiedName, Query>,
        shortQueryTargets: Set<String>,
    ) {
        if (shortQueryTargets.isEmpty()) return
        val byName = queries.keys.groupBy { it.name }
        mappings.replaceAll { m ->
            val target = ((m as? Er2DbEntityMapping)?.target as? MappingTarget.SqlQuery)?.qname
            if (target == null || m.internalId !in shortQueryTargets || target in queries) return@replaceAll m
            val only = byName[target.name]?.singleOrNull() ?: return@replaceAll m
            (m as Er2DbEntityMapping).copy(target = MappingTarget.SqlQuery(only))
        }
    }

    private data class ExplicitBindingRefs(
        val yamlEntity: String?,
        val table: String?,
    )

    // Profile links can carry dotted packages, and a package may begin with a schema's name, `db.retail`. Use the
    // declarations here because the typed snapshot keys are package-less and can collapse tables of the same physical
    // name.
    private fun resolveExplicitBindingRefs(
        mappings: MutableList<org.tatrman.ttr.metadata.model.Mapping>,
        refs: Map<Int, ExplicitBindingRefs>,
        files: List<LoadedFile>,
    ) {
        if (refs.isEmpty()) return
        val tables = mutableMapOf<String, QualifiedName>()
        val entities = mutableMapOf<String, QualifiedName>()
        for (file in files) {
            val pkg = file.declaredPackage ?: file.computedPackage
            for (def in file.definitions) {
                if (def !is TableDef && def !is EntityDef) continue
                val (schema, namespace) =
                    if (file.schemaCode.isEmpty()) schemaNamespaceForKind(def) else file.schemaCode to file.namespace
                val qn = qname(schema, namespace, def.name)
                val local = qn.dotted()
                if (def is TableDef) tables[local] = qn
                if (pkg.isEmpty()) continue
                val index = if (def is TableDef) tables else entities
                index["$pkg.$local"] = qn.copy(`package` = pkg)
            }
        }
        for ((index, ref) in refs) {
            val entity = ref.yamlEntity?.let(entities::get)
            val table = ref.table?.let(tables::get)
            if (entity == null && table == null) continue
            val mapping = mappings[index] as Er2DbEntityMapping
            mappings[index] =
                mapping.copy(
                    entity = entity ?: mapping.entity,
                    target = table?.let { MappingTarget.Table(it) } ?: mapping.target,
                )
        }
    }

    private fun refToQname(
        ref: TtrReference,
        defaultSchema: String,
        defaultNamespace: String,
    ): QualifiedName = Reference.toQname(ref.path, defaultSchema, defaultNamespace)

    companion object {
        /**
         * Grammar 0.16 — the automation stdlib's package ([org.tatrman.ttr.parser.loader.AutomationStdlib]); the
         * reconciler adds the stdlib once per project that declares `model automation` and has no such package.
         */
        const val AUTOMATION_STDLIB_PACKAGE = "automation"

        /**
         * Directive-less schema+namespace for a definition, keyed on its kind — the
         * loader-side counterpart of the published `defaultSchemaForKind` (item 2).
         * Reproduces the per-bucket conventions the directive-ful files used, so a
         * directive-less file reloads to the same model qnames: db objects under
         * `db.dbo`, entities under `er.entity`, relations under `er.relation`, roles
         * under `cnc.role`. A `query` is a db-schema object — its inner table refs
         * resolve within a database+schema — so it lives under `db.dbo` alongside
         * table/view/procedure/foreign_key. Only the mapping kinds are schema-pinned
         * inside [ingestDefinition] (always `map`), so their pair is unused.
         */
        private fun schemaNamespaceForKind(def: Definition): Pair<String, String> =
            when (definitionKind(def)) {
                "table", "view", "procedure", "foreign_key", "query" -> "db" to "dbo"
                "entity" -> "er" to "entity"
                "relation" -> "er" to "relation"
                "role" -> "cnc" to "role"
                else -> "" to "" // mappings / drill_maps: ingest hardcodes their schema
            }

        /**
         * [ModelObject.qname] of a definition of [file] of which the model keeps one for each name, whatever its package.
         * Null for any other: a world, an automation object, a row schema and a concept are kept with their package, and
         * of the bindings the model keeps every one.
         */
        private fun nameOf(
            def: Definition,
            file: LoadedFile,
        ): QualifiedName? {
            val (schema, namespace) =
                if (file.schemaCode.isEmpty()) schemaNamespaceForKind(def) else file.schemaCode to file.namespace
            return when (def) {
                is QueryDef ->
                    if (schema.equals("er", ignoreCase = true)) {
                        qname("er", "query", def.name)
                    } else {
                        qname(schema, namespace, def.name)
                    }
                is TableDef,
                is ViewDef,
                is ProcedureDef,
                is FkDef,
                is EntityDef,
                is RelationDef,
                is org.tatrman.ttr.parser.model.DrillMapDef,
                -> qname(schema, namespace, def.name)
                // A role of an automation text is an automation object.
                is RoleDef ->
                    qname("cnc", "role", def.name, "cnc").takeUnless {
                        schema == "automation" || def.entries.isNotEmpty()
                    }
                // An area has a name and no schema.
                is AreaDef -> qname("", "", def.name)
                else -> null
            }
        }

        /**
         * The definitions of [files] that share a kind and a name of the model and stand in several packages: for each such
         * name the last one of every package, in the order of [files]. The model has one of them.
         */
        internal fun inSeveralPackages(files: List<LoadedFile>): List<List<PackagedDefinition>> {
            val found = linkedMapOf<Pair<String, QualifiedName>, LinkedHashMap<String, PackagedDefinition>>()
            for (file in files) {
                val pkg = file.declaredPackage ?: file.computedPackage
                for (def in file.definitions) {
                    val name = nameOf(def, file) ?: continue
                    val kind = definitionKind(def)
                    val packages = found.getOrPut(kind to name) { linkedMapOf() }
                    packages.remove(pkg)
                    packages[pkg] = PackagedDefinition(pkg, kind.replace('_', ' '), def, file)
                }
            }
            return found.values.filter { it.size > 1 }.map { it.values.toList() }
        }

        /** [Model.sharedNames] of [files]. */
        fun sharedNames(files: List<LoadedFile>): Map<QualifiedName, List<String>> {
            val packages = mutableMapOf<QualifiedName, MutableSet<String>>()
            for (file in files) {
                for (def in file.definitions) {
                    if (def !is TableDef && def !is ViewDef && def !is QueryDef) continue
                    val name = nameOf(def, file) ?: continue
                    packages.getOrPut(name) { sortedSetOf() } += file.declaredPackage ?: file.computedPackage
                }
            }
            return packages.filterValues { it.size > 1 }.mapValues { it.value.toList() }
        }

        // M1 de-proto: was `QualifiedName.newBuilder()…build()` (proto). Behaviour
        // preserved — unknown schema-code token folds to UNSPECIFIED.
        fun qname(
            schemaCode: String,
            namespace: String,
            name: String,
            `package`: String = "",
        ): QualifiedName =
            QualifiedName(
                schemaCode =
                    try {
                        org.tatrman.ttr.metadata.model.SchemaCode
                            .valueOf(schemaCode.uppercase())
                    } catch (e: Exception) {
                        org.tatrman.ttr.metadata.model.SchemaCode.UNSPECIFIED
                    },
                namespace = namespace,
                name = name,
                `package` = `package`,
            )

        fun idFor(
            prefix: String,
            qn: QualifiedName,
        ): String {
            val packageSegment = if (qn.`package`.isNotEmpty()) "${qn.`package`}." else ""
            return "$prefix:${packageSegment}${qn.schemaCode}.${qn.namespace}.${qn.name}"
        }
    }
}

private fun ParseError.toLoadWarning(sourceId: String): LoadWarning =
    LoadWarning(sourceId = sourceId, file = file, line = line, column = column, message = message)

private fun ParseWarning.toLoadWarning(sourceId: String): LoadWarning =
    LoadWarning(sourceId = sourceId, file = file, line = line, column = column, message = message)

private fun definitionKind(def: org.tatrman.ttr.parser.model.Definition): String =
    when (def) {
        is org.tatrman.ttr.parser.model.TableDef -> "table"
        is org.tatrman.ttr.parser.model.ViewDef -> "view"
        is org.tatrman.ttr.parser.model.ProcedureDef -> "procedure"
        is org.tatrman.ttr.parser.model.FkDef -> "foreign_key"
        is org.tatrman.ttr.parser.model.EntityDef -> "entity"
        is org.tatrman.ttr.parser.model.AttributeDef -> "attribute"
        is org.tatrman.ttr.parser.model.RelationDef -> "relation"
        is org.tatrman.ttr.parser.model.Er2DbEntityDef -> "er2db_entity_mapping"
        is org.tatrman.ttr.parser.model.Er2DbAttributeDef -> "er2db_attribute_mapping"
        is org.tatrman.ttr.parser.model.Er2DbRelationDef -> "er2db_relation_mapping"
        is org.tatrman.ttr.parser.model.RoleDef -> "role"
        is org.tatrman.ttr.parser.model.Er2CncRoleDef -> "er2cnc_role_mapping"
        is org.tatrman.ttr.parser.model.QueryDef -> "query"
        is org.tatrman.ttr.parser.model.DrillMapDef -> "drill_map"
        is AreaDef -> "area"
        is org.tatrman.ttr.parser.model.ColumnDef -> "column"
        // Grammar 0.17 — a concept by its stereotype, a cn binding by its keyword (`'kind' definition not allowed …`).
        is org.tatrman.ttr.parser.model.ConceptDef -> def.stereotype
        is org.tatrman.ttr.parser.model.ConceptBindingDef -> def.bindingKind
        else -> "def"
    }

/** Tiers a reference never names by their code (review-114 B1; grammar 0.17). */
private val REFERENCE_EXCLUDED_TIERS =
    setOf(org.tatrman.ttr.metadata.model.SchemaCode.AUTOMATION, org.tatrman.ttr.metadata.model.SchemaCode.CN)

object Reference {
    /**
     * Best-effort qname resolution from a dotted path. The metadata service's
     * reconciler does the real work; this is the source-layer fallback.
     *
     * A 4+-part path is ambiguous and is disambiguated on whether `parts[1]` is a
     * recognised schema token (db/er/cnc/ws/obj):
     *  - **package.schema.namespace.name** — stock vocabulary, e.g. `cnc.cnc.role.master`
     *    (`parts[1] == "cnc"` is a schema token).
     *  - **schema.namespace.name** where `name` itself contains dots — e.g. the entity-attribute
     *    references `er.entity.store.store_id` and column targets
     *    `db.dbo.store.s_store_id` (`parts[1]` is `entity`/`dbo`, not a schema token). The name is
     *    everything after the namespace, so the qname matches the attribute's/column's canonical
     *    `qname(schema, namespace, "<owner>.<member>")` — see GH #53 (these previously misparsed to
     *    `package=schema-token, schemaCode=UNSPECIFIED`, so fuzzy attributes silently lost their
     *    er2db column mapping).
     *  - **package.schema.namespace.name with a package of several parts**, `shop.model.er.entity.store` — neither
     *    `parts[0]` nor `parts[1]` is a schema token; the first later one that is ends the package.
     * A 3-part path is `schema.namespace.name`; 2-part and 1-part fall back to the defaults.
     */
    fun toQname(
        path: String,
        defaultSchema: String,
        defaultNamespace: String,
    ): QualifiedName {
        val parts = path.split(".")
        return when (parts.size) {
            1 -> FileBasedSource.qname(defaultSchema, defaultNamespace, parts[0])
            2 -> FileBasedSource.qname(defaultSchema, parts[0], parts[1])
            3 -> FileBasedSource.qname(parts[0], parts[1], parts[2])
            else ->
                if (isSchema(parts[1])) {
                    // package.schema.namespace.name (stock vocabulary)
                    FileBasedSource.qname(parts[1], parts[2], parts.drop(3).joinToString("."), parts[0])
                } else {
                    // schema.namespace.name — the name carries the remaining dotted segments
                    val plain = FileBasedSource.qname(parts[0], parts[1], parts.drop(2).joinToString("."))
                    val schema = (2..parts.size - 3).firstOrNull { isSchema(parts[it]) }
                    if (schema == null || isSchema(parts[0])) {
                        plain
                    } else {
                        FileBasedSource.qname(
                            parts[schema],
                            parts[schema + 1],
                            parts.drop(schema + 2).joinToString("."),
                            parts.take(schema).joinToString("."),
                        )
                    }
                }
        }
    }

    /**
     * The first later part of the package [name] that is a schema's name, `db` of `shop.db`; null for none. In
     * `shop.db.er.entity.order` nothing tells the package from a schema that follows it, so [toQname] reads it wrongly.
     */
    fun schemaWord(name: String): String? = name.split(".").drop(1).firstOrNull(::isSchema)

    // `automation` is a tier of the model but never a reference's schema token: a package segment named `automation`
    // (`plant.automation.order.state`) stays a name. Nor is `cn` (grammar 0.17): concept refs resolve in
    // ttr-semantics, never here, and a db schema or package segment named `cn` keeps the reading it had.
    private fun isSchema(part: String): Boolean =
        org.tatrman.ttr.metadata.model
            .parseSchemaCode(part)
            .let { it != null && it !in REFERENCE_EXCLUDED_TIERS }
}

// ----- Phase 2.2 helpers -----

/** Convert a parser-side localised-string carrier into the model layer's. */
internal fun LocalizedStringValue?.toLocalizedText(): LocalizedText =
    this?.let { LocalizedText(byLanguage = it.byLanguage) } ?: LocalizedText.EMPTY

// ----- Search feature helpers -----

internal fun org.tatrman.ttr.parser.model.LocalizedStringListValue?.toLocalizedTextList(): LocalizedTextList =
    this?.let {
        org.tatrman.ttr.metadata.model
            .LocalizedTextList(byLanguage = it.byLanguage)
    }
        ?: org.tatrman.ttr.metadata.model.LocalizedTextList.EMPTY

/**
 * Grammar 0.12 (RV-P1.5, RV-32) + MV (member-vocabulary contracts §2.1) — the ONE boundary where a
 * `search { … }` block becomes [SearchHints.indexed] and [SearchHints.matchMethod].
 *
 * - An authored `method:` — ANY method, `EXACT` included — indexes the carrier, and rides along
 *   verbatim. Before MV only a partial method did, so `method: EXACT` had no member vocabulary.
 * - The deprecated `fuzzy: true` indexes too, as the `TYPOS(1)` grammar 0.12 maps it to (the parser
 *   model's own reading, `SearchHintsValue.fuzzy`, and `ttr-semantics`' `effectiveMatchMethod`), so
 *   the documented `fuzzy: true` → `method: TYPOS(1)` migration changes nothing downstream.
 * - An authored method wins over the deprecated boolean; `fuzzy: false` and a bare `searchable`
 *   index nothing.
 */
internal fun org.tatrman.ttr.parser.model.SearchHintsValue?.toSearchHints(): SearchHints {
    if (this == null) return org.tatrman.ttr.metadata.model.SearchHints.EMPTY
    val matchMethod = method?.toSurfaceText() ?: LEGACY_FUZZY_METHOD.takeIf { fuzzy }
    return org.tatrman.ttr.metadata.model.SearchHints(
        searchable = searchable,
        indexed = matchMethod != null,
        keywords = keywords.toLocalizedTextList(),
        patterns = patterns,
        descriptions = descriptions.toLocalizedTextList(),
        examples = examples,
        aliases = aliases,
        matchMethod = matchMethod,
        fuzzyAuthored = fuzzyAuthored,
    )
}

/** Grammar 0.12's reading of the deprecated `fuzzy: true` (`SearchHintsValue.fuzzy`'s own doc). */
private const val LEGACY_FUZZY_METHOD = "TYPOS(1)"

/** Resolve a parser-side dotted Reference to a [QualifiedName]. */
internal fun TtrReference.toQualifiedName(
    defaultSchema: String,
    defaultNamespace: String,
): QualifiedName = Reference.toQname(path, defaultSchema, defaultNamespace)

/**
 * MH — read `cardinality: { from: "0..*", to: "1" }` off a `def relation`.
 *
 * Until MH this was hardcoded to `Cardinality(0, -1, 0, -1)`: the property parsed, reached
 * [org.tatrman.ttr.parser.model.RelationDef.cardinality], and was then dropped on the floor, so
 * every loaded model claimed every relation was optional on both sides. Nothing in this repo read
 * the field, which is why it went unnoticed — MH's `reachedFrom.mandatory` is its first consumer,
 * and it is exactly the bound that distinguishes "the channel reading and the dimension reading
 * select the same rows" from "they differ".
 *
 * Bounds are the authored surface (`1` · `0..1` · `1..*` · `0..*` · `*` · `N`); `-1` is unbounded,
 * matching the previous hardcoded value. Anything unrecognised degrades to `0..*` — the widest,
 * least-claiming reading, and what a model that says nothing already meant.
 */
internal fun cardinalityOf(card: PropertyValue.ObjectValue?): Cardinality {
    val from = boundsOf(card, "from")
    val to = boundsOf(card, "to")
    return Cardinality(fromMin = from.first, fromMax = from.second, toMin = to.first, toMax = to.second)
}

private fun boundsOf(
    card: PropertyValue.ObjectValue?,
    side: String,
): Pair<Int, Int> {
    val raw =
        when (val v = card?.entries?.get(side)) {
            is PropertyValue.StringValue -> v.raw
            is PropertyValue.NumberValue -> v.raw.toInt().toString()
            is PropertyValue.IdValue -> v.ref.path
            else -> null
        }?.trim() ?: return 0 to -1

    fun bound(text: String): Int =
        if (text == "*" ||
            text.equals("N", ignoreCase = true)
        ) {
            -1
        } else {
            text.toIntOrNull() ?: -1
        }

    if (!raw.contains("..")) {
        val exact = bound(raw)
        // A bare `1` means exactly one; a bare `*`/`N` means "many", i.e. `0..*`.
        return if (exact < 0) 0 to -1 else exact to exact
    }
    val lo = bound(raw.substringBefore("..").trim())
    val hi = bound(raw.substringAfter("..").trim())
    return (if (lo < 0) 0 else lo) to hi
}

/**
 * A load issue's column is 1-based (`LoadReportIssue.column`, `ys/…` spans, parse errors); a [SourceLocation] column is
 * 0-based (ANTLR). Unknown (negative) stays as it is (review-269 F5).
 */
internal fun oneBased(column: Int): Int = if (column >= 0) column + 1 else column
