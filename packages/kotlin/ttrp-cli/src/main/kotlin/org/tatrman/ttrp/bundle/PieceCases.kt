// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.md.resolve.MemberCatalog
import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationObject
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.cases.CaseChecks
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CaseFileException
import org.tatrman.ttrp.cases.CaseFinding
import org.tatrman.ttrp.cases.CasePiece
import org.tatrman.ttrp.cases.CasePieceName
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.resolve.ModelIndex
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The golden cases that go into the bundle of a recipe or a workflow: its own, the YAML files in `tests` beside its
 * document, and the golden sets of the LLM calls that it asks, those in `tests` beside the model text of the call. A file
 * is taken as it stands. One of another piece is left out.
 */
internal class PieceCases private constructor(
    /** The path in the bundle and the text. */
    val files: Map<String, String>,
    val diagnostics: List<TtrpDiagnostic>,
    private val own: List<Pair<Path, CaseFile.Runs>>,
) {
    val errors: List<TtrpDiagnostic> get() = diagnostics.filter { it.severity == Severity.ERROR }

    /** A warning for each own case that was made on another text of the piece than the one with [fingerprint]. */
    fun olderThan(fingerprint: String): List<TtrpDiagnostic> =
        own.flatMap { (path, file) -> CaseChecks.olderThan(file, fingerprint).map { diagnostic(path, it) } }

    companion object {
        /** The directory of the cases, beside a document and in a bundle. */
        const val TESTS = "tests"

        /**
         * [directory] is that of the piece's document; null for a text that is in no file, which has no cases. [taken] are
         * the files that the bundle has already, by their path in it. [piece] is asked for only when there is a case.
         */
        fun of(
            name: CasePieceName,
            directory: Path?,
            calls: List<AutomationLlmCall>,
            index: ModelIndex,
            taken: Map<String, Path> = emptyMap(),
            piece: () -> CasePiece,
        ): PieceCases {
            val files = sortedMapOf<String, String>()
            val from = taken.toMutableMap()
            val found = mutableListOf<TtrpDiagnostic>()
            val own = mutableListOf<Pair<Path, CaseFile.Runs>>()
            if (directory == null) return PieceCases(files, found, own)

            fun take(
                path: Path,
                text: String,
            ) {
                val place = "$TESTS/${path.fileName}"
                val other = from.put(place, path)
                if (other != null && !Files.isSameFile(other, path)) {
                    val both = "$other and $path would both be `$place` in the bundle of the $name"
                    found += diagnostic(path, CaseFinding(TtrpDiagnosticId.CASE_006, 1, both))
                } else {
                    files[place] = text
                }
            }
            val checked by lazy(LazyThreadSafetyMode.NONE, piece)
            for ((path, text) in cases(directory)) {
                val file = read(path, text) { if (it.piece == null || it.piece == name) found += said(path, it) }
                if (file !is CaseFile.Runs || file.piece != name) continue
                found += CaseChecks.check(file, checked).map { diagnostic(path, it) }
                own += path to file
                take(path, text)
            }
            for (call in calls.distinctBy { it.qname }) {
                val beside = directoryOf(call) ?: continue
                for ((path, text) in cases(beside)) {
                    val named = CasePieceName(CaseFile.LLM_CALL, call.qname.name)
                    val file = read(path, text) { if (it.piece == null || it.piece == named) found += said(path, it) }
                    if (file !is CaseFile.GoldenSet || file.piece != named) continue
                    found += check(path, file, call, index)
                    take(path, text)
                }
            }
            return PieceCases(files, found, own)
        }

        /**
         * What a build of the document [source] at [file] says of its cases, and nothing else of it. Nothing is written. For
         * a recipe or a workflow that builds.
         */
        fun findings(
            source: String,
            file: Path,
            manifest: TtrpManifest,
            modelsRoot: Path,
            members: MemberCatalog? = null,
        ): List<TtrpDiagnostic> {
            val said =
                try {
                    BundleAssembler()
                        .build(
                            source = source,
                            fileName = "$file",
                            pipelineManifest = manifest,
                            modelsRoot = modelsRoot,
                            outDir = file.parent,
                            recipeDir = file.parent,
                            writeArtifacts = false,
                            pipeline = TtrpPipeline(manifest, modelsRoot, memberCatalog = members),
                        ).diagnostics
                } catch (e: BundleAssembler.BundleRefused) {
                    e.diagnostics
                } catch (_: TtrpEmitException) {
                    // A document that does not build for another reason: that is no matter of a case.
                    emptyList()
                } catch (_: IllegalArgumentException) {
                    emptyList()
                } catch (_: IllegalStateException) {
                    emptyList()
                }
            return said.filter { it.id.id.startsWith(CODES) }
        }

        /** The case files of `tests/` in [directory] with their texts, by their names. */
        fun cases(directory: Path): List<Pair<Path, String>> {
            val tests = directory.resolve(TESTS)
            if (!Files.isDirectory(tests)) return emptyList()
            val files = Files.list(tests).use { all -> all.filter { isYaml(it) }.sorted().toList() }
            return files.mapNotNull { path -> text(path)?.let { path to it } }
        }

        fun isYaml(path: Path): Boolean {
            val name = "${path.fileName}"
            return Files.isRegularFile(path) && !name.startsWith(".") && name.substringAfterLast('.', "") in YAML
        }

        /**
         * The text of [path] when that is a case file, else null. Bytes that are no UTF-8 come as U+FFFD, for a file to be
         * recognised; [read] refuses it.
         */
        fun text(path: Path): String? = Files.readAllBytes(path).decodeToString().takeIf { CaseFile.isCase(it) }

        /** [text] as a case file. Null when it cannot be read, which [refused] is told. */
        fun read(
            path: Path,
            text: String,
            refused: (CaseFileException) -> Unit,
        ): CaseFile? =
            try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path)))
                CaseFile.parse(text)
            } catch (_: CharacterCodingException) {
                refused(CaseFileException(1, "it is no UTF-8 text"))
                null
            } catch (e: CaseFileException) {
                refused(e)
                null
            }

        /** What is wrong with the golden set [file] of [call]. */
        fun check(
            path: Path,
            file: CaseFile.GoldenSet,
            call: AutomationLlmCall,
            index: ModelIndex,
        ): List<TtrpDiagnostic> {
            val all = index.automationAll()

            // That of the call's own package before another one.
            fun <T : AutomationObject> List<T>.named(name: String): T? {
                val named = filter { it.qname.name == name }
                return named.firstOrNull { index.packageOf(it) == index.packageOf(call) } ?: named.firstOrNull()
            }
            return CaseChecks
                .check(
                    file,
                    call,
                    closed = { all.filterIsInstance<AutomationClosedList>().named(it) },
                    templates = { all.filterIsInstance<AutomationTemplateList>().named(it) },
                ).map { diagnostic(path, it) }
        }

        /** The directory of the model text that defines [call]; null for one that is in no file. */
        fun directoryOf(call: AutomationLlmCall): Path? =
            call.sourceFile
                .takeIf { it.isNotEmpty() }
                ?.let { runCatching { Path.of(it) }.getOrNull() }
                ?.takeIf { Files.isRegularFile(it) }
                ?.parent

        fun said(
            path: Path,
            e: CaseFileException,
        ) = diagnostic(path, CaseFinding(TtrpDiagnosticId.CASE_001, e.line, e.detail))

        fun diagnostic(
            path: Path,
            f: CaseFinding,
        ) = TtrpDiagnostic(
            f.id,
            if (f.warning) Severity.WARNING else Severity.ERROR,
            f.message,
            SourceLocation.UNKNOWN.copy(file = "$path", line = f.line, column = 0),
        )

        private val YAML = setOf("yaml", "yml")

        /** How the codes begin of what is said of a case. */
        private const val CODES = "TTRP-CASE-"
    }
}
