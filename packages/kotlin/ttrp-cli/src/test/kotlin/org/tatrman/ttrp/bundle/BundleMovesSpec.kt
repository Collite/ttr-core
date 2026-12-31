// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * What happens to the earlier bundles, and to the files that somebody has put into them, when something else is at work
 * in the same place, or when the way back fails too. Nothing that is nowhere else may be lost.
 */
class BundleMovesSpec :
    StringSpec({
        fun ownFile(
            what: String,
            change: (bundle: Path) -> Unit,
        ) = "$what after the files were copied: the earlier bundle stays with it" {
            withPlaces { out ->
                earlier(out, "a", "mine.csv" to "mine")
                val e =
                    shouldThrow<IOException> {
                        // Just before the earlier one is moved away.
                        build(out, listOf("a"), before = mapOf(1 to { change(out.resolve("a.bundle")) }))
                    }
                e.message shouldContain "has changed while the build was at work"
                val expected = Files.createDirectories(out.resolveSibling("expected"))
                earlier(expected, "a", "mine.csv" to "mine")
                change(expected.resolve("a.bundle"))
                tree(out) shouldBe tree(expected)
            }
        }
        ownFile("a file that somebody changes") { Files.writeString(it.resolve("mine.csv"), "mine, and more") }
        ownFile("a file that somebody adds") { Files.writeString(it.resolve("late.csv"), "late") }

        "a bundle with somebody's file comes to a place that was empty: it stays, and no other place is changed" {
            withPlaces { out ->
                val e =
                    shouldThrow<IOException> {
                        build(
                            out,
                            listOf("a", "b"),
                            before = mapOf(1 to { earlier(out, "b", "mine.csv" to "mine") }),
                        )
                    }
                e.message shouldContain "b.bundle has changed while the build was at work"
                tree(out) shouldBe bundle("b", "earlier", "mine.csv" to "mine")
            }
        }

        "a bundle without a file of anybody comes to a place that was empty: the later build stays" {
            withPlaces { out ->
                build(out, listOf("a", "b"), before = mapOf(1 to { earlier(out, "b") }))
                tree(out) shouldBe bundle("a", "new") + bundle("b", "new")
            }
        }

        "a second build of the place while the first one writes: the first one is the later, and has the file" {
            withPlaces { out ->
                earlier(out, "a", "mine.csv" to "mine")
                BundlePlaces.build(out) { work ->
                    build(out, listOf("a"), text = "second")
                    listOf(make(work, "a", "first"))
                }
                tree(out) shouldBe bundle("a", "first", "mine.csv" to "mine")
            }
        }

        "somebody puts a bundle there between the two moves: it stays, and the earlier one is kept and named" {
            withPlaces { out ->
                earlier(out, "a", "mine.csv" to "mine")
                val e =
                    shouldThrow<IOException> {
                        build(out, listOf("a"), before = mapOf(2 to { earlier(out, "a", text = "theirs") }))
                    }
                val kept = aside(out).single().resolve("replaced/0")
                e.message shouldContain "$kept"
                Files.readString(kept.resolve("mine.csv")) shouldBe "mine"
                tree(out).filterKeys { it.startsWith("a.") } shouldBe bundle("a", "theirs")
            }
        }

        "one bundle cannot go back: the others do, and what somebody else has put there stays" {
            withPlaces { out ->
                earlier(out, "a", "mine.csv" to "mine a")
                earlier(out, "b", "mine.csv" to "mine b")
                val e =
                    shouldThrow<IOException> {
                        build(
                            out,
                            listOf("a", "b"),
                            before =
                                mapOf(
                                    // The new `a` is in its place by then, and `b` is on its way.
                                    4 to {
                                        Files.move(out.resolve("a.bundle"), out.resolveSibling("elsewhere"))
                                        earlier(out, "a", text = "theirs")
                                        throw IOException("the disk is full")
                                    },
                                ),
                        )
                    }
                val kept = aside(out).single().resolve("replaced/0")
                e.message shouldContain "the disk is full"
                e.message shouldContain "$kept"
                Files.readString(kept.resolve("mine.csv")) shouldBe "mine a"
                tree(out).filterKeys { !it.startsWith(".") } shouldBe
                    bundle("a", "theirs") + bundle("b", "earlier", "mine.csv" to "mine b")
            }
        }

        "a new bundle that cannot be deleted does not keep the earlier one from its place, and what stays is named" {
            withPlaces { out ->
                earlier(out, "a", "mine.csv" to "mine")
                earlier(out, "b")
                val before = tree(out)
                val held = PosixFilePermissions.fromString("r-xr-xr-x")
                val said =
                    stderr {
                        shouldThrow<IOException> {
                            build(out, listOf("a", "b"), before = mapOf(3 to { throw IOException("no") })) { made ->
                                val sub = Files.createDirectories(made.resolve("sub"))
                                Files.writeString(sub.resolve("x"), "x")
                                Files.setPosixFilePermissions(sub, held)
                            }
                        }.message shouldBe "no"
                    }
                tree(out).filterKeys { !it.startsWith(".") } shouldBe before
                said shouldContain "${aside(out).single()} cannot be deleted"
            }
        }

        "what a run left is taken along and not named" {
            withPlaces { out ->
                val left = arrayOf("logs/a.log" to "log", "out/a.arrow" to "rows", "staging/a.arrow" to "rows")
                earlier(out, "a", *left)
                BundlePlaces.kept(build(out, listOf("a")).single()) shouldBe null
                tree(out) shouldBe bundle("a", "new", *left)
                Files.writeString(out.resolve("a.bundle/mine.csv"), "mine")
                BundlePlaces.kept(build(out, listOf("a")).single()) shouldBe
                    "in ${out.resolve("a.bundle")}, written by no build: kept mine.csv"
            }
        }

        "a directory of the earlier bundle that cannot be read: the build says so, and the bundle stays" {
            withPlaces { out ->
                earlier(out, "a", "sub/mine.csv" to "mine")
                val before = tree(out)
                val sub = out.resolve("a.bundle/sub")
                Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("---------"))
                try {
                    shouldThrow<IOException> { build(out, listOf("a")) }.message shouldContain "sub"
                } finally {
                    Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("rwxr-xr-x"))
                }
                tree(out) shouldBe before
            }
        }
    }) {
    private companion object {
        /** Gives [action] an empty directory to build into. */
        fun withPlaces(action: (out: Path) -> Unit) {
            val dir = Files.createTempDirectory("bundle-moves").toRealPath()
            try {
                action(Files.createDirectory(dir.resolve("out")))
            } finally {
                Files.walk(dir).use { all ->
                    all.toList().filter { "${it.fileName}" == "sub" }.forEach {
                        Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x"))
                    }
                }
                dir.toFile().deleteRecursively()
            }
        }

        /** Builds [names]; [before] the move of that number, counted from 1, something else happens. */
        fun build(
            out: Path,
            names: List<String>,
            text: String = "new",
            before: Map<Int, () -> Unit> = emptyMap(),
            more: (bundle: Path) -> Unit = {},
        ): List<BundleAssembler.BundleResult> {
            var moves = 0
            return BundlePlaces.build(
                out,
                rename = { from, to ->
                    moves += 1
                    before[moves]?.invoke()
                    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
                },
            ) { work ->
                names.map { make(work, it, text) }.also { more(it.first().dir) }
            }
        }

        fun make(
            work: Path,
            name: String,
            text: String,
        ): BundleAssembler.BundleResult {
            earlier(work, name, text = text)
            val manifest =
                RunManifest(
                    toolchain = "test",
                    program = name,
                    world = WorldRef("w", "sha256:0"),
                    islands = emptyList(),
                    transfers = emptyList(),
                    waves = emptyList(),
                    connections = emptyList(),
                    displays = emptyList(),
                    files = emptyMap(),
                )
            return BundleAssembler.BundleResult(work.resolve("$name.bundle"), manifest, null)
        }

        /** Puts a bundle into [out], and files that its manifest does not name. */
        fun earlier(
            out: Path,
            name: String,
            vararg own: Pair<String, String>,
            text: String = "earlier",
        ) {
            for ((path, content) in bundle(name, text, *own)) {
                if (content == DIRECTORY) continue
                Files.createDirectories(out.resolve(path).parent)
                Files.writeString(out.resolve(path), content)
            }
        }

        /** What [tree] says of a bundle. */
        fun bundle(
            name: String,
            text: String,
            vararg own: Pair<String, String>,
        ): Map<String, String> {
            val manifest = """{"schemaVersion": 2, "toolchain": "test", "files": {"made.txt": "sha256:0"}}"""
            val files = mapOf("manifest.json" to manifest, "made.txt" to text) + own
            val above = files.keys.filter { "/" in it }.map { it.substringBefore('/') }
            return (above.associateWith { DIRECTORY } + files).mapKeys { "$name.bundle/${it.key}" } +
                ("$name.bundle" to DIRECTORY)
        }

        fun tree(dir: Path): Map<String, String> =
            Files.walk(dir).use { all ->
                all.toList().filter { it != dir }.associate {
                    "${dir.relativize(it)}" to if (Files.isDirectory(it)) DIRECTORY else Files.readString(it)
                }
            }

        fun aside(out: Path): List<Path> =
            Files.list(out).use { all -> all.toList().filter { "${it.fileName}".startsWith(".ttrp-build") } }

        fun stderr(action: () -> Unit): String {
            val before = System.err
            val said = ByteArrayOutputStream()
            System.setErr(PrintStream(said, true))
            try {
                action()
            } finally {
                System.setErr(before)
            }
            return "$said"
        }

        const val DIRECTORY = "a directory"
    }
}
