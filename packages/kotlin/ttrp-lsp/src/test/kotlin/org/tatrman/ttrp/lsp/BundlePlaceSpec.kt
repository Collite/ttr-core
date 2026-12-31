// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.tatrman.ttrp.lsp.docs.DocumentStore
import org.tatrman.ttrp.lsp.methods.TtrpMethods
import org.tatrman.ttrp.lsp.project.FilesystemProjectResolver
import org.tatrman.ttrp.lsp.protocol.RunParams
import org.tatrman.ttrp.lsp.protocol.TranspileParams
import org.tatrman.ttrp.lsp.test.TtrpLspHarness
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The bundle that the language server builds beside a document comes to its place as the one of `ttrp build` does. */
class BundlePlaceSpec :
    StringSpec({
        fun project(action: (source: Path) -> Unit) {
            val dir = Files.createTempDirectory("bundle-place")
            try {
                generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                    .map { it.resolve("packages/kotlin/ttrp-frontend/src/test/resources/display") }
                    .first(Files::exists)
                    .toFile()
                    .copyRecursively(dir.toFile())
                val source = dir.resolve("programs/notify_local.ttrp")
                action(source)
                val beside = Files.list(source.parent).use { all -> all.map { "${it.fileName}" }.toList() }
                beside.none { it.startsWith(".ttrp-build") } shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        fun transpiled(action: (place: Path, transpile: () -> Path) -> Unit) =
            project { source ->
                TtrpLspHarness(FilesystemProjectResolver()).use { h ->
                    h.initialize()
                    val uri = "${source.toUri()}"
                    h.open(uri, Files.readString(source))
                    action(source.resolveSibling("notify_local.bundle")) {
                        Path.of(
                            h.remote
                                .transpile(TranspileParams(uri, 1))
                                .get()
                                .bundlePath,
                        )
                    }
                }
            }

        "the answer names the place, and the bundle is there with its record beside it" {
            transpiled { place, transpile ->
                transpile() shouldBe place
                Files.exists(place.resolve("run.sh")) shouldBe true
                Files.exists(place.resolveSibling("notify_local.compile-record.json")) shouldBe true
            }
        }

        "a link at the place is refused in words, and what it names stays" {
            transpiled { place, transpile ->
                val theirs = Files.createDirectory(place.resolveSibling("theirs"))
                Files.writeString(theirs.resolve("manifest.json"), "theirs")
                Files.createSymbolicLink(place, theirs)
                val e = shouldThrow<ExecutionException> { transpile() }
                (e.cause as ResponseErrorException).responseError.message shouldContain "a link and no bundle"
                Files.list(theirs).use { all -> all.map { "${it.fileName}" }.toList() } shouldBe listOf("manifest.json")
                Files.readString(theirs.resolve("manifest.json")) shouldBe "theirs"
            }
        }

        "while a run is at work in a bundle, neither a build nor a second run takes the directory away" {
            project { source ->
                val uri = "${source.toUri()}"
                val docs = DocumentStore().apply { open(uri, Files.readString(source), 1, "ttrp") }
                val started = LinkedBlockingQueue<Process>()
                // In the place of the script a program that ends when its input does.
                val methods =
                    TtrpMethods(docs, FilesystemProjectResolver()) { bundle, _ ->
                        ProcessBuilder("cat").directory(bundle.toFile()).start().also(started::add)
                    }
                val place = source.resolveSibling("notify_local.bundle")
                val run = methods.run(RunParams(uri, 1))
                val program = checkNotNull(started.poll(60, TimeUnit.SECONDS)) { "the run has not begun" }
                try {
                    Files.writeString(place.resolve("result.csv"), "of the run")
                    val transpile = { methods.transpile(TranspileParams(uri, 1)) }
                    val runAgain = { methods.run(RunParams(uri, 1)) }
                    for (again in listOf(transpile, runAgain)) {
                        val e = shouldThrow<ExecutionException> { again().get(60, TimeUnit.SECONDS) }
                        val said = (e.cause as ResponseErrorException).responseError.message
                        said shouldContain "a run is at work in $place"
                    }
                    started.size shouldBe 0
                } finally {
                    program.outputStream.close()
                }
                run.get(60, TimeUnit.SECONDS).exitCode shouldBe 0
                val after = methods.transpile(TranspileParams(uri, 1)).get(60, TimeUnit.SECONDS)
                after.bundlePath shouldBe "$place"
                Files.readString(place.resolve("result.csv")) shouldBe "of the run"
            }
        }
    })
