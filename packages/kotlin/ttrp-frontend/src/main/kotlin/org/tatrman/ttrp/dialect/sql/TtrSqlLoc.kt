// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.sql

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.codePoints
import org.tatrman.ttrp.yaml.TextPlaces

/**
 * Remaps fragment-local ANTLR positions into the HOST document (C2-g: every dialect
 * span must be byte-precise in the enclosing `.ttrp`, feeding E-d provenance + C1-b
 * hover). The interior is byte-verbatim (C2-f), so the map is a straight shift by the
 * fragment start: offsets add [interior].offsetStart; the first interior line also
 * shifts columns by [interior].column.
 *
 * A fragment that YAML decoded is not verbatim in its file (an indented block, a quoted text): [places] then says
 * where each of its code points stands. Every place counts code points, so an emoji is one sign.
 */
class TtrSqlLoc internal constructor(
    private val interior: SourceLocation,
    private val places: TextPlaces?,
) {
    constructor(interior: SourceLocation) : this(interior, null)

    private fun line(localLine: Int): Int = interior.line + (localLine - 1)

    private fun col(
        localLine: Int,
        localCol: Int,
    ): Int = if (localLine == 1) interior.column + localCol else localCol

    fun of(token: Token): SourceLocation {
        places?.let { return it.span(token.startIndex, token.stopIndex + 1) }
        val startLine = token.line
        val startCol = token.charPositionInLine
        return SourceLocation(
            file = interior.file,
            line = line(startLine),
            column = col(startLine, startCol),
            endLine = line(startLine),
            endColumn = col(startLine, startCol) + codePoints(token.text ?: ""),
            offsetStart = interior.offsetStart + token.startIndex,
            offsetEnd = interior.offsetStart + token.stopIndex + 1,
        )
    }

    /** From [first] to the end of [last]. */
    fun of(
        first: Token,
        last: Token,
    ): SourceLocation {
        val end = of(last)
        return of(first).copy(endLine = end.endLine, endColumn = end.endColumn, offsetEnd = end.offsetEnd)
    }

    /** The character of [token] at [index] of its text. */
    fun within(
        token: Token,
        index: Int,
    ): SourceLocation {
        val before = token.text.take(index)
        val col = if ('\n' in before) 0 else token.charPositionInLine
        return at(
            token.line + before.count { it == '\n' },
            col + codePoints(before.substringAfterLast('\n')),
            token.startIndex + codePoints(before),
        )
    }

    /** One character at a local line/column + char index (a lexer error has no token to point at). */
    fun at(
        localLine: Int,
        localCol: Int,
        index: Int,
    ): SourceLocation =
        places?.span(index, index + 1) ?: SourceLocation(
            file = interior.file,
            line = line(localLine),
            column = col(localLine, localCol),
            endLine = line(localLine),
            endColumn = col(localLine, localCol) + 1,
            offsetStart = interior.offsetStart + index,
            offsetEnd = interior.offsetStart + index + 1,
        )

    fun of(ctx: ParserRuleContext): SourceLocation {
        val start = ctx.start ?: return interior
        val stop = ctx.stop ?: start
        places?.let { return it.span(start.startIndex, stop.stopIndex + 1) }
        return SourceLocation(
            file = interior.file,
            line = line(start.line),
            column = col(start.line, start.charPositionInLine),
            endLine = line(stop.line),
            endColumn = col(stop.line, stop.charPositionInLine) + codePoints(stop.text ?: ""),
            offsetStart = interior.offsetStart + start.startIndex,
            offsetEnd = interior.offsetStart + stop.stopIndex + 1,
        )
    }
}
