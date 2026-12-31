// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cases

import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.events.CollectionEndEvent
import org.snakeyaml.engine.v2.events.CollectionStartEvent
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.exceptions.ReaderException
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.schema.FailsafeSchema

/** A case file that cannot be read as one, from [line] on; [piece] is the one it is for, where that could be read. */
class CaseFileException(
    val line: Int,
    val detail: String,
    val piece: CasePieceName? = null,
) : RuntimeException("line $line: $detail")

/**
 * A value of a case file. No type is taken from how it looks: `40.10`, `no`, `2026-12-30` and `007` stay the texts they are,
 * and whoever knows the type of the column reads them by it.
 */
sealed interface CaseValue {
    val line: Int

    data class Text(
        val text: String,
        /** It stood in quotes, or as a block: a text and nothing else, whatever it looks like. */
        val quoted: Boolean,
        override val line: Int,
    ) : CaseValue

    /** `null`, `~` or nothing, without quotes. */
    data class Null(
        override val line: Int,
    ) : CaseValue

    data class Items(
        val items: List<CaseValue>,
        override val line: Int,
        /** How many bytes each of [items] has in the file. Only for `cases:`. */
        internal val sizes: List<Int> = emptyList(),
    ) : CaseValue

    data class Fields(
        val fields: Map<String, CaseValue>,
        override val line: Int,
        /** The line of each name. */
        val lines: Map<String, Int> = emptyMap(),
    ) : CaseValue {
        fun lineOf(name: String): Int = lines[name] ?: line
    }
}

/**
 * Reads YAML 1.2, and with it JSON, as [CaseValue]s. (YAML 1.1 takes U+0085, U+2028 and U+2029 for ends of lines and makes a
 * blank of each in a quoted text.)
 */
internal object CaseYaml {
    private const val DEEPEST = 64

    /** Of a whole file, in characters. */
    private const val LONGEST = 64 * 1024 * 1024
    private val NOTHING = setOf("", "~", "null", "Null", "NULL")

    fun read(text: String): CaseValue {
        val settings =
            LoadSettings
                .builder()
                .setSchema(FailsafeSchema())
                .setCodePointLimit(LONGEST)
                .setBufferSize(text.length + 1)
                .build()
        val root =
            try {
                // Events first: what is nested deeper than anybody writes would exhaust the stack of the next line.
                var depth = 0
                for (event in Parse(settings).parseString(text)) {
                    if (event is CollectionStartEvent && ++depth > DEEPEST) {
                        val line = event.startMark.map { it.line + 1 }.orElse(1)
                        throw CaseFileException(line, "it is nested too deep: $DEEPEST levels are the most")
                    }
                    if (event is CollectionEndEvent) depth--
                }
                Compose(settings).composeString(text).orElseThrow { CaseFileException(1, "the file is empty") }
            } catch (e: MarkedYamlEngineException) {
                val line =
                    e.problemMark
                        .or { e.contextMark }
                        .map { it.line + 1 }
                        .orElse(1)
                throw CaseFileException(line, "it is no YAML: ${e.problem ?: e.message}")
            } catch (e: ReaderException) {
                val at = text.offsetByCodePoints(0, e.position.coerceIn(0, text.codePointCount(0, text.length)))
                val code = "%04X".format(e.codePoint)
                throw CaseFileException(
                    text.take(at).count { it == '\n' } + 1,
                    "it has the character U+$code, which YAML does not take as it is; " +
                        "write it as `\\u${code.lowercase()}` in double quotes",
                )
            } catch (e: YamlEngineException) {
                throw CaseFileException(1, "it is no YAML: ${e.message}")
            }
        return Reader(text).value(root, top = true)
    }

    private class Reader(
        private val text: String,
    ) {
        private val ascii = text.all { it.code < 0x80 }

        fun value(
            n: Node,
            top: Boolean = false,
            measured: Boolean = false,
        ): CaseValue {
            if (n.anchor.isPresent) {
                throw CaseFileException(line(n), "an anchor (`&`) has no place in a case: write it out")
            }
            val line = line(n)
            return when (n) {
                is ScalarNode -> {
                    val bare = n.scalarStyle == ScalarStyle.PLAIN
                    // Where nothing stands after the name, the parser itself gives the tag of null.
                    if (!bare || n.value.isNotEmpty() || n.tag != Tag.NULL) plain(n, Tag.STR)
                    if (bare && n.value in NOTHING) CaseValue.Null(line) else CaseValue.Text(n.value, !bare, line)
                }
                is SequenceNode -> {
                    plain(n, Tag.SEQ)
                    CaseValue.Items(n.value.map { value(it) }, line, if (measured) sizes(n.value) else emptyList())
                }
                is MappingNode -> {
                    plain(n, Tag.MAP)
                    val fields = LinkedHashMap<String, CaseValue>()
                    val lines = HashMap<String, Int>()
                    for (t in n.value) {
                        val key = (value(t.keyNode) as? CaseValue.Text)?.text
                        key ?: throw CaseFileException(line(t.keyNode), "a name is a text")
                        val said = value(t.valueNode, measured = top && key == "cases")
                        if (fields.put(key, said) != null) {
                            throw CaseFileException(line(t.keyNode), "`$key:` is written twice")
                        }
                        lines[key] = line(t.keyNode)
                    }
                    CaseValue.Fields(fields, line, lines)
                }
                else -> throw CaseFileException(line, "it is no YAML that a case can have")
            }
        }

        private fun plain(
            n: Node,
            tag: Tag,
        ) {
            if (n.tag != tag) throw CaseFileException(line(n), "a tag (`${n.tag}`) has no place in a case")
        }

        private fun line(n: Node): Int = n.startMark.map { it.line + 1 }.orElse(1)

        /** The bytes of each of [all] as it stands in the file. A mark counts characters, and a string may have two for one. */
        private fun sizes(all: List<Node>): List<Int> {
            // They follow one another, so the file is gone through once.
            var characters = 0
            var at = 0

            fun place(mark: Int): Int {
                at = if (ascii) mark else text.offsetByCodePoints(at, mark - characters)
                characters = mark
                return at
            }
            return all.map { n ->
                val from = n.startMark.map { it.index }.orElse(0)
                val to = n.endMark.map { it.index }.orElse(from)
                val (start, end) = place(from) to place(to)
                if (ascii) end - start else text.substring(start, end).toByteArray().size
            }
        }
    }
}
