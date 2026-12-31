// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.lsp.project.FilesystemProjectResolver
import org.tatrman.ttrp.lsp.protocol.TranspileParams
import org.tatrman.ttrp.lsp.test.TtrpLspHarness
import java.nio.file.Files
import java.nio.file.Path

/** The bundle that the language server builds beside a document comes to its place as the one of `ttrp build` does. */
class BundlePlaceSpec :
    StringSpec({
        fun transpiled(action: (place: Path, transpile: () -> Path) -> Unit) {
            val dir = Files.createTempDirectory("bundle-place")
            try {
                generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                    .map { it.resolve("packages/kotlin/ttrp-frontend/src/test/resources/display") }
                    .first(Files::exists)
                    .toFile()
                    .copyRecursively(dir.toFile())
                val source = dir.resolve("programs/notify_local.ttrp")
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
                val beside = Files.list(source.parent).use { all -> all.map { "${it.fileName}" }.toList() }
                beside.none { it.startsWith(".ttrp-build") } shouldBe true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        "the answer names the place, and the bundle is there with its record beside it" {
            transpiled { place, transpile ->
                transpile() shouldBe place
                Files.exists(place.resolve("run.sh")) shouldBe true
                Files.exists(place.resolveSibling("notify_local.compile-record.json")) shouldBe true
            }
        }

        "a link at the place is refused, and what it names stays" {
            transpiled { place, transpile ->
                val theirs = Files.createDirectory(place.resolveSibling("theirs"))
                Files.writeString(theirs.resolve("manifest.json"), "theirs")
                Files.createSymbolicLink(place, theirs)
                runCatching { transpile() }.isFailure shouldBe true
                Files.list(theirs).use { all -> all.map { "${it.fileName}" }.toList() } shouldBe listOf("manifest.json")
                Files.readString(theirs.resolve("manifest.json")) shouldBe "theirs"
            }
        }
    })
