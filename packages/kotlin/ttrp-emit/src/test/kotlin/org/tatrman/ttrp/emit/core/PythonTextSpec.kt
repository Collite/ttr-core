// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.core

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files

/** Python reads back each text as it was given. Without `python3` a case prints a SKIP line and passes. */
class PythonTextSpec :
    FunSpec({
        val q = "\"\"\""
        val texts =
            listOf(
                "",
                "a\\nb \\x27 \\' \\\\ \\",
                "one\" two\"\" three$q four$q\" five$q\"\" six$q$q seven$q$q\"",
                "$q\\$q\\\"",
                "a\r\nb\rc\nd\te\u000Cf",
                "a\u0000b\u0000\u00001",
                "{7*6} $(x) %s 'ň' \u2028 \uD83D\uDE00",
            )

        /** What Python makes of [expressions]. */
        fun read(expressions: List<String>): List<String>? {
            val script = Files.createTempFile("ttrp-text", ".py")
            Files.writeString(script, "import json\nprint(json.dumps([${expressions.joinToString(",\n")}]))\n")
            val process =
                runCatching { ProcessBuilder("python3", "$script").redirectErrorStream(true).start() }.getOrElse {
                    System.err.println("SKIP: python3 not on PATH, the texts were not compared.")
                    return null
                }
            val told = process.inputStream.readBytes().decodeToString()
            withClue(told) { process.waitFor() shouldBe 0 }
            return Json.parseToJsonElement(told).jsonArray.map { it.jsonPrimitive.content }
        }

        for (text in texts) {
            test("a text: ${JsonPrimitive(text)}") {
                read(listOf(PythonText.line(text)))?.let { it shouldBe listOf(text) }
                read(listOf(PythonText.sql(text)))?.let { it shouldBe listOf("\n$text\n") }
            }
        }

        test("an SQL text without such signs stands in the script as it is") {
            PythonText.sql("SELECT \"a\", 'b'\nFROM \"c\" ") shouldBe "$q\nSELECT \"a\", 'b'\nFROM \"c\"\n$q"
        }

        test("a part of a variable's name") {
            listOf("sales_2026", "data/sales 1", "zakázka", "a = 1; b").map(PythonText::name) shouldBe
                listOf("sales_2026", "data_sales_1", "zakázka", "a___1__b")
        }
    })
