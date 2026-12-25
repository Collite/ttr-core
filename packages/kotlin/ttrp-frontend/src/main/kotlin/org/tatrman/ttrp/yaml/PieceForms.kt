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
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.rules.RuleProject
import java.nio.file.Files
import java.nio.file.Path

/**
 * A piece has one text, and one name of a kind is written once in a project. Its other form beside it, or a recipe of its
 * name anywhere in the project, is a second text that somebody edits alone. Two rule sets or two workflows of one name
 * are an error as well, and their own checks report them. A recipe derived from a Markdown text, which its `.ttrd`
 * beside it tells, is edited by nobody: the text of another language may derive the same one, and not another one.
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
        val (derived, written) = sameRecipe(root, open, openFile).partition { isDerived(it.path) }
        val isDerived = isDerived(own)
        // A text without a file yet may be one that a build derives now, and then it is no text of its own.
        val second = if (isDerived || !Files.isRegularFile(own)) written else written + derived
        val others = listOfNotNull(beside) + second.map { it.path }.filterNot { it == beside }
        // What a build derives now is not what stands, and the build compares the Markdown texts themselves.
        val stands = isDerived && derived.isNotEmpty() && isSameRecipe(open, TtrpParser.parseFile(own).document)
        val differing = derived.filter { stands && !isSameRecipe(open, it.document) && !inTwoSkins(open, it.document) }
        val twice =
            others.map {
                val what =
                    if (PieceFiles.isYaml("$it") == PieceFiles.isYaml(openFile)) {
                        "a recipe of this name too"
                    } else {
                        "this piece in its other form"
                    }
                TtrpDiagnostic(TtrpDiagnosticId.PRS_010, Severity.ERROR, "`$it` is $what; keep one of the two", at)
            }
        return twice + differing.map { differ(own, it.path, recipeName(open, openFile).orEmpty(), at) }
    }

    /** Two texts, or what was derived from them, that say something else of one recipe. */
    fun differ(
        one: Path,
        other: Path,
        name: String,
        at: SourceLocation,
    ) = TtrpDiagnostic(
        TtrpDiagnosticId.DOC_002,
        Severity.ERROR,
        "`$one` and `$other` are different recipes, and both are `$name`",
        at,
        DIFFER,
    )

    /** Whether the two hold one recipe; places, comments and the Markdown texts they name do not count. */
    fun isSameRecipe(
        one: TtrpDocument,
        other: TtrpDocument,
    ): Boolean = shape(one) == shape(other)

    /** Whether the recipes at [files] are one: each derived from a text, and none of them says something else. */
    fun isOneDerived(files: List<Path>): Boolean {
        if (!files.all(::isDerived)) return false
        val documents = files.map { TtrpParser.parseString(PieceFiles.read(it), "$it").document }
        val first = documents.first()
        return documents.all { isSameRecipe(first, it) || inTwoSkins(first, it) }
    }

    /** Whether one has sentences in English where the other has them in Czech; what they say is known when they compile. */
    fun inTwoSkins(
        one: TtrpDocument,
        other: TtrpDocument,
    ): Boolean = skins(one) != skins(other)

    private fun shape(document: TtrpDocument) =
        TreeShape.of(
            document.copy(
                statements =
                    document.statements.map {
                        if (it is RecipeDecl) {
                            it.copy(
                                document = null,
                                name = null,
                            )
                        } else {
                            it
                        }
                    },
            ),
        )

    private fun skins(document: TtrpDocument) = SKIN.findAll(shape(document)).map { it.value }.toSet()

    private val SKIN = Regex("String:ttrb(-cs)?\\b(?!-)")
    const val DIFFER =
        "make the texts say the same and build each of them, or give one of the recipes a name of its own"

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
    ): List<RuleProject.Source> {
        val name = recipeName(open, openFile) ?: return emptyList()
        // A caller may name the open file by its path in the project.
        val own = listOf(RuleProject.pathOf(openFile), root.resolve(openFile))
        return RuleProject
            .sources(root, "recipe") { file -> own.none { RuleProject.isSame(file, it) } }
            .filter { recipeName(it.document, it.path.toString()) == name }
    }

    /** Whether the recipe at [file] was derived from a Markdown text. */
    fun isDerived(file: Path): Boolean =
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
