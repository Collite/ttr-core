// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.project

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttrp.resolve.ModelRepo
import java.nio.file.Files
import java.nio.file.Path

/** What a project says of a name that one model text has twice: an error of a query, a warning of anything else. */
class TwiceInOneTextSpec :
    StringSpec({
        fun project(
            text: String,
            action: (Path) -> Unit,
        ) {
            val root = Files.createTempDirectory("twice")
            try {
                Files.writeString(root.resolve("modeler.toml"), "[ttrp]\nextra-model-roots = [\".\"]\n")
                Files.createDirectories(root.resolve("models"))
                Files.writeString(root.resolve("models/er.ttrm"), "model er\n$text\n")
                action(root)
            } finally {
                root.toFile().deleteRecursively()
            }
        }
        val query = "def query late { description: \"Late ones.\", sourceText: \"SELECT 1 AS n\" }"
        val entity = "def entity item { attributes: [def attribute id { type: int }] }"

        fun said(root: Path) =
            ProjectModel
                .load(TtrpManifestReader.resolve(root).manifest)
                .report.issues
                .filter { "in this text" in it.message }
                .map { it.code to it.severity }

        "a query is one error, and an entity one warning" {
            for ((text, expected) in listOf(
                "$query\n$query" to ("duplicate-query" to LoadIssue.Severity.ERROR),
                "$entity\n$entity" to ("duplicate-qname" to LoadIssue.Severity.WARNING),
            )) {
                project(text) { said(it).distinct() shouldBe listOf(expected) }
            }
        }

        "in two packages it is the same: a query is one error, and an entity one warning" {
            for ((text, expected) in listOf(
                query to ("duplicate-query" to LoadIssue.Severity.ERROR),
                entity to ("duplicate-qname" to LoadIssue.Severity.WARNING),
            )) {
                project("") { root ->
                    for (name in listOf("east", "west")) {
                        Files.createDirectories(root.resolve("models/$name"))
                        Files.writeString(root.resolve("models/$name/er.ttrm"), "package $name\nmodel er\n$text\n")
                    }
                    ProjectModel
                        .load(TtrpManifestReader.resolve(root).manifest)
                        .report.issues
                        .filter { it.code in listOf("duplicate-query", "duplicate-qname") }
                        .map { it.code to it.severity } shouldBe listOf(expected)
                }
            }
        }

        "a text that two roots read is no name written twice" {
            project(query) { root ->
                ModelRepo.indexOf(root.resolve("models"), listOf(root))!!.sharedQueryNames shouldBe emptyMap()
            }
            project("$query\n$query") { root ->
                val again = ModelRepo.indexOf(root.resolve("models"), listOf(root))!!.sharedQueryNames
                again.getValue("late").size shouldBe 2
            }
        }
    })
