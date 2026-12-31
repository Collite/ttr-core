// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import org.tatrman.ttrp.bundle.NotPlaced
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.yaml.PieceFiles
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * What a command over a project does not read although it looks like a text of it. A command says so, for whoever reads
 * "0 errors" takes it for all of them. What cannot be read is an error; what is passed over on purpose is a warning.
 */
internal class NotRead private constructor(
    private val project: Path,
    private val modelRoots: List<Path>,
) {
    private val found = mutableListOf<Finding>()

    private fun walk(start: Path) {
        Files.walkFileTree(
            start,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val name = dir.fileName?.toString().orEmpty()
                    if (dir == start) return FileVisitResult.CONTINUE
                    if (name.startsWith(".") || name == "node_modules") return FileVisitResult.SKIP_SUBTREE
                    if (name !in RuleProject.SKIPPED) return FileVisitResult.CONTINUE
                    if (holds(dir, DOCUMENT)) {
                        warn(dir, "its documents are not read: `$name` is a name for what a build made")
                    }
                    return FileVisitResult.SKIP_SUBTREE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val model = modelRoots.any { file.startsWith(it) }
                    val kinds = if (model) DOCUMENT + MODEL else DOCUMENT
                    val name = file.fileName.toString()
                    val kind = kinds.firstOrNull { name.endsWith(it, ignoreCase = true) }
                    when {
                        attrs.isSymbolicLink && Files.isDirectory(file) -> linked(file, model)
                        kind == null -> Unit
                        attrs.isSymbolicLink && kind in DOCUMENT -> warn(file, "it is a link, and it is not read")
                        kind == PieceFiles.YML -> warn(file, "it is not read: ${PieceFiles.YML_SAID}")
                        !name.endsWith(kind) -> warn(file, "it is not read: a name ends with `$kind` in small letters")
                        !Files.isReadable(file) -> error(file, "it cannot be read")
                        !isText(file) -> error(file, "it cannot be read: it is no UTF-8 text")
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult {
                    error(file, "it cannot be read")
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    /** What a linked directory names may be read where it is: as a directory of the model, or as a part of the project. */
    private fun linked(
        link: Path,
        inModel: Boolean,
    ) {
        val target = link.toRealPath()
        val texts = inModel && modelRoots.none { target.startsWith(it) } && holds(target, MODEL)
        val documents = !inProject(target) && holds(target, DOCUMENT)
        val what =
            when {
                texts && documents -> "texts"
                texts -> "model texts"
                documents -> "documents"
                else -> return
            }
        warn(link, "it is a link, and its $what are not read")
    }

    private fun isText(file: Path): Boolean = runCatching { PieceFiles.read(file) }.isSuccess

    private fun inProject(target: Path): Boolean =
        target.startsWith(project) &&
            project.relativize(target).none { "$it".startsWith(".") || "$it" in RuleProject.SKIPPED }

    private fun holds(
        dir: Path,
        kinds: List<String>,
    ): Boolean {
        var any = false
        Files.walkFileTree(
            dir,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    any = kinds.any { file.toString().endsWith(it, ignoreCase = true) }
                    return if (any) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ) = FileVisitResult.CONTINUE
            },
        )
        return any
    }

    private fun warn(
        path: Path,
        message: String,
    ) {
        found += Finding(ID, Severity.WARNING, message, "$path", 1, 0)
    }

    private fun error(
        path: Path,
        message: String,
    ) {
        found += Finding(ID, Severity.ERROR, message, "$path", 1, 0)
    }

    companion object {
        const val ID = "not-read"
        private val DOCUMENT = listOf(PieceFiles.TTR, PieceFiles.YAML, PieceFiles.YML)
        private val MODEL = listOf(".ttrm", ".ttr")

        /** Over the project at [root] and the [modelRoots], which may be outside it. */
        fun of(
            root: Path,
            modelRoots: List<Path>,
        ): List<Finding> {
            val project = root.toRealPath()
            val scan = NotRead(project, modelRoots)
            scan.walk(project)
            modelRoots.filterNot { it.startsWith(project) }.forEach(scan::walk)
            return scan.found
        }
    }
}

/** What the disk refused, in words. */
internal fun refusal(e: IOException): String {
    if (e is NotPlaced) return "${e.message}"
    val file = (e as? FileSystemException)?.file ?: return "cannot read or write: ${e.message}"
    val why =
        when (e) {
            is AccessDeniedException -> "no permission"
            is FileAlreadyExistsException -> "it is there already, and it is no directory"
            is NoSuchFileException -> "it is not there"
            else -> e.reason ?: "the disk refused"
        }
    return "cannot read or write $file: $why"
}

/** The exit code when the disk refused, which says nothing of the texts. */
internal const val DISK = 3
