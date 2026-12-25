// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.parser.TtrpParser

/** What the printer returns is the piece, byte for byte in the texts of other languages, or nothing. */
class PiecePrinterSpec :
    StringSpec({
        fun recipe(sql: String) =
            "recipe {\n    candidates c(out rows) target erp \"\"\"sql\n$sql\"\"\"\n" +
                "    decision d(in c) { c -> switch { go: true } }\n}\n"

        fun body(document: TtrpDocument) =
            document.statements
                .filterIsInstance<RecipeDecl>()
                .single()
                .candidates
                .single()
                .body
                .let { (it as FragmentBody).sourceText }

        "a tagged text keeps every byte, in both forms" {
            listOf(
                "SELECT a FROM b",
                "SELECT a FROM b\n",
                "SELECT a FROM b\n\n\n",
                "\n\nSELECT a FROM b\n",
                "    SELECT a\n  FROM b\n    ",
                "  \n SELECT a FROM b\n",
                "SELECT a   \nFROM b\t\n",
                "\tSELECT a\n\tFROM b\n",
                "SELECT a\r\nFROM b\r\n",
                "SELECT 'a: b' -- # no comment\nFROM b\n",
                "SELECT 'žluť' FROM b\n",
                "SELECT '\\n' FROM b\n",
                "--- \nSELECT a FROM b\n...\n",
            ).forEach { sql ->
                withClue(sql) {
                    val ttr = TtrpParser.parseString(recipe(sql), "r.ttrp").document
                    val yaml = TtrpParser.parseString(PiecePrinter.yaml(ttr), "r.ttrp.yaml").document
                    body(yaml) shouldBe body(ttr)
                    body(TtrpParser.parseString(PiecePrinter.ttr(yaml), "r.ttrp").document) shouldBe body(ttr)
                }
            }
        }

        "a file with several pieces has no YAML, and prints as TTR" {
            val document =
                TtrpParser
                    .parseString(
                        "rules a() { if true then x else y }\nworkflow w { fail \"no\" }\n",
                        "f.ttrp",
                    ).document
            shouldThrow<NotPrintable> { PiecePrinter.yaml(document) }.message shouldBe
                "the file holds 2 pieces, and a YAML file holds one"
            TreeShape.of(TtrpParser.parseString(PiecePrinter.ttr(document), "f.ttrp").document) shouldBe
                TreeShape.of(document)
        }

        "a tree that its text would not give back is not printed" {
            val document = TtrpParser.parseString("workflow w { fail \"no\" }\n", "w.ttrp").document
            val workflow = document.statements.single() as WorkflowDecl
            val changed = document.copy(statements = listOf(workflow.copy(name = "two words")))
            shouldThrow<NotPrintable> { PiecePrinter.ttr(changed) }
            shouldThrow<NotPrintable> { PiecePrinter.yaml(changed) }
        }
    })
