// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.misc.Interval
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.FragmentDecomposition
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.dialect.RejectTable
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.parser.generated.TTRSqlLexer
import org.tatrman.ttrp.parser.generated.TTRSqlParser

/**
 * The TTR-SQL fragment front door (T6.1.7). Peeled `"""sql` interior + host offset →
 * canonical AST + host-mapped diagnostics. A curated reject (T6.1.1 table) is named
 * BEFORE any bare syntax error (C2-g); a clean parse decomposes clause-wise (C2-a-β)
 * and runs the S15 ordered-LIMIT check (`TTRP-SQL-014`). The interior is never rewritten
 * (C2-f) — this parse is derived from the verbatim `sourceText`.
 */
object TtrSql {
    val rejectTable: RejectTable = RejectTable.load("/rejects/ttr-sql.rejects.toml")

    /**
     * [compiled]: what runs is made from the graph of this text (a recipe's statement, a Polars script) and not the
     * text as it is written (a program's on a database). What the graph does not hold is refused then: a `GROUP BY` or
     * `ORDER BY` item that is no column, `NULLS FIRST` and `OFFSET`.
     *
     * [ofProgram]: this [compiled] text is a program's. Its grouped SELECT gives out no key that it does not name, and
     * a sort keeps the table that its key names. A recipe's rows have such a key too, and its sort goes by the name.
     */
    fun decompose(
        sourceText: String,
        interior: SourceLocation,
        outPort: String?,
        schemas: Map<String, List<String>> = emptyMap(),
        loc: TtrSqlLoc = TtrSqlLoc(interior),
        compiled: Boolean = false,
        ofProgram: Boolean = false,
    ): FragmentDecomposition {
        val diags = mutableListOf<TtrpDiagnostic>()

        val lexer = TTRSqlLexer(CharStreams.fromString(sourceText))
        lexer.removeErrorListeners()
        // A character the lexer cannot read used to be DROPPED silently — `:tolerance` read as a column
        // `tolerance`. It is now the generic reject at its position (AU-core-P0).
        var lexError: SourceLocation? = null
        lexer.addErrorListener(
            object : BaseErrorListener() {
                override fun syntaxError(
                    r: Recognizer<*, *>?,
                    sym: Any?,
                    line: Int,
                    col: Int,
                    msg: String,
                    e: RecognitionException?,
                ) {
                    val index = (e as? org.antlr.v4.runtime.LexerNoViableAltException)?.startIndex ?: 0
                    if (lexError == null) lexError = loc.at(line, col, index)
                }
            },
        )
        val tokenStream = CommonTokenStream(lexer)
        tokenStream.fill()
        val defaultTokens = tokenStream.tokens.filter { it.channel == Token.DEFAULT_CHANNEL }

        // 1) Curated reject scan (named grammar rejects) — one primary diagnostic, wins over syntax noise.
        val reject = TtrSqlRejectScanner(rejectTable, loc).scan(defaultTokens)
        if (reject != null) return FragmentDecomposition(emptyList(), listOf(reject), emptyList())

        lexError?.let {
            return FragmentDecomposition(emptyList(), listOf(TtrSqlRejectScanner.generic(rejectTable, it)), emptyList())
        }

        elsewhere(tokenStream.tokens, loc, asWritten = !compiled)?.let { (id, at) ->
            return FragmentDecomposition(emptyList(), listOf(reject(id, at)), emptyList())
        }

        // 2) Parse.
        val parser = TTRSqlParser(tokenStream)
        parser.removeErrorListeners()
        var syntaxError: SourceLocation? = null
        parser.addErrorListener(
            object : BaseErrorListener() {
                override fun syntaxError(
                    r: Recognizer<*, *>?,
                    sym: Any?,
                    line: Int,
                    col: Int,
                    msg: String,
                    e: RecognitionException?,
                ) {
                    if (syntaxError == null) {
                        syntaxError = (sym as? Token)?.let { loc.of(it) } ?: interior
                    }
                }
            },
        )
        val tree = parser.fragmentProgram()
        if (syntaxError != null) {
            return FragmentDecomposition(
                emptyList(),
                listOf(TtrSqlRejectScanner.generic(rejectTable, syntaxError!!)),
                emptyList(),
            )
        }

        // 3) Decompose.
        val result = TtrSqlDecomposer(loc, TtrpParser.catalog, schemas, compiled, ofProgram).decompose(tree, outPort)
        diags += orderedLimitCheck(result.statements)
        if (compiled) result.lost.mapTo(diags) { (id, at) -> reject(id, at) }
        val readOtherwise = if (compiled) emptyList() else DatabaseReading(loc, ::reject).of(tree, defaultTokens)
        return FragmentDecomposition(
            result.statements,
            diags,
            result.derivedInPorts.keys.toList(),
            refOperands = result.refOperands,
            compiled = compiled,
            inPortPlaces = result.derivedInPorts,
            readOtherwise = readOtherwise,
        )
    }

