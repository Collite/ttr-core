// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.tatrman.ttr.md.resolve.MemberCatalog
import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.UsesWorld
import org.tatrman.ttrp.bundle.BundleAssembler
import org.tatrman.ttrp.bundle.RecipeTwins
import org.tatrman.ttrp.bundle.RunManifest
import org.tatrman.ttrp.bundle.UsedPiece
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.ProjectModel
import org.tatrman.ttrp.project.ProjectNames
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.project.TtrpManifestReader
import org.tatrman.ttrp.resolve.ModelRepo
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PieceForms
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/** What a command over a project says of one place: a finding of the compiler, or of the model's own checks. */
data class Finding(
    val id: String,
    val severity: Severity,
    val message: String,
    val file: String,
    val line: Int,
    val column: Int,
    val suggestion: String? = null,
) {
    fun render(): String = "$file:$line:$column $id $message"

    companion object {
        fun of(d: TtrpDiagnostic) =
            Finding(
                d.id.id,
                d.severity,
                d.message,
                d.location.file,
                d.location.line,
                d.location.column,
                d.suggestedAlternative,
            )
    }
}

/** The directory is no project that a command can take whole; the message says why. */
class NoProject(
    message: String,
) : IllegalArgumentException(message)

/**
 * A whole model repository: the directory that holds the `modeler.toml` and everything below it. Its model texts are
 * loaded and checked, and every document is compiled. A document of a recipe, of a workflow or of a program makes a
 * bundle; one of rule sets is checked. Markdown documents are not read: what they hold is written beside them.
 */
