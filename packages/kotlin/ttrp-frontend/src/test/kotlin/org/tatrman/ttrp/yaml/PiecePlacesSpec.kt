// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.parser.TtrpParser
import java.nio.file.Files
import java.nio.file.Path

/** A place in the tree of a YAML piece is the place in the YAML, whatever quotes, folds and escapes are around it. */
class PiecePlacesSpec :
    StringSpec({
        fun slice(
            points: IntArray,
            at: SourceLocation,
        ) = String(points, at.offsetStart, at.offsetEnd - at.offsetStart)

        fun lineAndColumn(
            points: IntArray,
            offset: Int,
        ): Pair<Int, Int> {
            val before = points.take(offset)
            return before.count { it == '\n'.code } + 1 to offset - (before.lastIndexOf('\n'.code) + 1)
        }

        /** Every name, reference and column of [node] with its place. */
        fun words(
            node: Any?,
            out: MutableList<Pair<String, SourceLocation>>,
        ) {
            when (node) {
                null, is String, is Number, is Boolean, is Enum<*>, is SourceLocation -> Unit
                is Iterable<*> -> node.forEach { words(it, out) }
                is Pair<*, *> -> node.toList().forEach { words(it, out) }
                // What a tagged text is lowered to has names of the compiler's own.
                is FragmentBody -> Unit
                else -> {
                    if (node is Name) out += node.text to node.location
                    if (node is DottedRef) out += node.parts.joinToString(".") to node.location
                    if (node is ColumnRef) {
                        out +=
                            listOfNotNull(node.port, node.column).joinToString(".") to node.location
                    }
                    for (f in node.javaClass.declaredFields) {
                        if (java.lang.reflect.Modifier
                                .isStatic(f.modifiers)
                        ) {
                            continue
                        }
                        f.isAccessible = true
                        words(f.get(node), out)
                    }
                }
            }
        }

        "every name of every pair stands where the tree says" {
            var seen = 0
            val files = Files.list(Path.of("src/test/resources/pieces")).use { all -> all.toList() }
            files.filter { it.toString().endsWith(PieceFiles.YAML) }.forEach { file ->
                val points = Files.readString(file).codePoints().toArray()
                val found = mutableListOf<Pair<String, SourceLocation>>()
                words(TtrpParser.parseFile(file).document.statements, found)
                seen += found.size
                found
                    .filter { (word, at) ->
                        slice(points, at) != word || lineAndColumn(points, at.offsetStart) != (at.line to at.column)
                    }.map { (word, at) -> "$word is not at $at, where `${slice(points, at)}` stands" }
                    .shouldBeEmpty()
            }
            seen shouldBeGreaterThan 150
        }

        val astral = String(Character.toChars(0x1F600))

        /** The place of `==`, which TTR refuses, in a condition written as [value]. */
        fun wrongAt(value: String): Pair<String, Int> {
            val yaml = "# $astral\nrules r:\n  if:\n    - if: $value\n      then: go\n  else: {then: stop}\n"
            val points = yaml.codePoints().toArray()
            val at =
                TtrpParser
                    .parseString(yaml, "piece.ttrp.yaml")
                    .diagnostics
                    .single()
                    .location
            lineAndColumn(points, at.offsetStart) shouldBe (at.line to at.column)
            return slice(points, at) to at.line
        }

        "a finding names its place in every style of writing a text" {
            listOf(
                "aa == 1" to 4,
                "'aa == 1'" to 4,
                "\"aa == 1\"" to 4,
                // quotes and escapes before the place are longer in the file than in the text
                "'aa = ''x'' and bb == 1'" to 4,
                "\"aa = 'x\\u0061\\x61\\U00000061\\t' and bb == 1\"" to 4,
                "\"aa = '\\\\' and bb == 1\"" to 4,
                "\"aa = '$astral' and bb == 1\"" to 4,
                // folded over lines
                "aa = 1 and\n        bb == 1" to 5,
                "'aa = 1 and\n\n        bb == 1'" to 6,
                "\"aa = 1 and \\\n        bb == 1\"" to 5,
                "|\n        aa = 1\n          and bb == 1" to 6,
                "|2-\n          aa = 1 and\n        bb == 1" to 6,
                ">\n        aa = 1\n        and bb == 1" to 6,
                "| # a comment == here\n        aa == 1" to 5,
            ).forEach { (value, line) -> withClue(value) { wrongAt(value) shouldBe ("==" to line) } }
        }

        "a finding inside a tagged text names its place, on every line of it" {
            for (header in listOf("|", "|-", "|2")) {
                val yaml =
                    "recipe:\n  candidates c:\n    ports: [out rows]\n    target: erp\n    sql: $header\n" +
                        "      SELECT a\n      FROM   er.entity.customer\n        FOR UPDATE\n" +
                        "  decision d: {ports: [in c], switch: c, routes: [{route: go, when: true}]}\n"
                val finding = TtrpParser.parseString(yaml, "piece.ttrp.yaml").diagnostics.first()
                withClue("$header $finding") {
                    finding.location.line to finding.location.column shouldBe (8 to 12)
                    slice(yaml.codePoints().toArray(), finding.location) shouldBe "UPDATE"
                }
            }
        }

        "a finding of YAML itself names its place" {
            val finding = TtrpParser.parseString("rules r:\n  if: 'open\n", "piece.ttrp.yaml").diagnostics.single()
            finding.location.line shouldBe 3
        }
    })
