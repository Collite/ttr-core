// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.bare

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.Token
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.codePoints
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.b.TtrB
import org.tatrman.ttrp.dialect.pandas.TtrPandas
import org.tatrman.ttrp.dialect.sql.TtrSql
import org.tatrman.ttrp.parser.TtrpChecks
import org.tatrman.ttrp.parser.generated.TTRPLexer
import org.tatrman.ttrp.parser.generated.TTRPParser
import org.tatrman.ttrp.project.TtrpManifest

/**
 * T6.3.3 — a marked bare fragment file (`.ttr.sql` / `.ttr.py` / `.ttrb` / `.ttrb-cs`) desugars to a canonical
 * TTR-P **wrapper program** (C0 bare-fragment commitment). The wrapper is DERIVED text — the source
 * file is never rewritten (C0/C2-f); it is fed straight back through the normal front-half, so the
 * bare program reuses parse → decompose → resolve → build **identically to the embedded case** (the
 * key-gate design). Shape:
 * ```
 *   uses world "<world>"
 *   import <default-imports…>                       # S18: bare-only implicit prelude
 *   _src_<p> = load(<p>)                             # one program-level load per derived in-port
 *   container <filename>(in <p…>[, out result]) target <bare-target> """<dialect>
 *   <interior verbatim>
 *   """
 *   _src_<p> -> <filename>.<p>                       # wiring
 *   <filename>.result -> display(main_result)        # Q11 default sink (unless self-terminating)
 * ```
 * Derived in-ports (the flagged rule, `/review`) = one per distinct external table reference the
 * decomposer reports, each fed by a synthesized `load(<short name>)` resolved via the default-imports
 * prelude (C2-d: in-ports > imports > qnames). A `ttrb`/interior that already ends in a `display`/`store`
 * sink is self-terminating — no synthesized out/display then (avoids a display-of-display, CTL-005).
 */
object WrapperSynthesizer {
    data class Result(
        val wrapperSource: String,
        val diagnostics: List<TtrpDiagnostic>,
        /** Null where there is no wrapper. */
        val places: BarePlaces? = null,
    )

    /** Synthesize the wrapper for a bare file, or null if [fileName]+[source] is not a bare fragment. */
    fun synthesize(
        fileName: String,
        source: String,
        manifest: TtrpManifest,
    ): Result? {
        val dialect = DialectMarker.resolve(fileName, source) ?: return null
        val at = fileStart(fileName, source)

        val bareTarget =
            manifest.bareTarget
                ?: return Result("", listOf(diag(TtrpDiagnosticId.FRG_003, at)))
        val end = source.indexOf(BLOCK_END)
        if (end >= 0) return Result("", listOf(blockEnd(fileName, source, end)))

        val name = containerName(fileName)
        val interiorLoc = interiorLocation(fileName, source)
        val decomp =
            when (dialect) {
                "sql" -> TtrSql.decompose(source, interiorLoc, outPort = null)
                "pandas" -> TtrPandas.decompose(source, interiorLoc, outPort = null)
                else -> {
                    val skin =
                        org.tatrman.ttrp.dialect.b.TtrbSkin
                            .forTag(dialect)
                            ?: return Result(
                                "",
                                listOf(
                                    TtrpDiagnostic(
                                        id = TtrpDiagnosticId.FRG_001,
                                        severity = Severity.ERROR,
                                        message = "unknown fragment dialect `$dialect`",
                                        location = at,
                                        suggestedAlternative = TtrpDiagnosticId.FRG_001.suggestedAlternative,
                                    ),
                                ),
                            )
                    TtrB.decompose(source, interiorLoc, outPort = null, skin = skin)
                }
            }
        // A full name is loaded in the text itself.
        val ports = decomp.derivedInPorts.filter { '.' !in it }
        val unwritten = ports.filterNot { isName(it) }.map { notWritten(it, decomp.inPortPlaces[it] ?: at) }
        if (unwritten.isNotEmpty()) return Result("", unwritten)
        // An interior ending in a display/store — or one whose actions route to their own displays (B4) —
        // needs no synthesized `out result` + default display.
        val selfTerminating =
            endsInSink(decomp.statements) || decomp.actionOutputs.isNotEmpty() || decomp.outputPorts.isNotEmpty()
        // TTR-B output sentences (B7) name the program's outputs: each becomes an OUT port shown as a display.
        val outputs = decomp.outputPorts.distinct()

        val sb = StringBuilder()
        val tables = mutableMapOf<Int, SourceLocation>()

        // The line that comes next speaks of the table [port].
        fun of(port: String) = decomp.inPortPlaces[port]?.let { tables[sb.count { c -> c == '\n' } + 1] = it }
        manifest.world?.let { sb.append("uses world \"").append(it).append("\"\n") }
        for (imp in manifest.defaultImports) sb.append("import ").append(importStmt(imp)).append('\n')
        for (p in ports) {
            of(p)
            sb
                .append("_src_")
                .append(p)
                .append(" = load(")
                .append(p)
                .append(")\n")
        }

        val portDecls =
            ports.map { "in $it" } + outputs.map { "out $it" } +
                if (selfTerminating) emptyList() else listOf("out result")
        sb.append("container ").append(name)
        // A file that loads and shows everything itself has no port, and empty brackets do not parse.
        if (portDecls.isNotEmpty()) sb.append(portDecls.joinToString(", ", "(", ")"))
        sb
            .append(" target ")
            .append(bareTarget)
            .append(" \"\"\"")
            .append(dialect)
            .append('\n')
        val linesBefore = sb.count { it == '\n' }
        val offset = codePoints(sb.toString())
        sb.append(source)
        if (!source.endsWith("\n")) sb.append('\n')
        sb.append("\"\"\"\n")

        for (p in ports) {
            of(p)
            sb
                .append("_src_")
                .append(p)
                .append(" -> ")
                .append(name)
                .append('.')
                .append(p)
                .append('\n')
        }
        for (o in outputs) {
            sb
                .append(name)
                .append('.')
                .append(o)
                .append(" -> display(")
                .append(o)
                .append(")\n")
        }
        if (!selfTerminating) {
            sb.append(name).append(".result -> display(main_result)\n")
        }
        return Result(sb.toString(), decomp.diagnostics, BarePlaces(at, interiorLoc, linesBefore, offset, tables))
    }

