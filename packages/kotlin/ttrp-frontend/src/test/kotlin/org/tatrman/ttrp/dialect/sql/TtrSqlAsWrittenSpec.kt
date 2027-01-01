// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.parser.TtrpParser

/**
 * A database gets a program's SQL text as it is written, so a text that it would cut into other words than the check
 * does is refused at its place. A recipe's text is written anew from its graph.
 */
class TtrSqlAsWrittenSpec :
    StringSpec({
        val q = "\"\"\""

        fun program(sql: String) = "container c(in sales, out rows) target erp ${q}sql\n$sql\n$q\n"

        fun recipe(sql: String) =
            """
            recipe {
                key: order.order_number
                candidates orders(out rows) target erp ${q}sql
            SQL
            $q
                decision d(in orders) { orders -> switch { yes: true } }
            }
            """.trimIndent().replace("SQL\n", "$sql\n")

        /** Each diagnostic of [source] as its id and the text at its place. */
        fun refused(source: String): List<Pair<String, String>> =
            TtrpParser.parseString(source, "q.ttrp").diagnostics.map {
                it.id.id to source.substring(it.location.offsetStart, it.location.offsetEnd)
            }

        val comments =
            listOf(
                "SELECT a /* one /* two */ FROM sales",
                "SELECT a /* one\n  /* two */ FROM sales",
                "SELECT a /*/*/ FROM sales",
            )
        for (sql in comments) {
            "a comment inside a comment, refused where it begins: ${sql.replace('\n', ' ')}" {
                val source = program(sql)
                val inner = source.indexOf("/*", source.indexOf("/*") + 2)
                val finding = TtrpParser.parseString(source, "q.ttrp").diagnostics.single()
                finding.id.id shouldBe "TTRP-SQL-025"
                finding.location.offsetStart shouldBe inner
                finding.location.line shouldBe source.take(inner).count { it == '\n' } + 1
                finding.location.column shouldBe inner - source.lastIndexOf('\n', inner) - 1
            }
        }

        val spaces =
            listOf(
                "SELECT a FROM sales s\u00A0WHERE a = 1" to "WHERE",
                "SELECT a FROM sales s \u00A0 WHERE a = 1" to "WHERE",
                "SELECT a,\uFEFFb FROM sales" to "b",
                "SELECT 'ž' AS a FROM sales s\u00A0WHERE a = 1" to "WHERE",
            )
        for ((sql, next) in spaces) {
            "a no-break space before $next: ${sql.replace('\u00A0', '~').replace('\uFEFF', '~')}" {
                refused(program(sql)) shouldContainExactly listOf("TTRP-SQL-026" to next)
            }
        }

        for (number in listOf("1e5", "1_000", "0x1F", "2.5e3")) {
            for ((kind, source) in listOf(
                "program" to program("SELECT $number FROM sales"),
                "recipe" to recipe("SELECT order_number, $number FROM sales"),
            )) {
                "a number with letters behind it, in a $kind: $number" {
                    refused(source) shouldContainExactly listOf("TTRP-SQL-027" to number)
                }
            }
        }

        val zeros =
            listOf(
                "SELECT 'a\u0000b' AS a FROM sales",
                "SELECT a -- c\u0000\nFROM sales",
                "SELECT a AS \"b\u0000\" FROM sales",
            )
        for ((i, sql) in zeros.withIndex()) {
            "a zero character, ${listOf("in a literal", "in a comment", "in a name")[i]}" {
                refused(program(sql)) shouldContainExactly listOf("TTRP-SQL-015" to "\u0000")
            }
        }

        val harmless =
            listOf(
                "SELECT a /* one */ /* two */ FROM sales -- /* three",
                "SELECT a /* one * / -- 'two' */ FROM sales",
                "SELECT '/* /* */' AS a FROM sales",
                "SELECT 'a\u00A0b' AS a, \"c\u00A0d\" /* e\u00A0f */ FROM sales",
                "SELECT 1 e5, 2 AS _000, a1, 1.5*b FROM sales WHERE a IN (1,2)AND b=1",
                "\uFEFFSELECT a FROM sales",
            )
        for (sql in harmless) {
            "goes on: ${sql.replace('\u00A0', '~').replace('\uFEFF', '~')}" {
                refused(program(sql)).shouldBeEmpty()
            }
        }

        // A place counts an emoji as one sign, at its end too.
        val smile = "\uD83D\uDE00"
        for ((where, source, signs) in listOf(
            Triple("in the word itself", program("SELECT '$smile' AS a,\u00A0\"b$smile\" FROM sales"), "\"b$smile\""),
            Triple(
                "in the last word of an expression",
                recipe("SELECT order_number FROM sales GROUP BY order_number, a = '$smile'"),
                "a = '$smile'",
            ),
        )) {
            "a place counts signs, with an emoji $where" {
                val at =
                    TtrpParser
                        .parseString(source, "q.ttrp")
                        .diagnostics
                        .first()
                        .location
                val before = source.substringBefore(signs)
                val points = { text: String -> text.codePointCount(0, text.length) }
                at.offsetStart shouldBe points(before)
                at.offsetEnd shouldBe points(before + signs)
                at.column shouldBe points(before.substringAfterLast('\n'))
                at.endColumn shouldBe at.column + points(signs)
            }
        }

        "a recipe's text is written anew, so its comments and spaces go on" {
            refused(recipe("SELECT order_number /* one /* two */ FROM sales\u00A0s")).shouldBeEmpty()
        }
    })
