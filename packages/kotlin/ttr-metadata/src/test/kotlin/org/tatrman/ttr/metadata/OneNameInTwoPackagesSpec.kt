// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files
import java.nio.file.Path

/** The model keeps most names without their package, so of one name in two packages it has one. The report says so. */
class OneNameInTwoPackagesSpec :
    StringSpec({
        val temps = mutableListOf<Path>()
        afterEach {
            temps.forEach { it.toFile().deleteRecursively() }
            temps.clear()
        }

        /** The texts by path, below a directory called `model`. */
        fun root(files: Map<String, String>): Path {
            val root = Files.createDirectory(Files.createTempDirectory("packages").also(temps::add).resolve("model"))
            for ((path, text) in files) {
                Files.createDirectories(root.resolve(path).parent)
                Files.writeString(root.resolve(path), text)
            }
            return root
        }

        fun source(
            id: String,
            root: Path,
            priority: Int = 100,
        ) = FileBasedSource(id, priority, LocalFsStorage(id, root))

        fun load(vararg sources: FileBasedSource) = MetadataLoader(sources.toList()).load(LoadOptions(strict = true))

        fun LoadResult.shared() = report!!.issues.filter { "in this name" in it.message }

        fun LoadResult.errors() = report!!.issues.filter { it.severity == LoadIssue.Severity.ERROR }

        fun shared(files: Map<String, String>) = load(source("one", root(files))).shared()

        /** One text for the packages `east` and `west` each. */
        fun both(text: String) = listOf("east", "west").associate { "$it/a.ttrm" to "package $it\n$text" }

        val columns = "columns: [def column id { type: int }]"
        val entity = "model er\ndef entity item { attributes: [def attribute id { type: int }] }"
        val table = "model db schema dbo\ndef table item { $columns }"
        val view = "model db schema dbo\ndef view item { definitionSql: \"SELECT 1 AS id\", $columns }"
        val query = "def query item { description: \"All.\", sourceText: \"SELECT 1 AS n\" }"
        val kinds =
            mapOf(
                "table" to table,
                "view" to view,
                "procedure" to "model db schema dbo\ndef procedure item { parameters: [{ name: p, type: text }] }",
                "foreign key" to "model db schema dbo\ndef fk item { from: [db.dbo.a.id], to: [db.dbo.b.id] }",
                "query" to "model db schema dbo\n$query",
                "entity" to entity,
                "relation" to "model er\ndef relation item { from: er.entity.a, to: er.entity.b }",
                "role" to "model cnc\ndef role item { description: \"A role.\" }",
                "drill map" to
                    "model db schema dbo\ndef drill_map item { from: db.dbo.a, to: db.dbo.b, args: { id: \"id\" } }",
                "area" to "def area item { packages: [east] }",
            )

        "each kind that the model keeps without a package is a warning at the later one, which names both" {
            for ((kind, text) in kinds) {
                withClue(kind) {
                    val found = shared(both(text)).single()
                    found.severity shouldBe LoadIssue.Severity.WARNING
                    found.code shouldBe "duplicate-qname"
                    found.file!! shouldEndWith "/west/a.ttrm"
                    found.line shouldBe text.lines().size + 1
                    found.column shouldBe 1
                    found.message shouldContain "the package `east` and the package `west` each define the $kind `item`"
                    found.message shouldContain "(model/east/a.ttrm, model/west/a.ttrm)"
                    found.message shouldNotContain "will be an error"
                }
            }
        }

        "it says the truth: the model has one of the two" {
            for ((kind, text) in kinds - "area") {
                val model = load(source("one", root(both(text)))).model!!
                withClue(kind) { model.objectByQname().keys.count { it.name == "item" } shouldBe 1 }
            }
            load(source("one", root(both(kinds.getValue("area"))))).model!!.areas.keys shouldBe setOf("item")
        }

        "a text without a directive is read by the kinds of its definitions, as the model reads it" {
            val bare = "def table item { $columns }\ndef entity item { attributes: [def attribute id { type: int }] }"
            val texts = mapOf("east/a.ttrm" to "package east\n$bare", "west/a.ttrm" to "package west\n$table")
            shared(texts).single().message shouldContain "the table `item`"
            shared(both(bare)).size shouldBe 2
        }

        "a query over entities and one over tables are two names" {
            val texts =
                mapOf(
                    "east/a.ttrm" to "package east\nmodel er\n$query",
                    "west/a.ttrm" to "package west\nmodel db schema dbo\n$query",
                )
            shared(texts).shouldBeEmpty()
        }

        "two kinds of one name, and one name in two schemas, are two objects" {
            shared(mapOf("east/a.ttrm" to "package east\n$table", "west/a.ttrm" to "package west\n$view"))
                .shouldBeEmpty()
            val other = table.replace("schema dbo", "schema archive")
            shared(mapOf("east/a.ttrm" to "package east\n$table", "west/a.ttrm" to "package west\n$other"))
                .shouldBeEmpty()
        }

        "what the model keeps with its package, and a binding, of which it keeps every one, are not named" {
            val texts =
                mapOf(
                    "world" to "model world\ndef world item { def engine pg { type: postgres } }",
                    "row schema" to "def schema item { $columns }",
                    "automation" to "model automation\ndef parameter item { type: int, value: 1 }",
                    "a role of an automation text" to "model automation\ndef role item { description: \"A role.\" }",
                    "binding" to
                        "model binding\ndef er2db_entity item { entity: er.entity.a, target: { table: db.dbo.a } }",
                    "role of an entity" to
                        "model cnc\ndef er2cnc_role item { entity: er.entity.a, role: cnc.cnc.role.fact }",
                )
            for ((what, text) in texts) withClue(what) { shared(both(text)).shouldBeEmpty() }
        }

        "three packages are one warning, and a text without a package counts as one" {
            val texts = both(entity) + ("a.ttrm" to entity)
            val found = shared(texts).single()
            found.message shouldContain
                "a text without a package and the package `east` and the package `west` each define the entity `item`"
        }

        "two texts of one package stay the error they were, and one place is not both" {
            val texts = listOf("a", "b").associate { "west/$it.ttrm" to "package west\n$entity" }
            for (all in listOf(texts, texts + ("east/a.ttrm" to "package east\n$entity"))) {
                val result = load(source("one", root(all)))
                result.shared().shouldBeEmpty()
                result.errors().map { it.code }.distinct() shouldBe listOf("duplicate-qname")
            }
        }

        "no error comes with the second text, so a load that passed still does" {
            fun errors(files: Map<String, String>) = load(source("one", root(files))).errors().map { it.code }.toSet()
            for ((kind, text) in kinds) {
                val texts = both(text)
                withClue(kind) { errors(texts) shouldBe errors(texts - "west/a.ttrm") }
            }
            load(source("one", root(both(entity)))).report!!.ok shouldBe true
        }

        "between two sources of one priority it is said where nothing else says it" {
            for ((kind, text) in kinds) {
                val (east, west) = both(text).entries.map { root(mapOf(it.key to it.value)) }
                val result = load(source("one", east), source("two", west))
                withClue("$kind: ${result.report!!.issues}") {
                    val refused = result.errors().any { "contributed by" in it.message }
                    refused shouldBe (kind in listOf("table", "entity", "role", "drill map"))
                    result.shared().size shouldBe if (refused) 0 else 1
                }
            }
        }

        "a source of a higher priority overrides, and nothing is said" {
            for ((kind, text) in kinds) {
                val (east, west) = both(text).entries.map { root(mapOf(it.key to it.value)) }
                withClue(kind) { load(source("one", east, 100), source("two", west, 50)).shared().shouldBeEmpty() }
            }
        }

        "a text that two roots read is one text" {
            val root = root(mapOf("east/a.ttrm" to view))
            load(source("one", root), source("two", root.resolve("east"))).shared().shouldBeEmpty()
        }

        "a line that moves is no new finding" {
            val texts = both(entity)
            val moved = texts + ("east/a.ttrm" to texts.getValue("east/a.ttrm").replace("def entity", "\n\ndef entity"))
            shared(moved).single().message shouldBe shared(texts).single().message
        }

        "none of our samples has such a name, but for the broken ones" {
            val samples =
                generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                    .map { it.resolve("samples") }
                    .first { Files.isDirectory(it) }
            val roots = Files.list(samples).use { all -> all.filter { Files.isDirectory(it) }.sorted().toList() }
            roots.map { "${it.fileName}" } shouldContain "v1.1-mini"
            for (sample in roots.filterNot { it.endsWith("broken") }) {
                withClue("$sample") { load(source("one", sample)).shared().shouldBeEmpty() }
            }
        }
    })