    /** Whether the program can call a table and its port [name]: it has no names in quotes, and some words of its own. */
    private fun isName(name: String): Boolean {
        if (name in TtrpChecks.RESERVED_PORTS) return false
        val lexer = TTRPLexer(CharStreams.fromString(name))
        lexer.removeErrorListeners()
        val parser = TTRPParser(CommonTokenStream(lexer))
        parser.removeErrorListeners()
        val word = parser.identifier()
        val whole = parser.numberOfSyntaxErrors == 0 && word.text == name && parser.currentToken.type == Token.EOF
        return whole && word.THIS() == null
    }

    private fun notWritten(
        name: String,
        at: SourceLocation,
    ): TtrpDiagnostic =
        TtrpDiagnostic(
            id = TtrpDiagnosticId.FRG_007,
            severity = Severity.ERROR,
            message = "a bare file is read as a program, and a program has no such name for a table: `$name`",
            location = at,
            suggestedAlternative = TtrpDiagnosticId.FRG_007.suggestedAlternative,
        )

    /** True if the lowered interior already terminates in a `display`/`store` leaf (C4-b-iv / C2-c-i). */
    private fun endsInSink(statements: List<org.tatrman.ttrp.ast.Statement>): Boolean {
        val lastChain =
            when (val s = statements.lastOrNull()) {
                is Assignment -> s.chain
                is ChainStmt -> s.chain
                else -> null
            }
        val terminal = (lastChain?.elements?.lastOrNull() as? OpCall)?.name
        return terminal == "display" || terminal == "store"
    }

    /** `erp.*` in the manifest → the `import erp.*` statement body (`.* ` already implied by the parser). */
    private fun importStmt(entry: String): String = if (entry.endsWith(".*")) entry else "$entry.*"

    /** Container name from the filename base (S12 analogue): `crunch.ttr.sql` → `crunch`; sanitized to an identifier. */
    fun containerName(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\').substringBefore('.')
        // Identifier letters as TTRP.g4 admits them (Latin incl. Latin-1 Supplement + Extended-A/B).
        val cleaned = base.replace(Regex("[^A-Za-z0-9_\\u00C0-\\u024F]"), "_")
        return if (cleaned.isEmpty() || cleaned.first().isDigit()) "_$cleaned" else cleaned
    }

    /** The wrapper puts the file between two of these, so a file that has one would end there. */
    private const val BLOCK_END = "\"\"\""

    private fun blockEnd(
        fileName: String,
        source: String,
        offset: Int,
    ): TtrpDiagnostic {
        val before = source.take(offset)
        val line = before.count { it == '\n' } + 1
        val column = codePoints(before.substringAfterLast('\n'))
        val start = codePoints(before)
        return TtrpDiagnostic(
            id = TtrpDiagnosticId.FRG_006,
            severity = Severity.ERROR,
            message = "a bare file has no three double quotes in a row, for they end the text of a program",
            location =
                SourceLocation(
                    fileName,
                    line,
                    column,
                    line,
                    column + BLOCK_END.length,
                    start,
                    start + BLOCK_END.length,
                ),
            suggestedAlternative = TtrpDiagnosticId.FRG_006.suggestedAlternative,
        )
    }

    private fun fileStart(
        fileName: String,
        source: String,
    ): SourceLocation = SourceLocation(fileName, 1, 0, 1, 0, 0, minOf(source.length, 1))

    private fun interiorLocation(
        fileName: String,
        source: String,
    ): SourceLocation = SourceLocation(fileName, 1, 0, 1, 0, 0, codePoints(source))

    private fun diag(
        id: TtrpDiagnosticId,
        at: SourceLocation,
    ): TtrpDiagnostic =
        TtrpDiagnostic(
            id = id,
            severity = Severity.ERROR,
            message = "a bare-fragment program needs a `[ttrp] bare-target` (and bare-shell) — no guessing (P2)",
            location = at,
            suggestedAlternative = id.suggestedAlternative,
        )
}
