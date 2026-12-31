// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** Something that is no bundle stands at the place of one. The message says what, and nothing was replaced. */
class PlaceTaken(
    message: String,
) : IllegalArgumentException(message)

/**
 * The bundles did not come to their places, and the message says why. Where an earlier one could not go back to its
 * place, the message names the directory that has it, and [stays] is true: that directory is not deleted.
 */
class NotPlaced(
    message: String,
    val stays: Boolean = false,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * How a bundle comes to its place, for every command that leaves one there: it is written into a directory aside, on
 * the same disk. When it is complete, the earlier one is moved out of the place and the new one into it. So the place
 * never holds a part of a bundle; between the two moves it holds none, and both are in the directory aside.
 *
 * A file that the earlier bundle's manifest does not name is somebody's own, or what a run left. It is taken along.
 * When such a file has changed since, or somebody else has put something at the place, nothing is replaced: two builds
 * of one place lose no file that is nowhere else.
 */
object BundlePlaces {
    private const val MANIFEST = "manifest.json"

    /** What a run of a program makes anew each time. It is taken along, and no build needs to name it. */
    private val OF_A_RUN = setOf("logs", "out", "staging")

    /** A bundle that was written aside, and its [place] in the directory of the bundles. */
    class Made(
        val bundle: BundleAssembler.BundleResult,
        val place: Path,
    )

    /**
     * Lets [write] make bundles in a directory aside, and puts each into [out], at the place it has in that directory:
     * all of them or, when [write] fails, none.
     */
    fun build(
        out: Path,
        write: (Path) -> List<BundleAssembler.BundleResult>,
    ): List<BundleAssembler.BundleResult> = build(out, ::rename, write)

    /** [rename] moves a directory or a file on one disk. A test does something else beside it. */
    internal fun build(
        out: Path,
        rename: (from: Path, to: Path) -> Unit,
        write: (Path) -> List<BundleAssembler.BundleResult>,
    ): List<BundleAssembler.BundleResult> =
        aside(out) { work ->
            val new = Files.createDirectory(work.resolve("new"))
            put(out, write(new).map { Made(it, new.relativize(it.dir)) }, work, rename)
        }

    /** [build] for one bundle. */
    fun one(
        out: Path,
        write: (Path) -> BundleAssembler.BundleResult,
    ): BundleAssembler.BundleResult = build(out) { listOf(write(it)) }.single()

    /** Runs [action] in a new directory on the disk of [out], which is gone afterwards. */
    fun <T> aside(
        out: Path,
        action: (Path) -> T,
    ): T {
        val near = generateSequence(real(out)) { it.parent }.first(Files::isDirectory)
        return inDirectory(Files.createTempDirectory(near, ".ttrp-build"), action)
    }

    /** Moves what was [made] into [out], all of it or nothing. [work] is the directory of [aside]. */
    fun put(
        out: Path,
        made: List<Made>,
        work: Path,
    ): List<BundleAssembler.BundleResult> = put(out, made, work, ::rename)

    private fun put(
        out: Path,
        made: List<Made>,
        work: Path,
        rename: (from: Path, to: Path) -> Unit,
    ): List<BundleAssembler.BundleResult> {
        val target = Files.createDirectories(real(out))
        for (m in made) {
            val place = target.resolve(m.place).also(::replaceable)
            m.bundle.record?.let { writable(place.resolveSibling(it.fileName)) }
        }
        val earlier = made.map { takeAlong(target.resolve(it.place), it.bundle.dir) }
        val moves =
            made.zip(earlier).flatMap { (m, taken) ->
                val place = target.resolve(m.place)
                val record = m.bundle.record?.let { Move(it, place.resolveSibling(it.fileName), ::isFile) }
                listOfNotNull(Move(m.bundle.dir, place) { unnamed(it) == taken.seen }, record)
            }
        install(moves, Files.createDirectory(work.resolve("replaced")), rename)
        return made.zip(earlier) { m, taken ->
            val place = out.resolve(m.place)
            val record = m.bundle.record?.let { place.resolveSibling(it.fileName) }
            m.bundle.copy(dir = place, record = record, kept = taken.files, links = taken.links)
        }
    }

    /** What to say of the files and links that no build wrote and [bundle] found at its place, or null for none. */
    fun kept(bundle: BundleAssembler.BundleResult): String? =
        listOf("kept " to bundle.kept, "left behind, as links: " to bundle.links)
            .filter { (_, paths) -> paths.isNotEmpty() }
            .ifEmpty { null }
            ?.joinToString("; ", "in ${bundle.dir}, written by no build: ") { (what, paths) ->
                paths.joinToString(", ", what)
            }

    /** What to say of the files and links in the bundle at [dir] that [BundleTar.pack] leaves out, or null for none. */
    fun notSent(dir: Path): String? {
        val place = real(dir)
        val own = named(manifest(place)).keys + MANIFEST
        val names = names(unnamed(place, own).keys.sorted()) { top -> own.any { it.startsWith("$top/") } }
        if (names.isEmpty()) return null
        return names.joinToString(", ", "in $dir, not named by its $MANIFEST and not sent: ", ". ") +
            "An input that the program reads has to be in its project: put it there and build again"
    }

    /** A file or a link that no manifest names, as it was seen. */
    private data class Unnamed(
        val isLink: Boolean,
        val size: Long,
        val changed: FileTime,
    )

    /** What is below [place], or [place] itself, and is not named by the manifest of a bundle there. */
    private fun unnamed(place: Path): Map<Path, Unnamed> =
        unnamed(place, if (isBundle(place)) named(manifest(place)).keys + MANIFEST else emptySet())

    /** What is below [place], or [place] itself, and is not in [own]. */
    private fun unnamed(
        place: Path,
        own: Set<String>,
    ): Map<Path, Unnamed> {
        if (!Files.exists(place, LinkOption.NOFOLLOW_LINKS)) return emptyMap()
        try {
            return Files.walk(place).use { all ->
                all
                    .toList()
                    .filter { isFile(it) || Files.isSymbolicLink(it) }
                    .filter { "${place.relativize(it)}".replace('\\', '/') !in own }
                    .associate { place.relativize(it) to seen(it) }
            }
        } catch (e: UncheckedIOException) {
            throw checkNotNull(e.cause)
        }
    }

    private fun seen(path: Path): Unnamed {
        val attributes = attributes(path)
        return Unnamed(attributes.isSymbolicLink, attributes.size(), attributes.lastModifiedTime())
    }

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    /** What was [seen] at a place before anything was copied, and what to name of it. */
    private class Taken(
        val seen: Map<Path, Unnamed>,
        val files: List<String>,
        val links: List<String>,
    )

    /**
     * Copies into [new] each file at [place] that no manifest names and [new] has not. A link is not taken along. A
     * directory of files that [new] has not is named once, for all that is in it, and what a run left is not named.
     */
    private fun takeAlong(
        place: Path,
        new: Path,
    ): Taken {
        val seen = unnamed(place)
        val (links, files) =
            seen.keys
                .filter { !Files.isRegularFile(new.resolve(it)) }
                .sorted()
                .partition { seen.getValue(it).isLink }
        // Before the copies, which make the directories that are asked for here.
        val names = names(files) { Files.exists(new.resolve(it)) }
        for (file in files) {
            Files.createDirectories(new.resolve(file).parent)
            Files.copy(place.resolve(file), new.resolve(file), StandardCopyOption.COPY_ATTRIBUTES)
        }
        return Taken(seen, names, links.map { "$it" })
    }

    /** [files] in words: a directory that the bundle has not ([has]) stands there once, what a run left does not. */
    private fun names(
        files: List<Path>,
        has: (Path) -> Boolean,
    ): List<String> =
        files
            .filter { it.nameCount == 1 || "${it.getName(0)}" !in OF_A_RUN }
            .map { if (it.nameCount > 1 && !has(it.getName(0))) "${it.getName(0)}/" else "$it" }
            .distinct()

    /** The files that [manifest] names, each with its sum: by path, or in a list since version 5. */
    internal fun named(manifest: JsonObject?): Map<String, String?> =
        when (val files = manifest?.get("files")) {
            is JsonObject -> files.mapValues { (_, sum) -> text(sum) }
            is JsonArray -> {
                val each = files.filterIsInstance<JsonObject>()
                each.mapNotNull { file -> text(file["path"])?.let { it to text(file["sha256"]) } }.toMap()
            }
            else -> emptyMap()
        }

    private fun text(of: JsonElement?): String? = (of as? JsonPrimitive)?.contentOrNull

    /** Runs [action] in [directory], which is gone afterwards, unless it has the only copy of an earlier bundle. */
    fun <T> inDirectory(
        directory: Path,
        action: (Path) -> T,
    ): T {
        var stays = false
        try {
            return action(directory)
        } catch (e: NotPlaced) {
            stays = e.stays
            throw e
        } finally {
            if (!stays) {
                remove(directory)
                if (Files.exists(directory)) System.err.println("ttrp: $directory cannot be deleted; no build needs it")
            }
        }
    }

    /** Where [path] is, links resolved as far as it exists. */
    fun real(path: Path): Path {
        val full = path.toAbsolutePath().normalize()
        val there = generateSequence(full) { it.parent }.first(Files::exists)
        return there.toRealPath().resolve(there.relativize(full)).normalize()
    }

    private class Move(
        val from: Path,
        val to: Path,
        /** Whether what was moved out of [to] is what the build has seen there. */
        val isAsSeen: (Path) -> Boolean,
    )

    private fun isFile(path: Path) = Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)

    /** A build replaces an earlier bundle or an empty directory, and nothing else that someone put there. */
    private fun replaceable(place: Path) {
        if (!Files.exists(place, LinkOption.NOFOLLOW_LINKS)) return
        val why =
            when {
                Files.isSymbolicLink(place) -> "a link and no bundle"
                !Files.isDirectory(place) -> "a file and no bundle"
                isBundle(place) || Files.list(place).use { it.findAny().isEmpty } -> return
                else -> "a directory and no bundle: it has no `manifest.json` of one"
            }
        throw taken(place, why)
    }

    /** The record of a compile stands beside the bundle, a plain file. */
    private fun writable(place: Path) {
        if (Files.exists(place, LinkOption.NOFOLLOW_LINKS) && !isFile(place)) {
            throw taken(place, "no file")
        }
    }

    private fun taken(
        place: Path,
        why: String,
    ) = PlaceTaken(
        "$place is $why, so the build does not replace it; move it, or build into another directory with " +
            "`ttrp build --out`",
    )

    private fun isBundle(place: Path): Boolean {
        val manifest = manifest(place) ?: return false
        return "schemaVersion" in manifest && "toolchain" in manifest
    }

    private fun manifest(place: Path): JsonObject? {
        val file = place.resolve(MANIFEST)
        if (!Files.isRegularFile(file)) return null
        return runCatching { Files.readString(file) }.getOrNull()?.let(::parsed)
    }

    /** The manifest that is written in [text], or null when it is none. */
    internal fun parsed(text: String): JsonObject? =
        runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject

    /** Makes the [moves], and what stood in the way goes into [replaced]; from there it comes back when one fails. */
    private fun install(
        moves: List<Move>,
        replaced: Path,
        rename: (from: Path, to: Path) -> Unit,
    ) {
        val begun = mutableListOf<Begun>()
        try {
            moves.forEachIndexed { i, move ->
                Files.createDirectories(move.to.parent)
                val step = Begun(move.to, replaced.resolve("$i"), attributes(move.from).fileKey()).also { begun += it }
                if (Files.exists(move.to, LinkOption.NOFOLLOW_LINKS)) {
                    rename(move.to, step.old)
                    if (!move.isAsSeen(step.old)) {
                        throw NotPlaced("${move.to} has changed while the build was at work, so it stays; build again")
                    }
                }
                rename(move.from, move.to)
                step.isPut = true
            }
        } catch (e: Exception) {
            // Each by itself: one that cannot go back does not keep the others from it.
            val away = begun.filterNot(Begun::back)
            if (away.isEmpty()) throw e
            val where = away.joinToString("; ") { "what stood at ${it.place} is now ${it.old}, and could not go back" }
            throw NotPlaced("${e.message}; $where", stays = true, cause = e)
        }
    }

    /** A move into [place] that was begun; [old] is where the earlier one goes. */
    private class Begun(
        val place: Path,
        val old: Path,
        /** What the file system knows the new one by, wherever it is; null when it knows none. */
        private val key: Any?,
    ) {
        var isPut = false

        /** Whether the earlier one, if there was one, is at its place again. What somebody else has put there stays. */
        fun back(): Boolean =
            try {
                // Moved and not deleted, for there may be something in it that cannot be.
                if (isPut && isOurs()) Files.move(place, old.resolveSibling("${old.fileName}-new"))
                if (Files.exists(old, LinkOption.NOFOLLOW_LINKS)) Files.move(old, place)
                true
            } catch (_: IOException) {
                !Files.exists(old, LinkOption.NOFOLLOW_LINKS)
            }

        private fun isOurs() = Files.exists(place, LinkOption.NOFOLLOW_LINKS) && attributes(place).fileKey() == key
    }

    private fun rename(
        from: Path,
        to: Path,
    ) {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Removes [path] and what is below it. A link goes, and what it names stays. */
    private fun remove(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            path,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult = gone(file)

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = gone(file)

                override fun postVisitDirectory(
                    dir: Path,
                    exc: IOException?,
                ): FileVisitResult = gone(dir)

                // What cannot be removed stays, and is named by whoever asked.
                private fun gone(file: Path): FileVisitResult {
                    runCatching { Files.deleteIfExists(file) }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }
}
