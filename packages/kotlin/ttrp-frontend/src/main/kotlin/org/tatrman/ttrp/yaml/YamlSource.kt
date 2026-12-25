// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.ttr.yaml.CanonicalYamlException
import org.tatrman.ttr.yaml.YamlData
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.ConceptForm
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.parser.TtrpWalker
import org.tatrman.ttrp.parser.generated.TTRPParser

/** One entry of a map or one item of a list; [key] is empty for an item. */
internal class Field(
    val path: String,
    val key: String,
    val value: JsonElement,
)

/**
 * A YAML document and what every reader of it needs: the place of each value, the texts in it read by the rules of the
 * grammar, and the findings.
 */
internal class YamlSource(
    source: String,
    val fileName: String,
) {
    val file = FileText(fileName, source)
    val diagnostics = mutableListOf<TtrpDiagnostic>()
    val conceptForms = mutableListOf<ConceptForm>()

    /** Null when the text is no YAML this reader takes; the finding says why. */
    private val data: YamlData? =
        try {
            YamlData.read(source, fileName)
        } catch (e: CanonicalYamlException) {
            val line = e.line - 1
            val before = file.points.indices.filter { file.points[it] == '\n'.code }
            val offset = (if (line == 0) 0 else before.getOrElse(line - 1) { file.points.size - 1 } + 1) + e.column - 1
            val detail = if ("another document" in e.detail) "a second document; a YAML file holds one" else e.detail
            wrong(detail, file.span(offset.coerceIn(0, file.points.size), offset + 1))
            null
        }

    val root: Field? = data?.let { Field("", "", it.value) }?.takeIf { untagged() && whole(it) }

    fun wrong(
        message: String,
        at: SourceLocation,
    ) {
        diagnostics += TtrpDiagnostic(TtrpDiagnosticId.PRS_001, Severity.ERROR, message, at)
    }

    /** YAML gives a tagged value (`!!str 5`) the type of its tag, so a tag is looked for in the text. */
    private fun untagged(): Boolean {
        val paths = data!!.paths
        val tagged =
            paths
                .flatMap {
                    listOf(
                        valueAt(it),
                        keyAt(it),
                    )
                }.filter { file.points.getOrNull(it.offsetStart) == '!'.code }
        tagged.distinct().forEach { wrong("a tag has no place in a piece; write the value alone", it) }
        return tagged.isEmpty()
    }

    /** An escape can write one half of a character that takes two (`D800`); no file and no `.ttrp` can hold it. */
    private fun whole(f: Field): Boolean {
        val found = mutableListOf<SourceLocation>()

        fun isHalf(text: String) = text.codePoints().anyMatch { it in 0xD800..0xDFFF }

        fun walk(f: Field) {
            if (isHalf(f.key)) found += atKey(f)
            when (val v = f.value) {
                is JsonObject -> entries(f).forEach { walk(it) }
                is JsonArray -> items(f).forEach { walk(it) }
                is JsonPrimitive -> if (isHalf(v.content)) found += at(f)
            }
        }
        walk(f)
        found.forEach { wrong("half a character, which no file can hold", it) }
        return found.isEmpty()
    }

    // ---- places --------------------------------------------------------------------------

    private fun valueAt(path: String): SourceLocation =
        data!!.source(path).let { file.span(it.offsetStart, it.offsetEnd) }

    private fun keyAt(path: String): SourceLocation =
        data!!.source(path, key = true).let { file.span(it.offsetStart, it.offsetEnd) }

    /** The value of [f]; for an item of a list, the item. */
    fun at(f: Field): SourceLocation = valueAt(f.path)

    fun atKey(f: Field): SourceLocation = keyAt(f.path)

    /** From the first of [fields], its key included, to the end of the last. */
    fun cover(fields: List<Field>): SourceLocation {
        val spans = fields.flatMap { listOf(if (it.key.isEmpty()) at(it) else atKey(it), at(it)) }
        return file.span(spans.minOf { it.offsetStart }, spans.maxOf { it.offsetEnd })
    }

    fun cover(field: Field): SourceLocation = cover(listOf(field))

    // ---- structure -----------------------------------------------------------------------

    fun entries(f: Field): List<Field> =
        when (val v = f.value) {
            is JsonObject -> v.map { (k, x) -> Field("${f.path}/${k.replace("~", "~0").replace("/", "~1")}", k, x) }
            else -> emptyList<Field>().also { wrong("${named(f)} is a map of names and values", at(f)) }
        }

    fun items(f: Field): List<Field> =
        when (val v = f.value) {
            is JsonArray -> v.mapIndexed { i, x -> Field("${f.path}/$i", "", x) }
            else -> emptyList<Field>().also { wrong("${named(f)} is a list; write each item after a `-`", at(f)) }
        }

    /** A list that says nothing when it is empty; leaving the key out says the same. */
    fun someItems(f: Field): List<Field> =
        items(f).also { if (f.value == JsonArray(emptyList())) wrong("${named(f)} is empty; leave it out", at(f)) }

    fun someEntries(f: Field): List<Field> =
        entries(f).also { if (f.value == JsonObject(emptyMap())) wrong("${named(f)} is empty; leave it out", at(f)) }

    fun named(f: Field): String = if (f.key.isEmpty()) "this item" else "`${f.key}`"

    // ---- texts ---------------------------------------------------------------------------

    /** The text a `.ttrp` writes between double quotes, which have no escapes there. */
    fun string(f: Field): String? {
        val text = (f.value as? JsonPrimitive)?.takeIf { it.isString }?.content
        return when {
            text == null -> null.also { wrong("${named(f)} is a text; write it in quotes", at(f)) }
            text.any { it == '"' || it == '\n' || it == '\r' } ->
                null.also { wrong("${named(f)} is one line without a double quote, as in TTR", at(f)) }
            else -> text
        }
    }

    /** The interior of a tagged text; three quotes, or one at its end, would close it in a `.ttrp`. */
    fun block(f: Field): Pair<String, TextPlaces>? {
        val text = (f.value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text == null) return null.also { wrong("${named(f)} is a text; write it as a block after `|`", at(f)) }
        val at = at(f)
        if (file.points[at.offsetStart] != '|'.code && file.breaks(at.offsetStart, at.offsetEnd) > 0) {
            return null.also { wrong("YAML joins the lines of ${named(f)} here; write it after `|`", at) }
        }
        if (TAG_END in text || text.endsWith('"')) {
            return null.also {
                wrong(
                    "${named(f)} holds no `\"\"\"` and does not end in a double quote, as in TTR",
                    at(f),
                )
            }
        }
        return text to TextPlaces.of(file, at(f).offsetStart, text)
    }

    /**
     * A value written in TTR's own spelling. YAML reads some texts as a number, a boolean or a null; where TTR spells
     * the same thing the same way they stand for it, and any other is refused rather than guessed.
     */
    fun spelling(f: Field): String? {
        val v = f.value
        if (v is JsonPrimitive && v.isString) return v.content
        if (v !is JsonPrimitive) return null.also { wrong("${named(f)} is one text", at(f)) }
        val at = at(f)
        val written = String(file.points, at.offsetStart, at.offsetEnd - at.offsetStart)
        if (LITERAL.matches(written)) return written
        val what = if (v == JsonNull) "nothing" else "`${v.content}`"
        wrong(
            if (written.isBlank() || f.key.isNotEmpty() && written == f.key) {
                "${named(f)} has no value"
            } else {
                "YAML reads `$written` as $what; write what you mean in quotes"
            },
            at,
        )
        return null
    }

    /** A word the grammar lists, such as `now` or `exclusive`, a flag or a number. */
    fun word(f: Field): Name? = spelling(f)?.let { Name(it, at(f)) }

    fun flag(f: Field): Boolean? =
        when (spelling(f) ?: return null) {
            "true" -> true
            "false" -> false
            else -> null.also { wrong("${named(f)} is `true` or `false`", at(f)) }
        }

    fun <C, T> parse(
        f: Field,
        inRules: Boolean = false,
        rule: (TTRPParser) -> C,
        build: TtrpWalker.(C) -> T?,
    ): T? = spelling(f)?.let { read(it, TextPlaces.of(file, at(f).offsetStart, it), inRules, rule, build) }

    /** The key of [f] without the word before its name. */
    fun <C, T> parseKey(
        f: Field,
        word: String = "",
        rule: (TTRPParser) -> C,
        build: TtrpWalker.(C) -> T?,
    ): T? {
        val skip = if (word.isEmpty()) 0 else word.length + 1
        val places = TextPlaces.of(file, atKey(f).offsetStart, f.key).drop(skip)
        return read(f.key.drop(skip), places, false, rule, build)
    }

    private fun <C, T> read(
        text: String,
        places: TextPlaces,
        inRules: Boolean,
        rule: (TTRPParser) -> C,
        build: TtrpWalker.(C) -> T?,
    ): T? {
        val result = TtrpParser.readText(text, fileName, places, inRules, rule, build)
        diagnostics += result.diagnostics
        conceptForms += result.conceptForms
        return result.value
    }

    fun name(f: Field): Name? = parse(f, rule = { it.identifier() }) { stepName(it) }

    fun names(f: Field): List<Name> = someItems(f).mapNotNull { name(it) }

    fun keyName(
        f: Field,
        word: String = "",
    ): Name? = parseKey(f, word, { it.identifier() }) { stepName(it) }

    /** A text that does not parse has been reported; `null` stands in, as it does for a broken `.ttrp` expression. */
    fun expression(
        f: Field,
        inRules: Boolean = false,
    ): Expression = parse(f, inRules, { it.expr() }) { foldExpr(it) } ?: Literal(LiteralValue.Null, at(f))

    private companion object {
        const val TAG_END = "\"\"\""
        val LITERAL = Regex("""-?([0-9]+(\.[0-9]*)?|\.[0-9]+)|true|false|null""")
    }
}

