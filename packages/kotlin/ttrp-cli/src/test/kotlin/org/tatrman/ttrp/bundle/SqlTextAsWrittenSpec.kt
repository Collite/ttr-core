// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * A database is asked for the text as it is written, also with backslashes and double quotes in it. The scripts are
 * read by Python and not run, so no database is needed. Without `python3` a case prints a SKIP line and passes.
 */
class SqlTextAsWrittenSpec :
    FunSpec({
        val values =
            listOf(
                "a\\nb",
                "\\a\\b\\f\\r\\t\\v\\x27\\x41\\101\\u0041",
                "C:\\new\\Users",
                "two\\\\of them",
                "at the end\\",
                "x\"\"\"y",
                "x\"\"\"\"\"\"y",
                "\"\"\"\\\"\"\"\"\\x41\"\"\"\"\"",
                "{7*6} \uD83D\uDE00",
            )

        val sql = "select account_id, region\nfrom erp.accounts where region = "

        /** Where a text has a backslash, the script first says that the database reads it as a plain sign. */
        fun plain(value: String) = listOf("SET standard_conforming_strings = on").filter { "\\" in value }

        fun text(
            value: String,
            next: String,
        ) = """
            container own target erp_pg ${Q}sql
            BODY
            $Q

            container next(in accounts, out found) target $next {
                found = filter(accounts, region = "north")
            }

            own -> next.accounts
            next.found -> display(shown)
            """.trimIndent().replace("BODY", "$sql'$value'")

        for (value in values) {
            test("a condition of a flow form: $value") {
                val program =
                    """
                    container own(out found) target erp_pg {
                        raw   = load(files.sales_2026, schema: sales_csv)
                        found = filter(raw, region = '$value')
                    }

                    own.found -> display(shown)
                    """.trimIndent()
                asked(program)?.let {
                    it shouldBe
                        plain(value) + "SELECT *\nFROM \"sales_2026\"\nWHERE \"region\" = '$value'"
                }
            }
        }

        // Three double quotes end an SQL text in its file.
        for (value in values.filterNot { Q in it }) {
            test("an SQL text before a flow form: $value") {
                val asked = asked(text(value, "erp_pg"))
                asked?.dropLast(1)?.let { it shouldBe plain(value) + "CREATE TEMP TABLE \"accounts\" AS\n$sql'$value'" }
            }

            test("an SQL text before Polars: $value") {
                asked(text(value, "polars"))?.let { it shouldBe plain(value) + "$sql'$value'" }
            }
        }

        for (value in values.filterNot { Q in it }) {
            test("an SQL text alone, in a file for psql: $value") {
                val program =
                    """
                    container own target erp_pg ${Q}sql
                    BODY
                    $Q

                    own -> display(shown)
                    """.trimIndent().replace("BODY", "$sql'$value'")
                val file = HandOverPrograms.build(program).dir.resolve("islands/own.sql")
                Files.readString(file) shouldBe (plain(value).map { "$it;\n" } + "$sql'$value'").joinToString("")
            }
        }

        for (path in listOf("data/sales", "sales 2026", "2026-sales", "sales \uD83D\uDE00")) {
            test("a quoted path in a load: $path") {
                val program =
                    """
                    container own(out found) target erp_pg {
                        raw   = load("$path", schema: sales_csv)
                        found = filter(raw, region = "north")
                    }

                    own.found -> display(shown)
                    """.trimIndent()
                asked(program)?.let { it shouldBe listOf("SELECT *\nFROM \"$path\"\nWHERE \"region\" = 'north'") }
            }
        }

        test("an SQL text with the line ends of Windows") {
            fun windows(next: String) = asked(text("a", next).replace("\n", "\r\n"))?.first()
            val written = "$sql'a'".replace("\n", "\r\n")
            windows("erp_pg") shouldBe "CREATE TEMP TABLE \"accounts\" AS\n$written"
            windows("polars") shouldBe written
        }

        // The driver puts the text into brackets of its own, `COPY ( … )`, and a comment would take the closing one.
        test("an SQL text before Polars that ends in a comment: a line break comes after it") {
            val dir = HandOverPrograms.build(text("a", "polars").replace("$sql'a'", "$sql'a' -- north")).dir
            val script = Files.list(dir.resolve("transfers")).use { files -> files.toList().single() }
            Files.readString(script) shouldContain "where region = 'a' -- north\n$Q)"
        }

        // A file begins with this sign where some editors saved it. PostgreSQL takes it for a letter of the first word.
        for (value in listOf("a", "a\\b")) {
            test("U+FEFF at the beginning and at the end of an SQL text is taken away: $value") {
                fun signed(program: String) = program.replace("$sql'$value'", "\uFEFF$sql'$value'\uFEFF ")
                asked(signed(text(value, "erp_pg")))?.dropLast(1)?.let {
                    it shouldBe plain(value) + "CREATE TEMP TABLE \"accounts\" AS\n$sql'$value'"
                }
                asked(signed(text(value, "polars")))?.let { it shouldBe plain(value) + "$sql'$value'" }
                val alone = "container own target erp_pg ${Q}sql\n$sql'$value'\n$Q\n\nown -> display(shown)"
                val file = HandOverPrograms.build(signed(alone)).dir.resolve("islands/own.sql")
                Files.readString(file) shouldBe (plain(value).map { "$it;\n" } + "$sql'$value'").joinToString("")
            }
        }

        test("an SQL text with carriage returns alone") {
            val written = "$sql'a'".replace("\n", "\r")
            val program = text("a", "erp_pg").replace("$sql'a'", written)
            asked(program)?.first() shouldBe "CREATE TEMP TABLE \"accounts\" AS\n$written"
        }
    }) {
    private companion object {
        const val Q = "\"\"\""

        /** Prints each text that a script gives to its database, as Python reads it. */
        val READER =
            """
            import ast, json, pathlib, sys
            asked = []
            for f in sorted(p for d in ("islands", "transfers") for p in (pathlib.Path(sys.argv[1]) / d).glob("*.py")):
                for call in ast.walk(ast.parse(f.read_bytes())):
                    if isinstance(call, ast.Call) and getattr(call.func, "attr", "") in ("execute", "read_database_uri"):
                        asked.append(ast.literal_eval(call.args[0]).strip())
            print(json.dumps(asked))
            """.trimIndent()

        /** The texts that the scripts of [program] ask their database for; null without `python3`. */
        fun asked(program: String): List<String>? {
            val dir: Path = HandOverPrograms.build(program).dir
            val reader = Files.writeString(Files.createTempFile("ttrp-asked", ".py"), READER)
            val process =
                runCatching { ProcessBuilder("python3", reader.toString(), "$dir").redirectErrorStream(true).start() }
                    .getOrElse {
                        System.err.println("SKIP: python3 not on PATH, the texts for the database were not compared.")
                        return null
                    }
            val told = process.inputStream.readBytes().decodeToString()
            withClue(told) { process.waitFor() shouldBe 0 }
            return Json.parseToJsonElement(told).jsonArray.map { it.jsonPrimitive.content }
        }
    }
}
