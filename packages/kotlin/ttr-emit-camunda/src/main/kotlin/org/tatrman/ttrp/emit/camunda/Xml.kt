// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.camunda

internal const val BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL"

/** Small deterministic XML writer. No ambient clock, random ids or target SDK. */
internal data class Xml(
    val tag: String,
    val attrs: Map<String, String> = emptyMap(),
    val children: List<Xml> = emptyList(),
    val text: String? = null,
) {
    fun write(indent: String = ""): String =
        buildString {
            fun escape(s: String) =
                s
                    .replace(
                        "&",
                        "&amp;",
                    ).replace(
                        "<",
                        "&lt;",
                    ).replace(">", "&gt;")
                    .replace("\"", "&quot;")
                    .replace("\r", "&#13;")
                    .replace("\n", "&#10;")
            append(indent).append('<').append(tag)
            attrs.toSortedMap().forEach { (k, v) ->
                append(' ')
                    .append(k)
                    .append("=\"")
                    .append(escape(v))
                    .append('"')
            }
            if (children.isEmpty() && text == null) {
                append(" />\n")
            } else {
                append('>')
                if (text != null) append(escape(text))
                if (children.isNotEmpty()) {
                    append('\n')
                    children.forEach { append(it.write("$indent  ")) }
                    append(indent)
                }
                append("</").append(tag).append(">\n")
            }
        }
}
