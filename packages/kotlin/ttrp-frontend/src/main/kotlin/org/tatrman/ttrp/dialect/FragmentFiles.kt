// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect

import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.codePoints
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.bare.DialectMarker
import java.net.URI
import java.nio.file.Path

/**
 * Resolves a file-backed fragment's path (`container … from "<path>"`, AG B5). A relative path is
 * relative to the PROGRAM file — a plain path (the CLI) or a `file:` URI (the LSP); an in-memory
 * program (`<memory>`) has no directory, so only an absolute path resolves.
 */
object FragmentFiles {
    fun resolve(
        programFile: String,
        path: String,
    ): Path? {
        val p = runCatching { Path.of(path) }.getOrNull() ?: return null
        if (p.isAbsolute) return p.normalize()
        val program = programPath(programFile) ?: return null
        val dir = program.toAbsolutePath().parent ?: return null
        return dir.resolve(p).normalize()
    }

    /** The fragment file's name in the program's own naming style (a `file:` URI program names it by URI). */
    fun idOf(
        programFile: String,
        file: Path,
    ): String = if (programFile.startsWith("file:")) file.toUri().toString() else file.toString()

    /**
     * The body of `from "<path>"`: the fragment file's whole content is the interior, byte-preserved (C2-f),
     * resolved relative to the program; its dialect from the file's extension / first-line marker. The
     * body's [FragmentBody.location] is the [clause]; its interior location names the FILE, so diagnostics
     * inside the fragment carry the file's own lines. A missing / unreadable file is
     * TTRP-FRG-004, an unmarked one TTRP-FRG-005 (the body then has no dialect and is not decomposed).
     */
    internal fun body(
        programFile: String,
        rel: String,
        clause: SourceLocation,
        diagnostics: MutableList<TtrpDiagnostic>,
    ): FragmentBody {
        fun failed(
            id: TtrpDiagnosticId,
            message: String,
        ): FragmentBody {
            diagnostics += TtrpDiagnostic(id, Severity.ERROR, message, clause, id.suggestedAlternative)
            return FragmentBody(
                tag = "",
                sourceText = "",
                interiorLocation = clause,
                location = clause,
                sourceFile = rel,
            )
        }
        val file =
            resolve(programFile, rel)
        val text =
            file?.let {
                runCatching {
                    java.nio.file.Files
                        .readString(it)
                }.getOrNull()
            }
                ?: return failed(
                    TtrpDiagnosticId.FRG_004,
                    "fragment file `$rel` not found (relative to the program file)",
                )
        val dialect =
            DialectMarker
                .resolve(file.fileName.toString(), text)
                ?: return failed(TtrpDiagnosticId.FRG_005, "fragment file `$rel` has no dialect marker")
        val lines = text.split('\n')
        val interior =
            SourceLocation(
                file =
                    idOf(programFile, file),
                line = 1,
                column = 0,
                endLine = lines.size,
                endColumn = codePoints(lines.last()),
                offsetStart = 0,
                offsetEnd = codePoints(text),
            )
        return FragmentBody(
            tag = dialect,
            sourceText = text,
            interiorLocation = interior,
            location = clause,
            sourceFile = rel,
        )
    }

    private fun programPath(programFile: String): Path? =
        when {
            programFile.startsWith("file:") -> runCatching { Path.of(URI(programFile)) }.getOrNull()
            programFile.isEmpty() || programFile.startsWith("<") -> null
            else -> runCatching { Path.of(programFile) }.getOrNull()
        }
}