class ModelRepository private constructor(
    val root: Path,
    val manifest: TtrpManifest,
    private val manifestFindings: List<Finding>,
) {
    /** A document that makes a bundle, and the bundle, which stands in a directory of its own until it is moved. */
    class Piece(
        val document: Path,
        val bundle: BundleAssembler.BundleResult,
    ) {
        private val manifest = bundle.manifest
        val kind: String =
            when {
                manifest.kind == RunManifest.WORKFLOW -> "workflow"
                manifest.recipe != null -> "recipe"
                else -> "program"
            }
        val name: String = manifest.recipe?.name ?: manifest.name ?: manifest.program
        val folder: String = bundle.dir.fileName.toString()

        /** Whether it is a recipe that a Markdown text derived; the text of another language may derive it as well. */
        internal val isDerived: Boolean get() = kind == "recipe" && PieceForms.isDerived(document)
        val uses: List<UsedPiece> = manifest.uses.orEmpty()
    }

    class Compiled(
        val pieces: List<Piece>,
        val findings: List<Finding>,
        /** How many documents and how many model texts were read. */
        val documents: Int = 0,
        val modelTexts: Int = 0,
    ) {
        val errors: List<Finding> get() = findings.filter { it.severity == Severity.ERROR }
    }

    /** Compiles everything into [work]. */
    fun compile(
        work: Path,
        language: String = "en",
        members: MemberCatalog? = null,
    ): Compiled {
        val findings = linkedSetOf<Finding>()
        findings += manifestFindings
        findings +=
            manifest.extraModelRoots
                .zip(
                    manifest.extraModelRootPaths(),
                ).filterNot { Files.isDirectory(it.second) }
                .map {
                    Finding(
                        "no-model-root",
                        Severity.ERROR,
                        "`extra-model-roots` names `${it.first}`, and there is no such directory",
                        "${root.resolve("modeler.toml")}",
                        1,
                        0,
                    )
                }
        findings += NotRead.of(root, ProjectModel.roots(manifest))
        // What the rest says would be about a part of the project only.
        if (findings.any { it.id == NotRead.ID && it.severity == Severity.ERROR }) {
            return Compiled(emptyList(), findings.sortedWith(ORDER))
        }
        val model = ProjectModel.load(manifest, ProjectNames.of(root))
        val modelTexts = model.result.files.count { f -> f.storageFile.rootPath in model.roots }
        for (issue in model.report.issues) {
            findings +=
                Finding(
                    issue.code,
                    if (issue.severity == LoadIssue.Severity.ERROR) Severity.ERROR else Severity.WARNING,
                    issue.message,
                    issue.file ?: "$root",
                    issue.line.coerceAtLeast(0),
                    (issue.column - 1).coerceAtLeast(0),
                )
        }
        val sources = RuleProject.sources(root, "")
        // Nothing read is nothing checked, and an empty list of errors would say the opposite.
        if (modelTexts == 0 && sources.isEmpty() && model.report.ok) {
            val looked = (listOf(manifest.modelsRoot()) + manifest.extraModelRootPaths()).joinToString(" and ")
            throw NoProject(
                "$root has no document, and there is no model text in $looked; the `modeler.toml` " +
                    "names the directories of a model as `extra-model-roots` under `[ttrp]`" +
                    findings.filter { it.id == NotRead.ID }.joinToString("") { "\n${it.render()}" },
            )
        }
        val pipeline = TtrpPipeline(manifest, manifest.modelsRoot(), memberCatalog = members)
        val pieces = mutableListOf<Piece>()
        sources.forEachIndexed { i, source ->
            val text = PieceFiles.read(source.path)
            val file = source.path.toString()
            val alone =
                source.document.statements.all {
                    it is RulesDecl || it is SchemaDecl || it is ImportDecl || it is UsesWorld
                }
            if (alone) {
                findings += pipeline.check(text, file).diagnostics.map(Finding::of)
                return@forEachIndexed
            }
            try {
                val bundle =
                    BundleAssembler(ToolchainVersion.current).build(
                        source = text,
                        fileName = file,
                        pipelineManifest = manifest,
                        modelsRoot = manifest.modelsRoot(),
                        outDir = Files.createDirectories(work.resolve("$i")),
                        memberCatalog = members,
                        recipeDir = source.path.parent,
                        language = language,
                        pipeline = pipeline,
                    )
                findings += bundle.diagnostics.map(Finding::of)
                pieces += Piece(source.path, bundle)
            } catch (e: BundleAssembler.BundleRefused) {
                findings += e.diagnostics.map(Finding::of)
            } catch (e: TtrpEmitException) {
                findings +=
                    Finding(
                        e.id.code,
                        Severity.ERROR,
                        e.message ?: e.detail,
                        e.location?.file ?: file,
                        e.location?.line ?: 1,
                        e.location?.column ?: 0,
                        e.suggestedAlternative,
                    )
            } catch (e: IllegalArgumentException) {
                findings += Finding(BUILD, Severity.ERROR, e.message ?: "the document does not build", file, 1, 0)
            } catch (e: IllegalStateException) {
                // A program whose engine has no connection in the world.
                findings += Finding(BUILD, Severity.ERROR, e.message ?: "the document does not build", file, 1, 0)
            }
        }
        // The texts of which another one gives the bundle.
        val twins = mutableSetOf<Path>()
        for (same in pieces.groupBy { it.name }.values.filter { it.size > 1 && it.all(Piece::isDerived) }) {
            val first = same.first()
            val differing = same.drop(1).filterNot { RecipeTwins.isOne(first.bundle.manifest, it.bundle.manifest) }
            findings +=
                differing.map {
                    val at = SourceLocation.UNKNOWN.copy(file = "${it.document}", line = 1)
                    val where = RecipeTwins.where(first.bundle.manifest, it.bundle.manifest)
                    Finding.of(PieceForms.differ(it.document, first.document, it.name, at, where))
                }
            pieces -= same.drop(1).toSet()
            twins += same.drop(1).map { it.document }
        }
        // Also where a file system takes two names for one.
        for (same in pieces.groupBy { it.folder.lowercase() }.values.filter { it.size > 1 }) {
            val files = same.joinToString(" and ") { "${it.document}" }
            findings +=
                Finding(
                    BUILD,
                    Severity.ERROR,
                    "one bundle `${same.first().folder}` would come from $files; a piece has a name of its own",
                    "${same.last().document}",
                    1,
                    0,
                )
        }
        ModelRepo.index(model.result)?.let { index ->
            val asked = pieces.flatMap { it.uses }.filter { it.kind == CaseFile.LLM_CALL }.map { it.name }
            // A piece with an error has no bundle that says which calls it asks.
            val known = findings.none { it.severity == Severity.ERROR }
            val whole = sources.filterNot { it.path in twins }
            findings += ProjectCases(root, whole, index, asked.toSet().takeIf { known }).findings(findings.toList())
        }
        findings += ReviewedRoutes(pieces).check(model.result.files)
        return Compiled(
            pieces.sortedBy { it.folder },
            // The model's checks have the names of the workflows and the recipes, so an unknown one is found there.
            findings.filter { it.id != TtrpDiagnosticId.WF_027.id }.sortedWith(ORDER),
            sources.size,
            modelTexts,
        )
    }

    /**
     * Compiles everything and puts the bundles into [out], all of them or, when anything has an error, none. What an
     * earlier build left for a piece is replaced.
     */
    fun build(
        out: Path,
        language: String,
        members: MemberCatalog?,
    ): Built {
        val target = real(out)
        ProjectModel.roots(manifest).firstOrNull { target.startsWith(it) }?.let {
            throw NoProject(
                "the bundles cannot go into $target: a bundle holds model texts, and the project reads every one " +
                    "below $it as its own; give another directory with --out",
            )
        }
        // Beside its place, so that a bundle is moved there and never written there.
        val near = generateSequence(target) { it.parent }.first(Files::isDirectory)
        return inDirectory(Files.createTempDirectory(near, ".ttrp-build")) { work ->
            val compiled = compile(work, language, members)
            if (compiled.errors.isNotEmpty()) return@inDirectory Built(compiled, emptyList(), emptyList())
            Files.createDirectories(target)
            compiled.pieces.map { target.resolve(it.folder) }.forEach(::replaceable)
            install(compiled.pieces, target, work.resolve("replaced"))
            val own = compiled.pieces.map { it.folder }.toSet()
            val left =
                Files.list(target).use { l ->
                    l.filter { "${it.fileName}".endsWith(".bundle") && "${it.fileName}" !in own }.sorted().toList()
                }
            Built(compiled, compiled.pieces.map { out.resolve(it.folder) }, left)
        }
    }

    class Built(
        val compiled: Compiled,
        val bundles: List<Path>,
        /** Bundles in the directory that no piece of the project makes. */
        val left: List<Path>,
    )

    /** A build replaces an earlier bundle or an empty directory, and nothing else that someone put there. */
    private fun replaceable(place: Path) {
        if (!Files.exists(place, LinkOption.NOFOLLOW_LINKS)) return
        val why =
            when {
                Files.isSymbolicLink(place) -> "a link and no bundle"
                !Files.isDirectory(place) -> "a file and no bundle"
                isBundle(place) || Files.list(place).use { it.findAny().isEmpty } -> return
                else -> "a directory and no bundle: it has no `manifest.json` of one"
            }
        throw NoProject(
            "$place is $why, so the build does not replace it; move it, or give another --out",
        )
    }

    private fun isBundle(place: Path): Boolean {
        val manifest = place.resolve("manifest.json")
        if (!Files.isRegularFile(manifest)) return false
        val json = runCatching { Json.parseToJsonElement(Files.readString(manifest)) }.getOrNull() as? JsonObject
        return json != null && "schemaVersion" in json && "toolchain" in json
    }

    private fun install(
        pieces: List<Piece>,
        target: Path,
        replaced: Path,
    ) {
        Files.createDirectories(replaced)
        val moved = mutableListOf<Piece>()
        try {
            for (p in pieces) {
                val place = target.resolve(p.folder)
                if (Files.exists(place, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(place, replaced.resolve(p.folder), StandardCopyOption.ATOMIC_MOVE)
                }
                moved += p
                Files.move(p.bundle.dir, place, StandardCopyOption.ATOMIC_MOVE)
            }
        } catch (e: IOException) {
            for (p in moved) {
                remove(target.resolve(p.folder))
                val old = replaced.resolve(p.folder)
                if (Files.exists(old, LinkOption.NOFOLLOW_LINKS)) Files.move(old, target.resolve(p.folder))
            }
            throw e
        }
    }

    companion object {
        /** What no diagnostic of the compiler says, under one id. */
        private const val BUILD = "build"

        private val ORDER = compareBy<Finding>({ it.file }, { it.line }, { it.column }, { it.id })

        /** The project that [directory] is, for [command] to name in what it says when it is none. */
        fun open(
            directory: Path,
            command: String,
        ): ModelRepository {
            val dir = directory.toAbsolutePath().normalize()
            if (!Files.isDirectory(dir)) throw NoProject("$command: no such directory: $directory")
            val found = TtrpManifestReader.resolve(dir)
            if (!Files.isRegularFile(dir.resolve("modeler.toml"))) {
                throw NoProject(
                    "$command: $directory holds no `modeler.toml`, so it is no project; " +
                        if (found.found) {
                            "the project is ${found.manifest.manifestDir.toRealPath()}"
                        } else {
                            "no directory above it holds one either"
                        },
                )
            }
            return ModelRepository(dir, found.manifest, found.diagnostics.map(Finding::of))
        }

        /** Runs [action] in [directory], which is gone afterwards. */
        fun <T> inDirectory(
            directory: Path = Files.createTempDirectory("ttrp-project"),
            action: (Path) -> T,
        ): T =
            try {
                action(directory)
            } finally {
                remove(directory)
            }

        /** Removes [path] and what is below it. A link goes, and what it names stays. */
        private fun remove(path: Path) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(
                path,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult = gone(file)

                    override fun visitFileFailed(
                        file: Path,
                        exc: IOException,
                    ): FileVisitResult = gone(file)

                    override fun postVisitDirectory(
                        dir: Path,
                        exc: IOException?,
                    ): FileVisitResult = gone(dir)

                    // What cannot be removed stays: the bundles are in their places by then.
                    private fun gone(file: Path): FileVisitResult {
                        runCatching { Files.deleteIfExists(file) }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

        /** Where [path] is, links resolved as far as it exists. */
        private fun real(path: Path): Path {
            val full = path.toAbsolutePath().normalize()
            val there = generateSequence(full) { it.parent }.first(Files::exists)
            return there.toRealPath().resolve(there.relativize(full)).normalize()
        }
    }
}
