// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.source

import com.sun.management.UnixOperatingSystemMXBean
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.UncheckedIOException
import java.lang.management.ManagementFactory
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/** Which files a storage in a folder reads as model, and how its walk through the folder ends. */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class LocalFsStorageSpec :
    FunSpec({
        val made = mutableListOf<Path>()
        afterSpec { made.forEach { it.deleteRecursively() } }

        fun folder(vararg files: String): Path =
            createTempDirectory("storage-").also { root ->
                made.add(root)
                files.forEach { root.write(it) }
            }

        fun Path.listed() = LocalFsStorage("s", this).listFiles(MODEL_EXTENSIONS).map { it.underRoot() }

        fun Path.version() = LocalFsStorage("s", this).fetchVersion()

        test("what Git keeps in its folder is no model and makes no new version") {
            val root = folder("model/a.ttr", "model/b.ttrm")
            val before = root.version()

            // A branch that is called `odd.ttr`, here and in a checkout within the checkout.
            for (git in listOf(".git", "vendor/.git")) {
                root.write("$git/refs/heads/odd.ttr")
                root.write("$git/logs/refs/heads/odd.ttr")
            }

            root.listed() shouldBe listOf("model/a.ttr", "model/b.ttrm")
            root.version() shouldBe before
        }

        test("only a folder of that very name is passed over") {
            // In a worktree `.git` is a file.
            val root =
                folder("a.git/x.ttr", ".gitlab/y.ttr", ".github/z.ttr", "model/c.git.ttr", "tree/.git", "tree/w.ttr")

            root.listed() shouldBe
                listOf(".github/z.ttr", ".gitlab/y.ttr", "a.git/x.ttr", "model/c.git.ttr", "tree/w.ttr")
            LocalFsStorage("s", folder(".git/model/a.ttr").resolve(".git"))
                .listFiles(MODEL_EXTENSIONS)
                .map { it.underRoot() } shouldBe listOf("model/a.ttr")
        }

        test("a file that Git makes and removes meanwhile ends no walk") {
            val root = folder("model/a.ttr", ".git/HEAD")
            val lock = root.resolve(".git/gc.log.lock")
            val over = AtomicBoolean()
            val git =
                thread(isDaemon = true) {
                    while (!over.get()) {
                        lock.writeText("")
                        Files.delete(lock)
                    }
                }
            try {
                val version = root.version()
                repeat(WALKS) { i ->
                    withClue("walk $i") {
                        root.listed() shouldBe listOf("model/a.ttr")
                        root.version() shouldBe version
                    }
                }
            } finally {
                over.set(true)
                git.join()
            }
        }

        // False for a process with every right, as root in a container: it reads such a folder too.
        val probe = folder()
        val closable = probe.closed { !Files.isReadable(probe) }

        test("a folder of Git that may not be read ends no walk").config(enabledIf = { closable }) {
            val root = folder("model/a.ttr", ".git/HEAD")

            root.resolve(".git").closed { root.listed() } shouldBe listOf("model/a.ttr")
        }

        test("a walk that cannot go on ends with an error that names the place, and leaves nothing open")
            .config(enabledIf = { closable }) {
                val root = folder("model/a.ttr", "model/closed/b.ttr")
                val closed = root.resolve("model/closed")
                val system = ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean

                closed.closed {
                    val before = system?.openFileDescriptorCount ?: 0L
                    repeat(WALKS_THAT_FAIL) {
                        for (walk in listOf({ root.listed() }, { root.version() })) {
                            val error = shouldThrow<UncheckedIOException> { walk() }
                            error.cause.shouldBeInstanceOf<AccessDeniedException>()
                            error.message!! shouldContain "$closed"
                        }
                    }
                    (system?.openFileDescriptorCount ?: 0L) - before shouldBeLessThan WALKS_THAT_FAIL.toLong()
                }
            }

        test("a folder that is not there is an error") {
            val gone = folder().resolve("gone")

            shouldThrow<NoSuchFileException> { gone.listed() }.file shouldBe "$gone"
            shouldThrow<NoSuchFileException> { gone.version() }.file shouldBe "$gone"
        }

        test("a link to a file is read, a linked folder is not entered") {
            val other = folder("one.ttr", "sub/two.ttr")
            val root = folder("model/a.ttr")
            root.resolve("model/link.ttr").createSymbolicLinkPointingTo(other.resolve("one.ttr"))
            root.resolve("model/sub").createSymbolicLinkPointingTo(other.resolve("sub"))
            root.resolve("model/nowhere.ttr").createSymbolicLinkPointingTo(other.resolve("gone.ttr"))

            root.listed() shouldBe listOf("model/a.ttr", "model/link.ttr")
        }

        test("the files come in the order of their paths, whatever the order of the disk") {
            val files = (10..60).map { "model/t$it.ttr" }

            folder(*files.shuffled().toTypedArray()).listed() shouldBe files
        }

        test("the version goes with the files that are read, and with no other") {
            val root = folder("model/a.ttr")
            val before = root.version()

            root.write("model/notes.md")
            root.version() shouldBe before
            root.write("model/b.ttr")
            root.version() shouldNotBe before
        }
    })

private const val WALKS = 2_000
private const val WALKS_THAT_FAIL = 100

private fun Path.write(file: String) {
    val path = resolve(file)
    path.parent.createDirectories()
    path.writeText("model db\n")
}

/** What [block] gives while nobody may read this folder. */
private fun <T> Path.closed(block: () -> T): T {
    setPosixFilePermissions(emptySet())
    try {
        return block()
    } finally {
        setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
    }
}
