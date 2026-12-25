// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.parser.loader.TtrLoader
import java.nio.file.Files
import java.nio.file.Path

/** Of two definitions of one name in one text the model has one. The report says so, for every kind of definition. */
class TwiceInOneTextSpec :
    StringSpec({
        fun report(files: Map<String, String>): LoadReport {
            val root = Files.createTempDirectory("twice")
            try {
                files.forEach { (name, text) -> Files.writeString(root.resolve(name), text) }
                val source = FileBasedSource("test", 100, LocalFsStorage("test", root))
                return MetadataLoader(source).load(LoadOptions(strict = true)).report!!
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        fun twice(files: Map<String, String>) =
            report(files).issues.filter { it.code == "duplicate-qname" && "in this text" in it.message }

        val table = "def table item { columns: [def column id { type: int }] }"

        "two of one name are a warning that names both places and what is to come" {
            val issue = twice(mapOf("db.ttrm" to "model db schema dbo\n$table\n\n$table")).single()
            issue.severity shouldBe LoadIssue.Severity.WARNING
            issue.line shouldBe 4
            issue.column shouldBe 1
            issue.message shouldContain "`item` is defined 2 times in this text, in the lines 2 and 4"
            issue.message shouldContain "will be an error"
        }

        "the text still loads" {
            report(mapOf("db.ttrm" to "model db schema dbo\n$table\n$table")).ok shouldBe true
        }

        "three of one name are one warning" {
            twice(mapOf("db.ttrm" to "model db schema dbo\n$table\n$table\n$table")).single().message shouldContain
                "3 times in this text, in the lines 2, 3 and 4"
        }

        "one name in two texts stays the error it was, and is not said again" {
            val text = "model db schema dbo\n$table"
            val files = mapOf("a.ttrm" to text, "b.ttrm" to text)
            twice(files).shouldBeEmpty()
            report(files)
                .issues
                .filter { it.code == "duplicate-qname" }
                .map { it.severity }
                .toSet() shouldBe
                setOf(LoadIssue.Severity.ERROR)
        }

        "a schema is an error already, and gets no warning beside it" {
            val schema = "def schema remark { columns: [def column note { type: text }] }"
            val text = "package shop\nmodel automation\n$schema\n$schema"
            val issues = report(mapOf("a.ttrm" to text)).issues
            withClue("$issues") {
                issues.filter { it.code == "duplicate-qname" }.map { it.severity } shouldBe
                    listOf(LoadIssue.Severity.ERROR)
            }
        }

        "two kinds of one name are two definitions" {
            val item = "def entity item { attributes: [def attribute id { type: int }] }"
            twice(mapOf("er.ttrm" to "model er\n$item\ndef relation item { from: er.entity.item, to: er.entity.item }"))
                .shouldBeEmpty()
        }

        "every kind of definition that the parser's texts have" {
            val texts =
                generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                    .map { it.resolve("tests/conformance/fixtures") }
                    .first { Files.isDirectory(it) }
            val kinds = sortedSetOf<String>()
            val missed = mutableListOf<String>()
            val files =
                Files.walk(texts).use { all -> all.filter { "$it".endsWith(".ttrm") }.sorted().toList() }
            for (file in files) {
                val text = Files.readString(file)
                val parsed = TtrLoader.parseString(text, "$file")
                if (parsed.errors.isNotEmpty() || twice(mapOf("a.ttrm" to text)).isNotEmpty()) continue
                for (d in parsed.definitions) {
                    val kind = d.javaClass.simpleName
                    if (kind in kinds) continue
                    kinds += kind
                    val again = text + "\n" + text.substring(d.source.offsetStart, d.source.offsetEnd) + "\n"
                    val said = report(mapOf("a.ttrm" to again)).issues.filter { it.code == "duplicate-qname" }
                    val isWarned = said.any { "`${d.name}` is defined 2 times" in it.message }
                    val isError = said.any { it.severity == LoadIssue.Severity.ERROR }
                    // A schema is an error already; one of the two is said, and not both.
                    if (isWarned == isError) {
                        missed += "$kind in $file"
                    }
                }
            }
            withClue("$kinds") {
                missed.shouldBeEmpty()
                (kinds.size > 25) shouldBe true
            }
        }
    })