/** A map that is one block of a piece: every key is read or reported. */
internal class YamlMap(
    val source: YamlSource,
    val field: Field,
    val block: YamlBlock,
) {
    val fields: List<Field> = source.entries(field)
    private val open = fields.toMutableList()
    private val taken = mutableListOf<Field>()

    fun take(word: String): Field? {
        check(word in block.words) { "$word is no key of $block" }
        return open.firstOrNull { it.key == word }?.also { claim(it) }
    }

    /** The entries whose key is [word] and a name, in the order they stand. */
    fun takeNamed(word: String): List<Field> {
        check(word in block.named) { "$word is no key of $block" }
        return open.filter { isNamed(it, word) }.onEach { claim(it) }
    }

    fun need(word: String): Field? =
        take(word).also { if (it == null) source.wrong("${block.title} has no `$word`", start()) }

    private fun claim(f: Field) {
        open -= f
        taken += f
    }

    /** The place of the entries read since [from] entries had been read; null when there are none. */
    fun coverSince(from: Int): SourceLocation? = taken.drop(from).takeIf { it.isNotEmpty() }?.let { source.cover(it) }

    val takenCount: Int get() = taken.size

    private fun start(): SourceLocation = if (field.key.isEmpty()) source.at(field) else source.atKey(field)

    /** Reports what nothing has read: a key this block does not have, or one that does not go with the others. */
    fun close() {
        for (f in open) {
            val known = f.key in block.words || block.named.any { isNamed(f, it) }
            source.wrong(
                if (known) {
                    "`${f.key}` does not go with the other keys here"
                } else {
                    "`${f.key}` is no key of ${block.title}, which has ${block.spelled}"
                },
                source.atKey(f),
            )
        }
    }

    companion object {
        fun isNamed(
            f: Field,
            word: String,
        ): Boolean = f.key.startsWith("$word ") && f.key.length > word.length + 1 && f.key[word.length + 1] != ' '
    }
}
