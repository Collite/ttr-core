// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.bundle.BundleTar
import org.tatrman.ttrp.bundle.HandMadeBundle
import org.tatrman.ttrp.bundle.HandMadeBundle.put
import java.nio.file.Files
import java.nio.file.Path

/**
 * `ttr deploy` sends the bundle and not its folder: `manifest.json` and the files that it names. What a run left there,
 * or somebody put there, stays. A bundle that is not whole is not sent.
 */
class DeployedFilesSpec :
    StringSpec({
        "a bundle as it was built is packed whole, in one order, and its sum stays what it was" {
            val tar = BundleTar.pack(HandMadeBundle.write())
            HandMadeBundle.entries(tar).map { it.first } shouldContainExactly
                listOf("islands/crunch.sql", "manifest.json", "run.sh")
            BundleTar.sha256(tar) shouldBe SUM
        }

        "a manifest that has its files in a list names the same ones" {
            val dir = HandMadeBundle.write(listed = true)
            put(dir, "c.csv", "mine")
            HandMadeBundle.entries(BundleTar.pack(dir)).map { it.first } shouldContainExactly
                listOf("islands/crunch.sql", "manifest.json", "run.sh")
        }

        "what a run left is not packed" {
            val dir = HandMadeBundle.write()
            OF_A_RUN.forEach { put(dir, it, "a row") }
            sum(dir) shouldBe sum(HandMadeBundle.write())
        }

        "what somebody put into the folder is not packed" {
            val dir = HandMadeBundle.write()
            MINE.forEach { put(dir, it, "mine") }
            sum(dir) shouldBe sum(HandMadeBundle.write())
        }

        // The door takes the first `manifest.json` that it finds, in whatever directory.
        "a copy of an earlier bundle in the folder does not take the place of the manifest" {
            val dir = HandMadeBundle.write()
            HandMadeBundle.write(dir.resolve("backup"), mapOf("run.sh" to "echo earlier\n"))
            val manifests = HandMadeBundle.entries(BundleTar.pack(dir)).filter { it.first.endsWith("manifest.json") }
            manifests shouldContainExactly listOf("manifest.json" to Files.readString(dir.resolve("manifest.json")))
        }

        "a link that no manifest names is not packed, whatever it leads to" {
            val dir = HandMadeBundle.write()
            val theirs = put(Files.createTempDirectory("theirs"), "secret.csv", "theirs")
            Files.createSymbolicLink(dir.resolve("link.csv"), theirs)
            Files.createSymbolicLink(dir.resolve("links"), theirs.parent)
            sum(dir) shouldBe sum(HandMadeBundle.write())
        }

        "a bundle that is reached through a link is packed whole" {
            val link = Files.createTempDirectory("links").resolve("current.bundle")
            Files.createSymbolicLink(link, HandMadeBundle.write())
            sum(link) shouldBe sum(HandMadeBundle.write())
        }

        "what is not packed is named, but for what a run left" {
            val dir = HandMadeBundle.write()
            OF_A_RUN.forEach { put(dir, it, "a row") }
            deploy(dir, "--dry-run").run {
                ends(0)
                stderr.shouldBeEmpty()
            }
            MINE.forEach { put(dir, it, "mine") }
            deploy(dir, "--dry-run").run {
                ends(0)
                stdout shouldContain sum(HandMadeBundle.write())
                stderr shouldBe
                    "ttr deploy: in $dir, not named by its manifest.json and " +
                    "not sent: c.csv, islands/notes.txt, mine/. An input that the program reads has to be in its " +
                    "project: put it there and build again\n"
            }
        }

        // The door is an address at which nobody answers: a deploy that asked it would end with 1.
        for ((what, spoil) in mapOf<String, (Path) -> Unit>(
            "is missing" to { Files.delete(it) },
            "is a directory" to {
                Files.delete(it)
                put(it, "inner.sql", "select 1\n")
            },
            "is a link to a file of the same text" to {
                Files.createSymbolicLink(it, Files.move(it, Files.createTempDirectory("theirs").resolve("crunch.sql")))
            },
            "is behind a link to a directory" to {
                val theirs = Files.createTempDirectory("theirs").resolve("islands")
                Files.createSymbolicLink(it.parent, Files.move(it.parent, theirs))
            },
            "has another text than when it was built" to { Files.writeString(it, "select 2\n") },
        )) {
            "a named file that $what: refused, and the door is not asked" {
                val dir = HandMadeBundle.write()
                spoil(dir.resolve("islands/crunch.sql"))
                val r = deploy(dir)
                r.ends(2)
                r.stderr shouldContain "islands/crunch.sql"
            }
        }

        "a named file that the disk does not give: said in words, and the door is not asked" {
            val dir = HandMadeBundle.write()
            Files.setPosixFilePermissions(dir.resolve("islands/crunch.sql"), emptySet())
            val r = deploy(dir)
            r.ends(3)
            r.stderr shouldContain "islands/crunch.sql: no permission"
        }

        "a manifest that names a file outside of the bundle is refused, also when the file is there" {
            val root = Files.createTempDirectory("outside")
            val theirs = put(root, "secret.csv", "theirs")
            val sum = BundleTar.sha256("theirs".toByteArray())
            for (path in listOf("../secret.csv", "islands/../../secret.csv", "$theirs")) {
                val dir = HandMadeBundle.write(Files.createTempDirectory(root, "bundle"))
                HandMadeBundle.name(dir, mapOf(path to sum))
                withClue(path) {
                    val r = deploy(dir)
                    r.ends(2)
                    r.stderr shouldContain path
                }
            }
        }

        "a manifest that is missing, cannot be read or names no file is refused" {
            for (manifest in listOf(null, "{", "[]", "{\"schemaVersion\":2}", "{\"schemaVersion\":2,\"files\":{}}")) {
                val dir = HandMadeBundle.write()
                if (manifest == null) {
                    Files.delete(dir.resolve("manifest.json"))
                } else {
                    put(dir, "manifest.json", manifest)
                }
                withClue("$manifest") {
                    val r = deploy(dir)
                    r.ends(2)
                    r.stderr shouldContain "manifest.json"
                }
            }
        }
    }) {
    private companion object {
        /** The sum of [HandMadeBundle.FILES] as the command packed them before it read the manifest. */
        const val SUM = "sha256:f8af7683f7cc3a0f95f51917d18182985d2bb884fe3047680ec683d75550fae7"

        val OF_A_RUN = listOf("logs/crunch.log", "out/rows.arrow", "staging/rows.arrow", "staging/deeper/rows.arrow")
        val MINE = listOf("c.csv", "islands/notes.txt", "mine/a.csv", "mine/b.csv")

        fun sum(dir: Path): String = BundleTar.sha256(BundleTar.pack(dir))

        fun deploy(
            dir: Path,
            vararg more: String,
        ): CliktCommandTestResult {
            val envelope = Files.writeString(Files.createTempFile("env", ".json"), "{\"name\":\"hero\",\"version\":1}")
            val door = listOf("--door", "http://127.0.0.1:1", "--token", "t")
            return TtrpCommand().subcommands(DeployCommand()).test(
                listOf("deploy", "$dir", "--envelope", "$envelope") + door + more,
            )
        }

        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }
    }
}
