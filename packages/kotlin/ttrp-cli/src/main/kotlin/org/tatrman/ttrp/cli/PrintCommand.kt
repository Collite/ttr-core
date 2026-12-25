// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.yaml.NotPrintable
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttrp.yaml.PiecePrinter
import java.nio.file.Files
import java.nio.file.Path

/** `ttrp print <file>` — a workflow, a recipe or a rule set in its one canonical spelling, as TTR or as YAML. */
class PrintCommand : CliktCommand(name = "print") {
    private val file by argument()
    private val yaml by option("--yaml", help = "write YAML in place of TTR").flag()

    override fun help(context: Context) =
        "Print a workflow, a recipe or a rule set, written as .ttrp or .ttrp.yaml, in canonical TTR. " +
            "Comments are not printed."

    override fun run() {
        val code = print(Path.of(file), yaml, { echo(it, trailingNewline = false) }, { echo(it, err = true) })
        if (code != 0) throw ProgramResult(code)
    }

    companion object {
        /** 0 printed · 1 the file has an error, or something the other form cannot say · 2 no such file. */
        fun print(
            file: Path,
            yaml: Boolean,
            out: (String) -> Unit,
            err: (String) -> Unit,
        ): Int {
            if (Files.isRegularFile(file) && "$file".endsWith(PieceFiles.YML)) {
                err("ttrp print: ${PieceFiles.YML_SAID}: $file")
                return 2
            }
            if (!Files.isRegularFile(file) || !PieceFiles.isDocument(file.toString())) {
                err("ttrp print: expected a .ttrp or a .ttrp.yaml file: $file")
                return 2
            }
            val parsed = TtrpParser.parseFile(file)
            val errors = parsed.diagnostics.filter { it.severity == Severity.ERROR }
            if (errors.isNotEmpty()) {
                errors.forEach { err(it.render()) }
                return 1
            }
            return try {
                out(if (yaml) PiecePrinter.yaml(parsed.document) else PiecePrinter.ttr(parsed.document))
                0
            } catch (e: NotPrintable) {
                err("ttrp print: ${e.message}")
                1
            }
        }
    }
}
