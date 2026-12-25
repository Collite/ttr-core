// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.parser.TtrpParser

/**
 * YAML joins the lines of a text unless it stands after `|`. A comment that ends with its line in the file would then
 * take the rest of the text with it, so such a text is refused.
 */
class PieceFoldSpec :
    StringSpec({
        fun found(yaml: String) =
            TtrpParser.parseString(yaml, "piece.ttrp.yaml").diagnostics.map {
                "${it.location.line}:${it.location.column} ${it.message}"
            }

        fun condition(text: String) = "rules r:\n  if:\n    - if: $text\n      then: go\n  else: {then: stop}\n"

        fun statement(text: String) =
            "recipe:\n  candidates c:\n    ports: [out rows]\n    target: erp\n    statements:\n      - $text\n" +
                "  decision d: {ports: [in c], switch: c, routes: [{route: go, when: true}]}\n"

        fun sql(text: String) =
            "recipe:\n  candidates c:\n    ports: [out rows]\n    target: erp\n    sql: $text\n" +
                "  decision d: {ports: [in c], switch: c, routes: [{route: go, when: true}]}\n"
        val comment = "`//` would make a comment of the lines YAML joins to it; write the text after `|`"
        val tagged = "YAML joins the lines of `sql` here; write it after `|`"

        "a comment before a folded line, in a condition" {
            listOf(
                ">-\n        a = 1 // one\n        and b = 2" to "4:14",
                ">\n        a = 1 // one\n        and b = 2" to "4:14",
                "a = 1 // one\n        and b = 2" to "3:16",
                "'a = 1 // one\n        and b = 2'" to "3:17",
                "\"a = 1 // one\n        and b = 2\"" to "3:17",
                "\"a = 1 // one \\\n        and b = 2\"" to "3:17",
                "a = 1 //\n        and b = 2" to "3:16",
                "a = 1 // one\r\n        and b = 2" to "3:16",
                "a = 1 // one\r        and b = 2" to "3:16",
                "'a = \"//\" // one\n        and b = 2'" to "3:20",
            ).forEach { (text, at) -> withClue(text) { found(condition(text)) shouldBe listOf("$at $comment") } }
        }

        "a comment before a folded line, in a statement" {
            val load = "rows = load(er.entity.customer)"
            listOf(
                ">-\n        $load // all\n        -> filter(x = 1)" to "7:40",
                "$load // all\n        -> filter(x = 1)" to "6:40",
                "'$load // all\n        -> filter(x = 1)'" to "6:41",
                "\"$load // all\n        -> filter(x = 1)\"" to "6:41",
            ).forEach { (text, at) -> withClue(text) { found(statement(text)) shouldBe listOf("$at $comment") } }
        }

        "a comment in a key over two lines" {
            found(
                "rules r:\n  values:\n    ? >-\n      a // one\n      b\n    : 1\n  if: [{if: a, then: b}]\n  else: {then: c}\n",
            ) shouldBe
                listOf("4:8 $comment")
        }

        "a tagged text is written after `|` or on one line" {
            listOf(
                ">\n      SELECT a -- one\n      FROM b",
                ">2-\n      SELECT a\n      FROM b",
                "SELECT a\n      FROM b",
                "'SELECT a\n      FROM b'",
                "\"SELECT a\n      FROM b\"",
                "\"SELECT a \\\n      FROM b\"",
                "SELECT a\r      FROM b",
            ).forEach { text -> withClue(text) { found(sql(text)) shouldBe listOf("5:9 $tagged") } }
            listOf(
                "|\n      SELECT a -- one\n      FROM b",
                "SELECT a FROM b",
                "'SELECT a FROM b'",
                "\"SELECT a\\nFROM b\"",
            ).forEach { text -> withClue(text) { found(sql(text)).shouldBeEmpty() } }
        }

        "a statement with a tagged text in it" {
            val block = "container x(out o) target erp \"\"\"sql\n"
            val folded = ">\n        $block\n          SELECT a -- one\n        FROM b\n        WHERE c \"\"\""
            found(statement(folded)).size shouldBe 1
        }

        "an escaped line break does not make up for a joined line" {
            for (join in listOf("\n    ", "\r\n    ", " \\\n    ")) {
                val text =
                    "\"container pick(out rows) target erp \\\"\\\"\\\"sql\\n SELECT id -- the order${join}WHERE a = 1\\\"\\\"\\\"\""
                found(statement(text)) shouldBe
                    listOf("6:45 YAML joins the lines of this `\"\"\"` text; write it after `|`")
            }
        }

        "texts that lose nothing are read" {
            listOf(
                "|\n        a = 1 // one\n        and b = 2",
                "|-\n        a = 1 // one\n        and b = 2",
                "a = 1\n        and b = 2",
                ">\n        a = 1\n        and b = 2 // last",
                "'a = \"http://x\"\n        and b = 2'",
                "a = 1 /* one\n        two */ and b = 2",
                "\"a = 1 // one\\n        and b = 2\"",
                ">\n        a = 1 // one\n\n        and b = 2",
            ).forEach { text -> withClue(text) { found(condition(text)).shouldBeEmpty() } }
        }

        "half a character is refused, wherever it stands" {
            val half = "half a character, which no file can hold"
            found(condition("\"a = '\\ud800'\"")) shouldBe listOf("3:10 $half")
            found(sql("\"SELECT '\\udc00'\"")) shouldBe listOf("5:9 $half")
            found("workflow w: {steps: [{fail: \"\\ud83d\"}]}\n") shouldBe listOf("1:28 $half")
            found("workflow w: {steps: [{\"let \\ud800\": 1}]}\n") shouldBe listOf("1:22 $half")
            found("workflow w: {steps: [{fail: \"\\ud83d\\ude00\"}]}\n").shouldBeEmpty()
        }

        "every character of a double-quoted text has its place" {
            val pieces =
                listOf(
                    "a",
                    "b",
                    " ",
                    "  ",
                    "\t",
                    "\n",
                    "\n\n",
                    " \n  ",
                    "\\\n",
                    "\\\n\n",
                    "\\\n  ",
                    "\\x63",
                    "\\u0064",
                    "\\n",
                    "\\ ",
                    "\\t",
                    "\\\\",
                    "ž",
                ) +
                    String(Character.toChars(0x1F600)) + "\r\n" + "\\\r\n" + "\\ud83d\\ude00"
            val random = kotlin.random.Random(7)
            repeat(20_000) {
                val yaml = "k: \"" + List(random.nextInt(1, 9)) { pieces.random(random) }.joinToString("") + "\"\n"
                val file = FileText("f", yaml)
                val text =
                    org.tatrman.ttr.yaml.YamlData.read(yaml, "f").value.let {
                        (it as kotlinx.serialization.json.JsonObject).getValue("k")
                    }
                val points = (text as kotlinx.serialization.json.JsonPrimitive).content.codePoints().toArray()
                val places = TextPlaces.of(file, 3, text.content)
                var last = 3
                points.forEachIndexed { i, point ->
                    val at = places.span(i, i + 1).offsetStart
                    val raw = file.points[at]
                    withClue("$yaml character $i at $at") {
                        (raw == point || raw == '\\'.code || FileText.isBlank(point) && FileText.isBlank(raw)) shouldBe
                            true
                        (at > last || FileText.isBlank(point) && at >= last) shouldBe true
                    }
                    last = at
                }
            }
        }
    })
