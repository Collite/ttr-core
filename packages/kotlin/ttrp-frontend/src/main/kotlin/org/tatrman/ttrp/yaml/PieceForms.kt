// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.rules.RuleProject
import java.nio.file.Files
import java.nio.file.Path

/**
 * A piece has one text, and one name of a kind is written once in a project. Its other form beside it, or a recipe of its
 * name anywhere in the project, is a second text that somebody edits alone. Two rule sets or two workflows of one name
 * are an error as well, and their own checks report them. A recipe derived from a Markdown text, which its `.ttrd`
 * beside it tells, is edited by nobody: the text of another language may derive the same one.
 */
object PieceForms {
    fun check(
        root: Path,
        open: TtrpDocument,
        openFile: String,
    ): List<TtrpDiagnostic> {
        if (!PieceFiles.isDocument(openFile)) return emptyList()
        val at = pieceOf(open) ?: return emptyList()
        val own = RuleProject.pathOf(openFile)
        val beside = PieceFiles.other(own).takeIf { Files.isRegularFile(it) }
        val others = listOfNotNull(beside) + sameRecipe(root, open, openFile).filterNot { it == beside }
        return others.map {
            val what =
                if (PieceFiles.isYaml("$it") == PieceFiles.isYaml(openFile)) {
                    "a recipe of this name too"
                } else {
                    "this piece in its other form"
                }
            TtrpDiagnostic(TtrpDiagnosticId.PRS_010, Severity.ERROR, "`$it` is $what; keep one of the two", at)
        }
    }

    /**
     * What a finding that a name is not in the project adds: the YAML files that hold no piece because of an error, for
     * the name may be in one of them. Empty when there is none.
     */
    fun unread(root: Path): String =
        RuleProject
            .sources(root, "") { PieceFiles.isYaml(it.toString()) }
            .filter { s -> pieceOf(s.document) == null && s.diagnostics.any { it.severity == Severity.ERROR } }
            .joinToString("") { "; `${it.path}` cannot be read, and may hold it" }

    private fun sameRecipe(
        root: Path,
        open: TtrpDocument,
        openFile: String,
    ): List<Path> {
        val name = recipeName(open, openFile) ?: return emptyList()
        // A caller may name the open file by its path in the project.
        val own = listOf(RuleProject.pathOf(openFile), root.resolve(openFile))
        return RuleProject
            .sources(root, "recipe") { file -> own.none { RuleProject.isSame(file, it) } && !isDerived(file) }
            .filter { recipeName(it.document, it.path.toString()) == name }
            .map { it.path }
    }

    private fun isDerived(file: Path): Boolean =
        "$file".endsWith(PieceFiles.TTR) &&
            Files.isRegularFile(file.resolveSibling("${file.fileName}".removeSuffix(PieceFiles.TTR) + ".ttrd"))

    private fun recipeName(
        document: TtrpDocument,
        file: String,
    ) = document.statements
        .filterIsInstance<RecipeDecl>()
        .firstOrNull()
        ?.let { RecipeCatalog.recipeName(it, file) }

    private fun pieceOf(document: TtrpDocument): SourceLocation? =
        document.statements.firstNotNullOfOrNull {
            when (it) {
                is RecipeDecl -> it.location
                is RulesDecl -> it.nameLocation
                is WorkflowDecl -> it.nameLocation
                else -> null
            }
        }
}
