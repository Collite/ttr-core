// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.source

import org.tatrman.ttr.parser.model.*

/** The column-value shapes accepted by the loader, shared with the physical inverse. */
internal fun inlineColumnEntries(value: BindingColumnObject): Map<String, PropertyValue> =
    when (val target = value.obj.entries["target"]) {
        null -> value.obj.entries
        is PropertyValue.ObjectValue -> target.entries
        else -> mapOf("column" to target)
    }

/** The column of a target that is no name. No column has it, so the attribute does not get that of its own name. */
internal const val NO_NAME = "<no name>"

private const val PART = "[a-zA-Z_\\u00C0-\\u024F][a-zA-Z0-9_\\u00C0-\\u024F]*"
private val NAME = Regex("$PART(?:\\.$PART)*")

/**
 * The name that a binding's target [value] is, the same one in quotes and without them; null for what is no name as the
 * grammar has it. This is the one place that reads it.
 */
internal fun targetName(value: PropertyValue?): String? =
    when (value) {
        is PropertyValue.IdValue -> value.ref.path
        is PropertyValue.StringValue -> value.raw.takeIf(NAME::matches)
        is PropertyValue.TripleStringValue -> value.raw.takeIf(NAME::matches)
        else -> null
    }
