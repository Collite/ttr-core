// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.FragmentDecomposition
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RuleCell
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.Trivia
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.parser.TtrpParser

/**
 * Prints a piece in either of its two forms. What is printed is read back and compared with the tree it came from, so a
 * text that would mean something else is never returned.
 */
object PiecePrinter {
    /** The canonical TTR text of [document]. */
    fun ttr(document: TtrpDocument): String = checked(document, PieceFiles.TTR) { PieceText.write(it) }

    /** The canonical YAML of [document]. */
    fun yaml(document: TtrpDocument): String {
        val pieces = document.statements.count { isPiece(it) }
        if (pieces > 1) throw NotPrintable("the file holds $pieces pieces, and a YAML file holds one")
        return checked(document, PieceFiles.YAML) { PieceYaml.write(it) }
    }

    /** An expression, as a piece is printed with it. */
    fun expression(e: Expression): String = Spelling.expression(e)

    /** A cell of a rule set's table; `-` for one that always passes. */
    fun cell(c: RuleCell): String = Spelling.cell(c)

    private fun isPiece(s: Statement) = s is RulesDecl || s is RecipeDecl || s is WorkflowDecl

    private fun checked(
        document: TtrpDocument,
        form: String,
        write: (TtrpDocument) -> String,
    ): String {
        if (document.statements.none { isPiece(it) }) {
            throw NotPrintable("the file holds no workflow, recipe or rule set")
        }
        val text = write(document)
        val back =
            TtrpParser.parseString(
                text,
                document.location.file
                    .removeSuffix(PieceFiles.YAML)
                    .removeSuffix(PieceFiles.TTR) + form,
            )
        if (TreeShape.of(back.document) != TreeShape.of(document)) {
            throw NotPrintable("the file has something that this form cannot say")
        }
        return text
    }
}

/** A tree without its places and comments, and with the head of a file in one order: what two forms of a piece share. */
internal object TreeShape {
    fun of(document: TtrpDocument): String {
        val (head, rest) = document.statements.partition { it is org.tatrman.ttrp.ast.UsesWorld }
        val (imports, others) = rest.partition { it is org.tatrman.ttrp.ast.ImportDecl }
        return shape(head + imports + others)
    }

    private fun shape(value: Any?): String =
        when (value) {
            is List<*> -> value.joinToString(", ", "[", "]") { shape(it) }
            is Pair<*, *> -> "(${shape(value.first)}, ${shape(value.second)})"
            // Lowered again from the text it belongs to, which is compared itself.
            is FragmentDecomposition -> "lowered"
            null, is String, is Number, is Boolean, is Enum<*> -> "${value?.javaClass?.simpleName}:$value"
            else -> {
                val type = value.javaClass
                val fields =
                    type.declaredFields.filter {
                        !java.lang.reflect.Modifier
                            .isStatic(it.modifiers) &&
                            it.type != SourceLocation::class.java
                    }
                fields.joinToString(", ", "${type.name}(", ")") { f ->
                    f.isAccessible = true
                    val inner = f.get(value)
                    if (inner is List<*> && inner.any { it is Trivia }) "${f.name}=[]" else "${f.name}=${shape(inner)}"
                }
            }
        }
}
