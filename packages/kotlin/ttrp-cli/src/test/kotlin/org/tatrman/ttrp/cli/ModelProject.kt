// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PiecePrinter
import java.nio.file.Files
import java.nio.file.Path

/** The model repository that releases blocked orders, copied to a place of its own and changed there. */
class ModelProject private constructor(
    val root: Path,
) {
    val bundles: Path = root.resolveSibling("bundles")

    /** One text of the project, in which [before] stands exactly once. */
    fun change(
        file: String,
        before: String,
        after: String,
    ) {
        val text = Files.readString(root.resolve(file))
        check(text.split(before).size == 2) { "$before is not once in $file" }
        Files.writeString(root.resolve(file), text.replace(before, after))
    }

    fun write(
        file: String,
        text: String,
    ) {
        Files.createDirectories(root.resolve(file).parent)
        Files.writeString(root.resolve(file), text)
    }

    /** Writes each document that [which] takes in YAML in place of TTR, but a program, which has no YAML form. */
    fun yaml(which: (String) -> Boolean = { true }): List<String> {
        val documents =
            Files.walk(root).use { all -> all.filter { "$it".endsWith(PieceFiles.TTR) }.sorted().toList() }
        return documents.filter { which("${root.relativize(it)}") }.mapNotNull { file ->
            val document = TtrpParser.parseFile(file).document
            if (document.statements.none {
                    it is RecipeDecl || it is RulesDecl || it is WorkflowDecl
                }
            ) {
                return@mapNotNull null
            }
            Files.writeString(PieceFiles.other(file), PiecePrinter.yaml(document))
            Files.delete(file)
            "${root.relativize(PieceFiles.other(file))}"
        }
    }

    fun run(vararg args: String): CliktCommandTestResult = ttrp().test(args.toList())

    fun build(): CliktCommandTestResult = run("build", "$root", "--out", "$bundles")

    /** The names of what a build left. */
    fun built(): List<String> =
        if (Files.isDirectory(bundles)) {
            Files.list(bundles).use { l -> l.map { it.fileName.toString() }.sorted().toList() }
        } else {
            emptyList()
        }

    companion object {
        const val WORLD = "hartland/worlds/hero.ttrm"
        const val MODEL = "hartland/model/er.ttrm"
        const val PARAMETERS = "hartland/automation/operations.ttrm"
        const val PAYMENT = "hartland/recipes/release_payment_block.ttrp"

        private fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)

        fun <T> with(action: ModelProject.() -> T): T {
            val dir = Files.createTempDirectory("model-project")
            try {
                val root = dir.resolve("project")
                locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero")
                    .toFile()
                    .copyRecursively(root.toFile())
                Files.writeString(
                    root.resolve("modeler.toml"),
                    "[ttrp]\nworld = \"hartland.worlds.hero\"\nextra-model-roots = [\".\"]\n",
                )
                return ModelProject(root).action()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        fun golden(workflow: String): String =
            Files.readString(locate("packages/kotlin/ttrp-cli/src/test/resources/fixtures/hero/$workflow.json"))
    }
}
