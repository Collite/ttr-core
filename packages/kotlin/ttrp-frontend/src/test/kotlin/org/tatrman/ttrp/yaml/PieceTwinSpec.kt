// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.parser.TtrpParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * One pair of files per construct of the three kinds, `<construct>.ttrp` and `<construct>.ttrp.yaml`: each written by
 * hand, and each the same tree with the same findings.
 */
class PieceTwinSpec :
    StringSpec({
        val dir = Path.of("src/test/resources/pieces")
        val names =
            Files.list(dir).use { all ->
                all
                    .map { it.fileName.toString() }
                    .filter { it.endsWith(PieceFiles.TTR) }
                    .map { it.removeSuffix(PieceFiles.TTR) }
                    .sorted()
                    .toList()
            }

        fun parse(name: String) = TtrpParser.parseFile(dir.resolve(name))

        fun words(d: TtrpDocument) = TreeShape.of(d)

        "there is a pair for each construct" {
            names.size shouldBe 38
            Files.list(dir).use { it.count() } shouldBe names.size * 2L
        }

        // A window over nothing the language knows, a header YAML cannot tell from the default: refused, so not printed.
        val refused = setOf("recipe-window-wrong")

        names.forEach { name ->
            "$name: both forms are one tree" {
                val ttr = parse(name + PieceFiles.TTR)
                val yaml = parse(name + PieceFiles.YAML)
                val found = yaml.diagnostics.map { it.id to it.message }
                withClue("findings of the YAML: ${yaml.diagnostics.map { "${it.location} ${it.message}" }}") {
                    found.toSet() shouldBe ttr.diagnostics.map { it.id to it.message }.toSet()
                    found.size shouldBe ttr.diagnostics.size
                }
                words(yaml.document) shouldBe words(ttr.document)
                yaml.diagnostics
                    .filter {
                        it.location.file !=
                            dir
                                .resolve(
                                    name + PieceFiles.YAML,
                                ).toString()
                    }.shouldBeEmpty()
            }

            if (name !in refused) {
                "$name: each form prints both" {
                    val ttr = parse(name + PieceFiles.TTR).document
                    val yaml = parse(name + PieceFiles.YAML).document
                    PiecePrinter.ttr(yaml) shouldBe PiecePrinter.ttr(ttr)
                    PiecePrinter.yaml(yaml) shouldBe PiecePrinter.yaml(ttr)
                }
            }
        }
    })
