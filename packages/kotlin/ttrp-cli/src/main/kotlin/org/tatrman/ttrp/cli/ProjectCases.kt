// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.bundle.PieceCases
import org.tatrman.ttrp.cases.CaseFile
import org.tatrman.ttrp.cases.CaseFinding
import org.tatrman.ttrp.cases.CasePieceName
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.RuleProject
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The case files of a whole project. The build of a piece reads those that it takes; here is said what no build of one
 * piece can see: a case of a piece that is not in the project, one in a directory where nobody looks for it, and the
 * golden set of a call that nobody asks.
 */
internal class ProjectCases(
    private val root: Path,
    /** Without a text whose recipe has its bundle from another one: the cases beside it would be in none. */
    private val sources: List<RuleProject.Source>,
    private val index: ModelIndex,
    /** The calls that a piece asks; null when that is not known, for a piece has an error. */
    private val asked: Set<String>?,
) {
    /** The directories of the documents, or of the model texts, that define the pieces of each name. */
    private val homes: Map<CasePieceName, Set<Path>> by lazy {
        (
            sources.flatMap { s ->
                s.document.statements.mapNotNull { d ->
                    when (d) {
                        is WorkflowDecl -> CasePieceName(CaseFile.WORKFLOW, d.name)
                        is RecipeDecl -> CasePieceName(CaseFile.RECIPE, RecipeCatalog.recipeName(d, "${s.path}"))
                        else -> null
                    }?.let { it to s.path.parent }
                }
            } +
                calls().mapNotNull { c ->
                    PieceCases.directoryOf(c)?.let { CasePieceName(CaseFile.LLM_CALL, c.qname.name) to it }
                }
        ).groupBy({ it.first }, { it.second }).mapValues { (_, all) -> all.map { it.toRealPath() }.toSet() }
    }

    /** What is wrong, but for [said], which the builds of the pieces have found. */
    fun findings(said: Collection<Finding>): List<Finding> {
        val known = said.map(::key).toSet()
        return files().flatMap(::of).filter { key(it) !in known }
    }

    /** One file may have two paths, by its document and by its model text. */
    private fun key(f: Finding) =
        Triple(runCatching { Path.of(f.file).toRealPath() }.getOrNull() ?: f.file, f.line, f.message)

    private fun calls() = index.automationAll().filterIsInstance<AutomationLlmCall>()

    private fun of(path: Path): List<Finding> {
        val text = PieceCases.text(path) ?: return emptyList()
        val found = mutableListOf<Finding>()

        fun say(
            line: Int,
            message: String,
            id: TtrpDiagnosticId = TtrpDiagnosticId.CASE_002,
            warning: Boolean = false,
        ) {
            found += Finding.of(PieceCases.diagnostic(path, CaseFinding(id, line, message, warning)))
        }
        val file = PieceCases.read(path, text) { found += Finding.of(PieceCases.said(path, it)) } ?: return found
        val piece = file.piece
        val home = homes[piece]
        val here = path.parent.parent.toRealPath()
        if (home == null) {
            say(file.line, "this project has no $piece")
        } else if (here !in home) {
            val places = home.joinToString(" or ") { "`${shown(it.resolve(PieceCases.TESTS))}`" }
            say(file.line, "the cases of the $piece are looked for in $places, beside the text that defines it")
        } else if (file is CaseFile.GoldenSet && asked != null && piece.name !in asked) {
            say(
                file.line,
                "no recipe and no workflow uses the $piece, so its golden set is in no bundle and is not run",
                TtrpDiagnosticId.CASE_007,
                warning = true,
            )
            // Nobody else reads it.
            val call = calls().first { it.qname.name == piece.name && PieceCases.directoryOf(it)?.toRealPath() == here }
            found += PieceCases.check(path, file, call, index).map { Finding.of(it) }
        }
        return found
    }

    private fun shown(directory: Path): Path {
        val from = root.toRealPath()
        return if (directory.startsWith(from)) from.relativize(directory) else directory
    }

    /** Every YAML file in a directory `tests` below the root, without what a build made. */
    private fun files(): List<Path> {
        // A walk does not follow a link, not even the one it starts at.
        val from = root.toRealPath()
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            from,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val name = "${dir.fileName}"
                    val skipped =
                        dir != from && (name.startsWith(".") || name in RuleProject.SKIPPED || isBundle(dir, name))
                    return if (skipped) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if ("${file.parent.fileName}" == PieceCases.TESTS && PieceCases.isYaml(file)) found.add(file)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return found.map { root.resolve(from.relativize(it)) }.sorted()
    }

    /** A bundle has the cases of its piece, and a build may leave it in the project. */
    private fun isBundle(
        dir: Path,
        name: String,
    ) = name.endsWith(".bundle") && Files.isRegularFile(dir.resolve("manifest.json"))
}
