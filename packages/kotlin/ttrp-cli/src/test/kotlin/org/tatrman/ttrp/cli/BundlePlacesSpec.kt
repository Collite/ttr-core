// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.ttrp.bundle.BundleAssembler
import org.tatrman.ttrp.bundle.BundlePlaces
import org.tatrman.ttrp.project.TtrpManifestReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The place of a bundle holds the earlier bundle or the new one, whichever command builds it and whatever it is built
 * from: a recipe, a workflow, a program, or a page with several recipes. The directory in which it is written is gone
 * after every case.
 */
class BundlePlacesSpec :
    StringSpec({
        fun CliktCommandTestResult.ends(code: Int) = withClue(output) { statusCode shouldBe code }

        for ((kind, sample) in Sample.all) {
            "$kind: a new, an empty and a used directory get the same bundle" {
                sample { source, dir, places ->
                    val new = dir.resolve("new/deeper")
                    val empty = dir.resolve("empty")
                    places.forEach { Files.createDirectories(empty.resolve(it)) }
                    build(source, new).ends(0)
                    build(source, empty).ends(0)
                    val first = tree(new)
                    tree(empty) shouldBe first
                    build(source, new).ends(0)
                    tree(new) shouldBe first
                    bundlesIn(new) shouldContainExactly places.sorted()
                }
            }

            "$kind: a file of the earlier bundle that the new one has not is gone" {
                sample { source, dir, places ->
                    val out = dir.resolve("out")
                    build(source, out).ends(0)
                    val first = tree(out)
                    places.forEach { older(out.resolve(it)) }
                    tree(out) shouldNotBe first
                    build(source, out).ends(0)
                    tree(out) shouldBe first
                }
            }

            "$kind: a file that no build wrote is taken along, and the build names it" {
                sample { source, dir, places ->
                    val out = dir.resolve("out")
                    build(source, out).ends(0)
                    places.forEach { place ->
                        older(out.resolve(place))
                        for (path in listOf("mine/a.csv", "mine/b.csv", "islands/notes.txt", "c.csv")) {
                            Files.createDirectories(out.resolve(place).resolve(path).parent)
                            Files.writeString(out.resolve(place).resolve(path), "mine")
                        }
                    }
                    val before = tree(out)
                    val r = build(source, out)
                    r.ends(0)
                    // The bundle of a workflow has no `islands` of its own.
                    val islands = if (kind == "a workflow") "islands/" else "islands/notes.txt"
                    places.forEach {
                        r.stderr shouldContain
                            "ttrp build: in ${out.resolve(it)}, written by no build: kept c.csv, $islands, mine/\n"
                        tree(out.resolve(it)).filterValues { text -> text == "mine" }.keys shouldContainExactly
                            setOf("c.csv", "islands/notes.txt", "mine/a.csv", "mine/b.csv")
                    }
                    (before.keys - tree(out).keys) shouldBe places.map { "$it/islands/earlier.sql" }.toSet()
                    build(source, out, "--json").stdout shouldNotContain "written by no build"
                }
            }

            "$kind: what stands at the place and is no bundle stays, and nothing else is written" {
                sample { source, dir, places ->
                    val out = dir.resolve("out")
                    val mine = Files.createDirectories(out.resolve(places.last())).resolve("notes.txt")
                    Files.writeString(mine, "mine")
                    val before = tree(out)
                    val r = build(source, out)
                    r.ends(2)
                    r.output shouldContain places.last()
                    r.output shouldContain "manifest.json"
                    tree(out) shouldBe before
                }
            }

            "$kind: a link at the place is refused, and what it names stays" {
                sample { source, dir, places ->
                    val out = dir.resolve("out")
                    val theirs = Files.createDirectories(dir.resolve("theirs"))
                    Files.writeString(theirs.resolve("manifest.json"), "theirs")
                    val link = out.resolve(places.last())
                    Files.createDirectories(link.parent)
                    Files.createSymbolicLink(link, theirs)
                    build(source, out).ends(2)
                    tree(theirs) shouldBe mapOf("manifest.json" to "theirs")
                    Files.isSymbolicLink(link) shouldBe true
                }
            }

            "$kind: the output names the place" {
                sample { source, dir, places ->
                    val out = dir.resolve("out")
                    val r = build(source, out)
                    r.ends(0)
                    places.forEach { r.output shouldContain "${out.resolve(it)}" }
                    r.output shouldNotContain ".ttrp-build"
                    val json = build(source, out, "--json")
                    json.ends(0)
                    json.output shouldNotContain ".ttrp-build"
                }
            }
        }

        // Each of these errors is found when a part of the bundle has been written.
        "an error late in a recipe leaves the earlier bundle as it was" {
            Sample.recipe { source, dir, _ ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                val first = tree(out)
                replace(source, "'payment'", "'late payment'")
                unreadable(source.resolveSibling("tests"))
                val r = build(source, out)
                r.ends(1)
                r.output shouldContain "not UTF-8"
                tree(out) shouldBe first
            }
        }

        "an error in the last recipe of a page leaves the bundles of the others as they were" {
            Sample.page { source, dir, places ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                val first = tree(out)
                places.forEach { older(out.resolve(it)) }
                val before = tree(out)
                unreadable(source.resolveSibling("${Path.of(places.last()).parent}/tests"))
                val r = build(source, out)
                r.ends(1)
                r.output shouldContain "not UTF-8"
                tree(out) shouldBe before
                before shouldNotBe first
            }
        }

        "an input of a program that cannot be read leaves the earlier bundle and its record as they were" {
            Sample.program { source, dir, places ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                older(out.resolve(places.single()))
                Files.writeString(out.resolve(RECORD), "the earlier one")
                val before = tree(out)
                val input = source.parent.resolveSibling("files/orders.csv")
                Files.setPosixFilePermissions(input, PosixFilePermissions.fromString("---------"))
                build(source, out).ends(3)
                tree(out) shouldBe before
            }
        }

        "while a bundle is written, and when that ends in the middle, its place holds the whole earlier one" {
            Sample.program { source, dir, places ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                older(out.resolve(places.single()))
                val before = tree(out)
                val project = TtrpManifestReader.resolve(source.parent).manifest

                fun write(work: Path) =
                    BundleAssembler("1.0.0").build(
                        source = Files.readString(source),
                        fileName = "$source",
                        pipelineManifest = project,
                        modelsRoot = project.modelsRoot(),
                        outDir = work,
                    )

                shouldThrow<IOException> {
                    BundlePlaces.one(out) { work ->
                        write(work)
                        bundlesIn(out) shouldContainExactly places
                        tree(out.resolve(places.single())) shouldBe
                            before.filterKeys { it.startsWith("${places.single()}/") }.mapKeys { (path, _) ->
                                path.removePrefix("${places.single()}/")
                            }
                        throw IOException("the disk is full")
                    }
                }
                tree(out) shouldBe before
                BundlePlaces.one(out, ::write).dir shouldBe out.resolve(places.single())
                tree(out) shouldNotBe before
            }
        }

        "a place that cannot be moved away: the bundles that were moved before it come back" {
            Sample.page { source, dir, places ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                places.forEach { older(out.resolve(it)) }
                val before = tree(out)
                val held = out.resolve(places.last())
                val rights = Files.getPosixFilePermissions(held)
                // A directory without its rights cannot be moved into another one.
                Files.setPosixFilePermissions(held, PosixFilePermissions.fromString("r-xr-xr-x"))
                try {
                    build(source, out).ends(3)
                } finally {
                    Files.setPosixFilePermissions(held, rights)
                }
                tree(out) shouldBe before
            }
        }

        "the record of a program's compile stands beside its bundle, from the build of its project too" {
            Sample.program { source, dir, places ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                val alone = tree(out)
                alone.keys.filter { "/" !in it } shouldContainExactly listOf(places.single(), RECORD)
                val all = dir.resolve("all")
                build(source.parent.parent, all).ends(0)
                tree(all) shouldBe alone
            }
        }

        "a directory at the place of the record: refused, and the earlier bundle stays" {
            Sample.program { source, dir, places ->
                val out = dir.resolve("out")
                build(source, out).ends(0)
                older(out.resolve(places.single()))
                Files.delete(out.resolve(RECORD))
                Files.createDirectory(out.resolve(RECORD))
                val before = tree(out)
                val r = build(source, out)
                r.ends(2)
                r.output shouldContain RECORD
                tree(out) shouldBe before
            }
        }

        "the build of a project takes along what no build wrote, and what the new bundle has is the new one's" {
            ModelProject.with {
                build().ends(0)
                val place = bundles.resolve("release_payment_block.bundle")
                val first = tree(bundles)
                // The manifest of an earlier bundle that names no file at all.
                val manifest = Json.parseToJsonElement(Files.readString(place.resolve("manifest.json"))).jsonObject
                Files.writeString(place.resolve("manifest.json"), "${JsonObject(manifest - "files")}")
                Files.writeString(place.resolve("README.md"), "an earlier one")
                Files.writeString(place.resolve("mine.csv"), "mine")
                // A link leaves with the earlier bundle, and what it names stays.
                val theirs = Files.writeString(root.resolveSibling("theirs.csv"), "theirs")
                Files.createSymbolicLink(place.resolve("link.csv"), theirs)
                val r = build()
                r.ends(0)
                r.stderr.lines().filter { "written by no build" in it } shouldContainExactly
                    listOf("ttrp build: in $place, written by no build: kept mine.csv; left behind, as links: link.csv")
                tree(bundles) shouldBe first + ("release_payment_block.bundle/mine.csv" to "mine")
                Files.readString(theirs) shouldBe "theirs"
            }
        }

        // What these two do with the bundle comes after it is in its place.
        "run and deploy build the same way: a link at the place is refused, and what it names stays" {
            Sample.program { source, dir, places ->
                val theirs = Files.createDirectories(dir.resolve("theirs"))
                Files.writeString(theirs.resolve("manifest.json"), "theirs")
                Files.createSymbolicLink(source.resolveSibling(places.single()), theirs)
                val envelope = Files.writeString(dir.resolve("envelope.json"), "{\"name\": \"notify\", \"version\": 1}")
                for (command in listOf(
                    listOf("run", "$source"),
                    listOf("deploy", "$source", "--envelope", "$envelope", "--door", "http://127.0.0.1:1", "--dry-run"),
                )) {
                    val r = TtrpCommand().subcommands(RunCommand(), DeployCommand()).test(command)
                    r.ends(2)
                    r.output shouldContain "a link and no bundle"
                    tree(theirs) shouldBe mapOf("manifest.json" to "theirs")
                }
            }
        }

        "deploy of a document sends the bundle that it builds, and nothing else that lies in its folder" {
            Sample.program { source, dir, places ->
                val envelope = Files.writeString(dir.resolve("envelope.json"), "{\"name\": \"notify\", \"version\": 1}")

                fun deploy(): CliktCommandTestResult {
                    val door = listOf("--door", "http://127.0.0.1:1", "--dry-run")
                    val command = listOf("deploy", "$source", "--envelope", "$envelope") + door
                    return TtrpCommand().subcommands(DeployCommand()).test(command)
                }
                val clean = deploy()
                clean.ends(0)
                val bundle = source.resolveSibling(places.single())
                for (path in listOf("logs/a.log", "out/a.arrow", "staging/a.arrow", "backup/manifest.json", "c.csv")) {
                    Files.createDirectories(bundle.resolve(path).parent)
                    Files.writeString(bundle.resolve(path), "mine")
                }
                val again = deploy()
                again.ends(0)
                again.stdout shouldBe clean.stdout
                again.stderr shouldContain "not sent: backup/, c.csv. An input"
                Files.readString(bundle.resolve("out/a.arrow")) shouldBe "mine"
            }
        }

        "run and deploy say it in words when the disk refuses" {
            Sample.program { source, dir, _ ->
                val envelope = Files.writeString(dir.resolve("envelope.json"), "{\"name\": \"notify\", \"version\": 1}")
                val rights = Files.getPosixFilePermissions(source.parent)
                Files.setPosixFilePermissions(source.parent, PosixFilePermissions.fromString("r-xr-xr-x"))
                try {
                    val deploy = listOf("deploy", "$source", "--envelope", "$envelope")
                    for (command in listOf(
                        listOf("run", "$source"),
                        deploy + listOf("--door", "http://127.0.0.1:1", "--dry-run"),
                    )) {
                        val r = TtrpCommand().subcommands(RunCommand(), DeployCommand()).test(command)
                        r.ends(3)
                        r.output shouldContain "no permission"
                    }
                } finally {
                    Files.setPosixFilePermissions(source.parent, rights)
                }
            }
        }
    }) {
    /** A document in a directory of its own, and the places of its bundles in the directory that is built into. */
    private object Sample {
        val recipe = model(ModelProject.PAYMENT, "release_payment_block.bundle")
        val workflow = model("hartland/workflows/format_release.ttrp", "format_release.bundle")
        val program: Use = { action ->
            temporary { dir ->
                locate("packages/kotlin/ttrp-frontend/src/test/resources/display").copyInto(dir.resolve("project"))
                val programs = dir.resolve("project/programs")
                val source = programs.resolve("notify_local.ttrp")
                val others = Files.list(programs).use { all -> all.filter { it != source }.toList() }
                others.forEach { it.toFile().deleteRecursively() }
                action(source, dir, listOf("notify_local.bundle"))
            }
        }
        val page: Use = { action ->
            temporary { dir ->
                val project = Files.createDirectories(dir.resolve("project"))
                Files.writeString(project.resolve("modeler.toml"), "[ttrp]\nworld = \"hartland.worlds.demo\"\n")
                locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/model")
                    .copyInto(project.resolve("models"))
                val name = "handling-a-return-request.md"
                val source = project.resolve(name)
                Files.copy(locate("packages/kotlin/ttrp-doc/src/test/resources/docs/$name"), source)
                action(source, dir, listOf("decide_return", "monitor_inbound", "settle").map { "$it/$it.bundle" })
            }
        }
        val all = mapOf("a recipe" to recipe, "a workflow" to workflow, "a program" to program, "a page" to page)

        private fun model(
            document: String,
            place: String,
        ): Use =
            { action ->
                ModelProject.with {
                    action(root.resolve(document), root.parent, listOf(place))
                    leavesNothing(root.parent)
                }
            }

        private fun temporary(action: (Path) -> Unit) {
            val dir = Files.createTempDirectory("bundle-places")
            try {
                action(dir)
                leavesNothing(dir)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        private fun leavesNothing(dir: Path) {
            val names = Files.walk(dir).use { all -> all.map { "${it.fileName}" }.toList() }
            names.filter { it.startsWith(".ttrp-build") }.shouldBeEmpty()
        }

        private fun locate(path: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(path) }.first(Files::exists)

        private fun Path.copyInto(to: Path) = toFile().copyRecursively(to.toFile())
    }

    private companion object {
        const val RECORD = "notify_local.compile-record.json"

        fun build(
            source: Path,
            out: Path,
            vararg more: String,
        ): CliktCommandTestResult = ttrp().test(listOf("build", "$source", "--out", "$out", *more))

        /** Everything below [dir]: a file by its bytes, a directory by its name alone. */
        fun tree(dir: Path): Map<String, String> =
            Files.walk(dir).use { all ->
                all.filter { it != dir }.sorted().toList().associate { path ->
                    val isDirectory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    "${dir.relativize(path)}" to
                        if (isDirectory) "a directory" else String(Files.readAllBytes(path), Charsets.ISO_8859_1)
                }
            }

        /** The bundles in [out], without the directory in which a build writes one. */
        fun bundlesIn(out: Path): List<String> =
            tree(out).keys.filter { it.endsWith(".bundle") && !it.startsWith(".ttrp-build") }

        /** Makes [bundle] one of an earlier build, which had one file more. */
        fun older(bundle: Path) {
            val path = "islands/earlier.sql"
            Files.createDirectories(bundle.resolve("islands"))
            Files.writeString(bundle.resolve(path), "select 1\n")
            val manifest = Json.parseToJsonElement(Files.readString(bundle.resolve("manifest.json"))).jsonObject
            val sum = JsonPrimitive("sha256:0")
            val files: JsonElement =
                when (val named = manifest.getValue("files")) {
                    is JsonArray -> JsonArray(named + JsonObject(mapOf("path" to JsonPrimitive(path), "sha256" to sum)))
                    else -> JsonObject(named.jsonObject + (path to sum))
                }
            Files.writeString(bundle.resolve("manifest.json"), "${JsonObject(manifest + ("files" to files))}")
        }

        fun replace(
            file: Path,
            before: String,
            after: String,
        ) {
            val text = Files.readString(file)
            check(text.split(before).size == 2) { "$before is not once in $file" }
            Files.writeString(file, text.replace(before, after))
        }

        /** A golden case in [tests] that is no text. The build finds it when the statements are written. */
        fun unreadable(tests: Path) {
            Files.createDirectories(tests)
            Files.write(tests.resolve("broken.yaml"), byteArrayOf(0x61, 0xFF.toByte(), 0x0A))
        }
    }
}

private typealias Use = (action: (source: Path, dir: Path, places: List<String>) -> Unit) -> Unit
