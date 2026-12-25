// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.parser.TtrpParser
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The documents of a project that hold rule sets. A project is the directory of its `modeler.toml` and everything below
 * it; a directory without one is a project of its own files only, so that a lone document never makes the checker walk
 * a whole disk.
 */
object RuleProject {
    data class Source(
        val document: TtrpDocument,
        /** What the parser found; a document that does not parse has fewer rule sets than it seems to. */
        val diagnostics: List<TtrpDiagnostic>,
        val path: Path,
    )

    fun sources(root: Path): List<Source> =
        sources(root, WORD).filter { it.document.statements.any { s -> s is RulesDecl } }

    /** Every document of the project whose text has [word] in it. */
    fun sources(
        root: Path,
        word: String,
    ): List<Source> =
        files(root).mapNotNull { path ->
            val text = Files.readString(path)
            if (word !in text) return@mapNotNull null
            val parsed = TtrpParser.parseString(text, path.toString())
            Source(parsed.document, parsed.diagnostics, path)
        }

    /** [open] in place of its file on disk (an editor's unsaved text), beside the project's other documents. */
    fun documents(
        root: Path,
        open: TtrpDocument,
        openFile: String,
    ): List<TtrpDocument> {
        val own = pathOf(openFile)
        return listOf(open) + sources(root).filterNot { isSame(it.path, own) }.map { it.document }
    }

    /**
     * The file of [address], a path or the `file:` address an editor hands over, in which a space is `%20`. An address
     * that was put together without that is read as it stands.
     */
    fun pathOf(address: String): Path {
        val literal = Path.of(address.removePrefix("file://")).toAbsolutePath().normalize()
        if (!address.startsWith("file:") || Files.exists(literal)) return literal
        return runCatching { Path.of(URI(address)).toAbsolutePath().normalize() }.getOrDefault(literal)
    }

    /** Whether the two are one file, also when one of them is reached through a link. */
    fun isSame(
        a: Path,
        b: Path,
    ): Boolean = a == b || (a.fileName == b.fileName && runCatching { Files.isSameFile(a, b) }.getOrDefault(false))

    private fun files(root: Path): List<Path> {
        val start = root.toAbsolutePath().normalize()
        if (!Files.isDirectory(start)) return emptyList()
        val depth = if (Files.isRegularFile(start.resolve("modeler.toml"))) Int.MAX_VALUE else 1
        // A walk does not follow a link, not even the one it starts at.
        val from = start.toRealPath()
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            from,
            emptySet(),
            depth,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val name = dir.fileName?.toString().orEmpty()
                    val skipped = dir != from && (name.startsWith(".") || name in SKIPPED)
                    return if (skipped) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isRegularFile && file.toString().endsWith(".ttrp")) found.add(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: java.io.IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return found.map { start.resolve(from.relativize(it)) }.sorted()
    }

    /** Whether the document at [path] can hold a rule set at all; cheap, so that a whole tree can be asked. */
    fun isSource(path: Path): Boolean = WORD in Files.readString(path)

    private const val WORD = "rules"

    /** Directories that hold what a build made. */
    val SKIPPED = setOf("node_modules", "build", "dist", "out", "target")
}
