// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.lsp.project.ProjectContext
import org.tatrman.ttrp.lsp.project.ProjectResolver
import org.tatrman.ttrp.lsp.protocol.ValidateDiagnostic
import org.tatrman.ttrp.lsp.protocol.ValidateParams
import org.tatrman.ttrp.lsp.test.TtrpLspHarness
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** Workflows in the editor: the open text is checked with the project's other documents, wherever its file lies. */
class WorkflowValidateSpec :
    StringSpec({
        val hero: Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .map { it.resolve("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero") }
                .first(Files::isDirectory)

        /** The project with its workflows and its rule sets in folders that have a space in their names. */
        fun <T> inProject(block: (Path) -> T): T {
            val dir = Files.createTempDirectory("workflow-validate")
            try {
                hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
                Files.writeString(dir.resolve("modeler.toml"), "")
                for (folder in listOf("workflows", "rules")) {
                    Files.move(dir.resolve("hartland/$folder"), dir.resolve("hartland/my $folder"))
                }
                return block(dir)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        fun project(dir: Path) =
            ProjectContext(
                manifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                modelsRoot = dir,
                manifestDiagnostics = emptyList(),
            )

        /** What the editor shows once the document is open, which is another way in than `ttrp/validate`. */
        fun opened(
            dir: Path,
            file: String,
        ): List<String> {
            val path = dir.resolve(file)
            return TtrpLspHarness(ProjectResolver { project(dir) }).use { h ->
                h.initialize()
                val uri = path.toUri().toString()
                h.open(uri, Files.readString(path))
                h.awaitDiagnostics(uri, 20_000).map { "${it.code.left} ${it.message}" }
            }
        }

        fun validate(
            dir: Path,
            file: String,
            change: (String) -> String = { it },
        ): List<ValidateDiagnostic> {
            val path = dir.resolve(file)
            return TtrpLspHarness(ProjectResolver { project(dir) }).use { h ->
                h.initialize()
                h.remote
                    .validate(ValidateParams(source = change(Files.readString(path)), uri = path.toUri().toString()))
                    .get()
                    .diagnostics
            }
        }

        "a workflow, and a rule set, in a folder with a space is the open document and no second one" {
            inProject { dir ->
                for (file in listOf(
                    "my workflows/release_blocked_order.ttrp",
                    "my workflows/release_order.ttrp",
                    "my rules/overdue_invoice.ttrp",
                )) {
                    withClue(file) {
                        validate(dir, "hartland/$file").map { it.message }.shouldBeEmpty()
                        opened(dir, "hartland/$file").shouldBeEmpty()
                    }
                }
            }
        }

        "a rule set opened from a folder with a space is checked with the rule sets of its project" {
            inProject { dir ->
                val file = "hartland/my rules/overdue_invoice.ttrp"
                Files.writeString(
                    dir.resolve("hartland/my rules/again.ttrp"),
                    "rules overdue_invoice(n: int) { if n > 0 then keep else release }",
                )
                opened(dir, file).single() shouldContain "again.ttrp"
            }
        }

        "the open text is what is checked, not the file" {
            inProject { dir ->
                val found =
                    validate(dir, "hartland/my workflows/release_order.ttrp") {
                        it.replace("do release_blocked_order(", "do release_nothing(")
                    }
                val d = found.single()
                d.code shouldBe "TTRP-WF-007"
                d.message shouldContain "no workflow of this project is named `release_nothing`"
            }
        }

        "a deployment of a workflow that nobody writes is said in the editor too" {
            inProject { dir ->
                val world = dir.resolve("hartland/worlds/hero.ttrm")
                Files.delete(dir.resolve("hartland/worlds/hero.yaml"))
                val before = "        workflow: release_blocked_order,\n"
                Files.writeString(world, Files.readString(world).replace(before, "        workflow: release_blocks,\n"))
                validate(dir, "hartland/my workflows/format_release.ttrp").single().code shouldBe "TTRP-WF-027"
            }
        }
    })
