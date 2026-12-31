// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.FragmentSource

/**
 * The text that a database runs as it is written, or null where the statement is made from the container's steps. Only
 * SQL is such a text: a database would answer another language with a syntax error, and only when the program runs.
 */
internal fun Container.databaseText(ofRecipe: Boolean = false): FragmentSource? {
    val text = verbatimFragment ?: return null
    if (text.tag != "sql") {
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail =
                "the text of `$label` is `${text.tag}` and its target `$target` is a database, which runs SQL only; " +
                    "a `${text.tag}` text needs a target of the type `polars`",
            island = label,
            location = location,
            suggestedAlternative = "take a target of the type `polars`, or write the text in SQL or in the flow form",
        )
    }
    // A recipe has one reading for every engine, and nobody changes its target.
    if (text.compiled && !ofRecipe) readForAnother()
    return text
}

/**
 * Stops the build: the text of this container was checked for the engine that the program names, and its target was
 * changed since. What the text may say depends on the engine, so nobody has checked it for this one.
 */
internal fun Container.readForAnother(): Nothing =
    throw TtrpEmitException(
        EmitDiagnosticId.UNSUPPORTED_NODE,
        detail =
            "the target of `$label` was changed to `$target` after its text was checked, and a text may say other " +
                "things on another engine",
        island = label,
        location = location,
        suggestedAlternative = "write `target $target` in the program and build it again",
    )
