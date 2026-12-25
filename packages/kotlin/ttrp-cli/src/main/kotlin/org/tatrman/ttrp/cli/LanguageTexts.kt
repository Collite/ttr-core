// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.doc.DocExtraction
import org.tatrman.ttrp.doc.DocExtractor
import org.tatrman.ttrp.doc.ExtractedRecipe
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.recipe.RecipeCatalog
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PieceForms
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The other Markdown texts that derive a recipe of [file], such as the same document in another language: those in the
 * directory of [file], and those whose recipe stands derived in the project or in [output].
 *
 * The texts are compared and not what stands derived of them. Otherwise an author who changed all of them alike could
 * build none: each would differ from what the others derived before the change.
 */
internal class LanguageTexts(
    private val file: Path,
    private val output: Path,
    private val project: Path?,
) {
    class Other(
        val file: Path,
        val name: String,
        val recipe: ExtractedRecipe,
        val document: TtrpDocument,
        /** The recipe's directory below that of its text, for a text of several recipes. */
        val folder: Path,
    )

    private val read = mutableMapOf<Path, DocExtraction?>()

    private val beside: List<Path> by lazy {
        Files.list(file.parent).use { l -> l.filter { isMarkdown(it) }.sorted().toList() }
    }

    private val all: List<Path> by lazy { (project?.let(::walk).orEmpty() + beside).distinct() }

    /** The recipes that stand derived in the project, each with the file it was derived into. */
    private val derived: List<Pair<String, Path>> by lazy {
        project
            ?.let { root -> RuleProject.sources(root, "recipe", PieceForms::isDerived) }
            .orEmpty()
            .mapNotNull { s -> nameOf(s.document, s.path)?.let { it to s.path } }
    }

    fun of(recipe: ExtractedRecipe): List<Other> {
        val place = output.resolve(recipe.path)
        val name = nameOf(parse(recipe), place) ?: return emptyList()
        val standing = derived.filter { it.first == name }.map { it.second } + place
        val texts = beside + standing.distinct().flatMap { textsOf(it, isOwn = RuleProject.isSame(it, place)) }
        return texts.distinct().filterNot { RuleProject.isSame(it, file) }.mapNotNull { text ->
            val found = extract(text) ?: return@mapNotNull null
            found.recipes.firstNotNullOfOrNull { r ->
                val document = parse(r)
                val folder = if (found.recipes.size > 1) Path.of(r.path).parent else Path.of("")
                Other(text, name, r, document, folder).takeIf { nameOf(document, Path.of(r.path)) == name }
            }
        }
    }

    /** The texts that can have derived what stands at [place], by what its provenance says: a file name and a checksum. */
    private fun textsOf(
        place: Path,
        isOwn: Boolean,
    ): List<Path> {
        val sidecar = place.resolveSibling("${place.fileName}".removeSuffix(PieceFiles.TTR) + ".ttrd")
        if (!Files.isRegularFile(sidecar)) return emptyList()
        val said = runCatching { Json.parseToJsonElement(Files.readString(sidecar)) as JsonObject }.getOrNull()

        fun field(name: String) = (said?.get(name) as? JsonPrimitive)?.content
        val name = field("document")
        // In the place of [file] itself a text of its name is most likely the one before the last change.
        val byName = if (isOwn && name == "${file.fileName}") emptyList() else all.filter { "${it.fileName}" == name }
        return byName +
            all.filter { t ->
                field("documentSha") ==
                    extract(t)
                        ?.recipes
                        ?.firstOrNull()
                        ?.sidecar
                        ?.documentSha
            }
    }

    private fun extract(text: Path): DocExtraction? =
        read.getOrPut(text) {
            try {
                val source = PieceFiles.read(text)
                if ("recipe" !in source) return@getOrPut null
                DocExtractor.extract(source, "${text.fileName}").takeIf { it.diagnostics.isEmpty() }
            } catch (_: IOException) {
                null
            }
        }

    private fun walk(root: Path): List<Path> {
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val name = dir.fileName?.toString().orEmpty()
                    val skipped = dir != root && (name.startsWith(".") || name in RuleProject.SKIPPED)
                    return if (skipped) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (isMarkdown(file)) found.add(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return found.sorted()
    }

    companion object {
        fun parse(recipe: ExtractedRecipe): TtrpDocument = TtrpParser.parseString(recipe.text, recipe.path).document

        private fun isMarkdown(file: Path) = "$file".endsWith(".md") && Files.isRegularFile(file)

        private fun nameOf(
            document: TtrpDocument,
            file: Path,
        ): String? =
            document.statements
                .filterIsInstance<RecipeDecl>()
                .firstOrNull()
                ?.let { RecipeCatalog.recipeName(it, "$file") }
    }
}
