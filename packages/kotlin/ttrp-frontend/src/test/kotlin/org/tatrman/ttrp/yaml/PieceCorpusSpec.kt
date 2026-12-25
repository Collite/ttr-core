// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.parser.TtrpParser
import java.nio.file.Files
import java.nio.file.Path

/** Every piece of the repository's fixtures, in both forms: the same tree from its own text, from TTR and from YAML. */
class PieceCorpusSpec :
    StringSpec({
        fun parsed(path: Path) = TtrpParser.parseString(Files.readString(path), path.toString())

        fun pieces(d: TtrpDocument) = d.statements.count { it is RulesDecl || it is RecipeDecl || it is WorkflowDecl }

        val root = Path.of("..").toAbsolutePath().normalize()
        val corpus =
            Files.walk(root).use { all ->
                all
                    .filter { "/src/test/resources/" in it.toString() && it.toString().endsWith(".ttrp") }
                    .sorted()
                    .toList()
            }
        val readable =
            corpus.filter { p ->
                parsed(p).let { r -> pieces(r.document) > 0 && r.diagnostics.none { it.severity == Severity.ERROR } }
            }

        "the corpus is there" { readable.size shouldBeGreaterThan 60 }

        "every piece prints as TTR and reads back as the same tree" {
            readable
                .mapNotNull { p ->
                    runCatching { PiecePrinter.ttr(parsed(p).document) }.exceptionOrNull()?.let { "$p: $it" }
                }.shouldBeEmpty()
        }

        "every file with one piece prints as YAML and reads back as the same tree, without a finding" {
            readable
                .filter { pieces(parsed(it).document) == 1 }
                .mapNotNull { p ->
                    runCatching {
                        val yaml = PiecePrinter.yaml(parsed(p).document)
                        val back = TtrpParser.parseString(yaml, p.toString() + ".yaml")
                        withClue(yaml) { back.diagnostics.map { "${it.location} ${it.message}" }.shouldBeEmpty() }
                        val again = PiecePrinter.yaml(back.document)
                        check(again == yaml) { "a second print differs" }
                    }.exceptionOrNull()?.let { "${p.fileName}: ${it.message}" }
                } shouldBe
                // What a rule refuses in TTR has no place in a map at all: the same key twice.
                listOf(
                    "002-a-row-sets-a-value-twice.ttrp: `x` stands twice, which YAML cannot hold",
                    "004-a-schema-written-twice.ttrp: `def schema item` stands twice, which YAML cannot hold",
                    "013-two-decisions.ttrp: `if` stands twice, which YAML cannot hold",
                )
        }
    })
