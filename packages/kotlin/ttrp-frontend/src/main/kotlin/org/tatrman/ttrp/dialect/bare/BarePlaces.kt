// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.bare

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic

/**
 * Where the parts of a [WrapperSynthesizer] program stand in the bare file that it was made for. The author has the file
 * alone, so each finding gets a place there: the file's text its own, a line of the wrapper the table that it speaks of,
 * and the rest the file's beginning.
 */
class BarePlaces internal constructor(
    private val start: SourceLocation,
    private val text: SourceLocation,
    /** The lines and the signs of the wrapper before the text. */
    private val linesBefore: Int,
    private val offset: Int,
    /** By its line in the wrapper the place of a table. */
    private val tables: Map<Int, SourceLocation>,
) {
    /** [diagnostics] with their places in the file. What is said of the wrapper and of the file is said once. */
    fun of(diagnostics: List<TtrpDiagnostic>): List<TtrpDiagnostic> =
        diagnostics.map { it.copy(location = of(it.location)) }.distinct()

    private fun of(at: SourceLocation): SourceLocation =
        when {
            at.file != start.file -> at
            at.offsetStart in offset..(offset + text.offsetEnd) ->
                at.copy(
                    line = at.line - linesBefore,
                    endLine = at.endLine - linesBefore,
                    offsetStart = at.offsetStart - offset,
                    offsetEnd = minOf(at.offsetEnd - offset, text.offsetEnd),
                )
            else -> tables[at.line] ?: start
        }
}
