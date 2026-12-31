// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform.rules

import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CaseFileException
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.project.ProjectNames
import org.tatrman.ttrp.project.TtrpManifestReader
import org.tatrman.ttrp.resolve.ModelRepo
import org.tatrman.ttrp.rules.RuleLibrary
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.rules.RuleSetChecker
import org.tatrman.ttrp.yaml.PieceFiles
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.stream.Stream
import kotlin.io.path.extension
import kotlin.io.path.name

/**
 * `ttrp test <path>`: the golden cases of the rule sets under a path. They live in a `tests` directory beside the
 * document that holds the rule set, one YAML file per rule set, and run on an embedded DuckDB. [path] is a directory, a
 * `.ttrp` document (the cases of its rule sets) or one golden file.
 *
 * Exit 0 every case passed · 1 a case failed, or a rule set or a golden file is wrong · 2 there was nothing to run.
 */
class RuleGoldenTests(
    /** The engine the cases run on; its connection is closed at the end of a run. */
    private val connect: () -> Connection = { DriverManager.getConnection("jdbc:duckdb:") },
    private val out: (String) -> Unit,
) {
    private class Project(
        val library: RuleLibrary,
        val declared: Map<String, Path>,
        val diagnostics: List<TtrpDiagnostic>,
    )

    private val projects = mutableMapOf<Path, Project>()

    /** The rule sets that a golden file under [path] is for. */
    fun withCases(path: Path): Set<String> =
        golden(path.toAbsolutePath().normalize())
            .mapNotNull { runCatching { RuleGoldenFile.parse(PieceFiles.read(it))?.ruleSet }.getOrNull() }
            .toSet()

    /** [only]: the cases of these rule sets, and of no other; null = of all. */
    fun run(
        path: Path,
        only: Set<String>? = null,
    ): Int =
        try {
            cases(path, only)
        } catch (e: UncheckedIOException) {
            out(refused(e.cause))
            1
        } catch (e: IOException) {
            out(refused(e))
            1
        }

    /** What a text or a directory that cannot be read is told by, with the name of its file where it is known. */
    private fun refused(e: IOException?): String {
        val why = if (e is AccessDeniedException) "no permission" else (e as? FileSystemException)?.reason ?: e?.message
        return "${(e as? FileSystemException)?.file ?: "ttrp test"}: it cannot be read: $why"
    }

    private fun cases(
        path: Path,
        only: Set<String>?,
    ): Int {
        val start = path.toAbsolutePath().normalize()
        if (!Files.exists(start)) {
            out("ttrp test: no such file or directory: $path")
            return 2
        }
        val files = golden(start)
        var passed = 0
        var failed = 0
        val broken = linkedSetOf<TtrpDiagnostic>()
        var wrong = 0
        connect().use { connection ->
            val runner = RuleGoldenRunner(connection)
            for (file in files) {
                val golden =
                    try {
                        val text = PieceFiles.read(file)
                        if (CaseFile.isCase(text)) {
                            val shown = only == null && (start == file || !Files.isRegularFile(start))
                            if (shown) out(byService(file, text))
                            continue
                        }
                        RuleGoldenFile.parse(text)
                    } catch (e: IOException) {
                        out(refused(e))
                        wrong++
                        continue
                    } catch (e: RuleGoldenException) {
                        out("$file: ${e.message}")
                        wrong++
                        continue
                    }
                if (golden == null) {
                    if (start == file || !Files.isRegularFile(start)) out("$file: skipped, it has no `rules:`")
                    continue
                }
                if (only != null && golden.ruleSet !in only) continue
                val project = project(file.parent.parent)
                val home = project.declared[golden.ruleSet]
                if (Files.isRegularFile(start) && start != file && home != start) continue
                val ruleSet = project.library.ruleSets[golden.ruleSet]
                broken += project.diagnostics
                if (ruleSet == null) {
                    out(
                        if (home == null) {
                            "$file: no rule set is named `${golden.ruleSet}`"
                        } else {
                            "$file: the rule set `${golden.ruleSet}` does not pass its checks"
                        },
                    )
                    wrong++
                    continue
                }
                if (golden.cases.isEmpty()) {
                    out("$file: it has no cases")
                    wrong++
                }
                for (r in runner.run(ruleSet, golden.cases)) {
                    if (r.passed) {
                        passed++
                        continue
                    }
                    failed++
                    out("FAILED ${golden.ruleSet}: ${r.case.name} ($file:${r.case.line})")
                    r.differences.forEach { out("  $it") }
                }
            }
        }
        // A rule set without a golden file is not run, but what is wrong with it is said.
        if (Files.isDirectory(start) || PieceFiles.isDocument("$start")) {
            for (doc in documents(start)) {
                broken +=
                    project(doc.parent).diagnostics.filter {
                        it.location.file == doc.toString() || it.id == TtrpDiagnosticId.WF_027
                    }
            }
        }
        broken
            .filter {
                it.severity == Severity.WARNING &&
                    it.id.id.startsWith(
                        "TTRP-RUL-",
                    )
            }.forEach { out(it.render()) }
        val errors = broken.filter { it.severity == Severity.ERROR }
        for (d in errors) {
            out(d.render())
            d.suggestedAlternative?.let { out("  ↳ suggested: $it") }
        }
        if (passed + failed + wrong + errors.size == 0) {
            out("ttrp test: no golden cases under $path — they are `tests/*.yaml` beside a rule set")
            return 2
        }
        out("${passed + failed} cases: $passed passed, $failed failed")
        return if (failed + wrong + errors.size == 0) 0 else 1
    }

    /** Whether such a file is right, the build says; the cases are run where the steps of a piece are. */
    private fun byService(
        file: Path,
        text: String,
    ): String {
        val piece =
            try {
                CaseFile.parse(text)?.piece
            } catch (e: CaseFileException) {
                e.piece
            }
        return "$file: the cases of ${piece?.let { "the $it" } ?: "a piece"} are run by the service"
    }

    /** The documents under [start] that hold a rule set. */
    private fun documents(start: Path): List<Path> {
        if (!Files.isDirectory(start)) return listOf(start)
        return walk(start) { all ->
            all
                .filter { PieceFiles.isDocument("$it") && Files.isRegularFile(it) && !skipped(start, it) }
                .filter { RuleProject.isSource(it) }
                .sorted()
                .toList()
        }
    }

    private fun golden(start: Path): List<Path> =
        when {
            Files.isDirectory(start) ->
                walk(start) { all -> all.filter { isGolden(it) && !skipped(start, it) }.sorted().toList() }
            PieceFiles.isDocument("$start") -> {
                val tests = start.parent.resolve(TESTS)
                if (Files.isDirectory(tests)) {
                    Files.list(tests).use { l ->
                        l.filter { isGolden(it) }.sorted().toList()
                    }
                } else {
                    emptyList()
                }
            }
            else -> listOf(start)
        }

    /** What is below [start], by the names it has there: a walk does not follow a link, not even the one it starts at. */
    private fun walk(
        start: Path,
        found: (Stream<Path>) -> List<Path>,
    ): List<Path> {
        val real = start.toRealPath()
        return Files.walk(real).use { all -> found(all.map { start.resolve(real.relativize(it)) }) }
    }

    private fun isGolden(p: Path) =
        (p.extension == "yaml" || p.extension == "yml") &&
            !PieceFiles.isDocument("$p") &&
            p.parent?.name == TESTS &&
            Files.isRegularFile(p)

    private fun skipped(
        start: Path,
        p: Path,
    ) = start.relativize(p).any { it.toString().startsWith(".") || it.toString() in RuleProject.SKIPPED }

    /** The rule sets a golden file beside [directory] can name: those of the whole project around it. */
    private fun project(directory: Path): Project {
        val manifest = TtrpManifestReader.resolve(directory)
        val root = if (manifest.found) manifest.manifest.manifestDir else directory
        return projects.getOrPut(root) {
            val documents = RuleProject.documents(root)
            val sources = documents.sources
            // One that begins a rule set and holds none for an error: nothing else says that it is not there.
            val unread =
                RuleProject.sources(root, "rules").filter { s ->
                    RuleProject.isMisread(s) &&
                        s.document.statements.none { it is RulesDecl } &&
                        HEAD.containsMatchIn(PieceFiles.read(s.path))
                }
            val index =
                if (manifest.found) {
                    ModelRepo.indexOf(
                        manifest.manifest.modelsRoot(),
                        manifest.manifest.extraModelRootPaths(),
                    )
                } else {
                    null
                }
            val library =
                RuleSetChecker(index).check(
                    sources.map { it.document },
                    documents.misreadFiles,
                    documents::alsoIn,
                )
            Project(
                library,
                sources
                    .flatMap { s ->
                        s.document.statements
                            .filterIsInstance<RulesDecl>()
                            .map { it.name to s.path }
                    }.toMap(),
                (sources + unread).flatMap { it.diagnostics } + library.diagnostics +
                    (index?.let { ProjectNames.check(root, it) } ?: emptyList()),
            )
        }
    }

    private companion object {
        const val TESTS = "tests"

        /** A line that begins with the word, or the word as the first of the document, indented or in braces. */
        val HEAD =
            Regex(
                "^\\x{FEFF}?[\"']?rules\\b|\\A\\x{FEFF}?(?:\\s|#.*\\R|---)*+\\{?\\s*[\"']?rules\\b",
                RegexOption.MULTILINE,
            )
    }
}