    /**
     * The first place where a database cuts the text into other words than our lexer: it counts comments inside
     * comments, takes a no-break space for a letter of a name, and `1e5` for one number. The first two matter only
     * where the database gets the text [asWritten]. A zero character ends a text for the drivers of a database.
     */
    private fun elsewhere(
        tokens: List<Token>,
        loc: TtrSqlLoc,
        asWritten: Boolean,
    ): Pair<TtrpDiagnosticId, SourceLocation>? {
        val words = tokens.filter { it.type != Token.EOF }
        for ((i, word) in words.withIndex()) {
            val zero = word.text.indexOf('\u0000')
            if (zero >= 0) return TtrpDiagnosticId.SQL_015 to loc.within(word, zero)
            val inner = if (asWritten && word.type == TTRSqlLexer.BLOCK_COMMENT) word.text.indexOf("/*", 2) else -1
            if (inner >= 0) return TtrpDiagnosticId.SQL_025 to loc.within(word, inner)
            val next = words.getOrNull(i + 1) ?: break
            val adjacent = next.startIndex == word.stopIndex + 1
            if (asWritten && !adjacent) {
                val space = word.inputStream.getText(Interval.of(word.stopIndex + 1, next.startIndex - 1))
                if (space.any { it in NO_BREAK }) return TtrpDiagnosticId.SQL_026 to loc.of(next)
            }
            if (adjacent && word.type == TTRSqlLexer.NUMBER && next.text.first().let { it == '_' || it.isLetter() }) {
                return TtrpDiagnosticId.SQL_027 to loc.of(word, next)
            }
        }
        return null
    }

    /** U+00A0 and U+FEFF. */
    private const val NO_BREAK = "\u00A0\uFEFF"

    private fun reject(
        id: TtrpDiagnosticId,
        at: SourceLocation,
    ): TtrpDiagnostic {
        val entry = rejectTable.entry(id.id)
        return TtrpDiagnostic(
            id = id,
            severity = Severity.ERROR,
            message = entry.message,
            location = at,
            suggestedAlternative = entry.suggest,
        )
    }

    /**
     * S15 → `TTRP-SQL-014`: a `limit` with no `sort` governing its chain is non-deterministic.
     * A graph-level check on the decomposed statements (surface-independent — the pandas
     * dialect reuses it). Within one chain a `sort` before the `limit` satisfies it.
     */
    private fun orderedLimitCheck(statements: List<Statement>): List<TtrpDiagnostic> {
        val out = mutableListOf<TtrpDiagnostic>()

        fun scan(chain: Chain) {
            var sawSort = false
            for (elem in chain.elements) {
                if (elem is OpCall && elem.name == "sort") sawSort = true
                if (elem is OpCall && elem.name == "limit" && !sawSort) {
                    out += reject(TtrpDiagnosticId.SQL_014, elem.location)
                }
            }
        }
        for (s in statements) {
            when (s) {
                is org.tatrman.ttrp.ast.Assignment -> scan(s.chain)
                is org.tatrman.ttrp.ast.ChainStmt -> scan(s.chain)
                else -> Unit
            }
        }
        return out
    }
}
