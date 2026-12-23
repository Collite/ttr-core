// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.parser.serialization

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.Token
import org.tatrman.ttr.parser.TtrStrings
import org.tatrman.ttr.parser.generated.TTRLexer
import org.tatrman.ttr.parser.generated.TTRParser

/**
 * Grammar 0.23 — the key of an entry inside an automation object, as text. A key the grammar reads bare
 * (`department`, `text`, `0`) is written bare, any other one (`Content-Type`, a reserved word) as a string.
 */
object AutoKeys {
    private val plain = Regex("""[\p{L}_0-9.+-]+""")

    fun render(key: String): String = if (isBare(key)) key else TtrStrings.encode(key)

    private fun isBare(key: String): Boolean {
        if (!plain.matches(key)) return false
        val lexer = TTRLexer(CharStreams.fromString(key)).apply { removeErrorListeners() }
        val parser = TTRParser(CommonTokenStream(lexer)).apply { removeErrorListeners() }
        val read = parser.autoObjectKey()
        return parser.numberOfSyntaxErrors == 0 && parser.currentToken.type == Token.EOF && read.text == key
    }
}
