// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cases

import java.time.Instant
import java.time.format.DateTimeParseException

/** A piece as a case file names it: `workflow`, `recipe` or `llm_call`, and its name. */
data class CasePieceName(
    val kind: String,
    val name: String,
) {
    override fun toString() = "$kind `$name`"
}

/** One recorded run of a recipe or a workflow: what was asked, what every step was answered, and what has to come of it. */
class RunCase internal constructor(
    val name: String,
    val line: Int,
    /** What the piece was approved on when the case was made; null when the case does not say it. */
    val fingerprint: CaseValue.Text?,
    val request: CaseValue.Fields,
    /** The time of the run. */
    val asOf: Instant,
    /** By the path of the step. */
    val responses: CaseValue.Fields,
    val result: CaseValue.Fields,
    /** The paths of the steps whose outcome a person wrote. */
    val written: List<CaseValue.Text>,
)

/** One text of the golden set of an LLM call, and the answer that is expected, a row for each record of it. */
class LlmCase internal constructor(
    val name: String,
    val line: Int,
    val text: CaseValue.Text,
    /** The other parameters of the call. */
    val parameters: Map<String, CaseValue>,
    val rows: List<CaseValue.Fields>,
    private val fields: CaseValue.Fields,
) {
    internal fun lineOfParameter(name: String): Int =
        (fields.fields["parameters"] as? CaseValue.Fields)?.lineOf(name) ?: line
}

/**
 * The golden cases of one piece, a file of YAML or JSON in `tests/` beside the text that defines the piece:
 *
 * ```yaml
 * piece: { kind: workflow, name: release_blocked_order }
 * cases:
 *   - name: the comment asks to wait
 *     request: { … }
 *     asOf: "2026-12-30T08:00:00Z"
 *     responses: { … }
 *     result: { … }
 * ```
 *
 * A case is what the service answers for a run of the piece, with a name. The service runs the cases; here they are read.
 */
sealed class CaseFile(
    val piece: CasePieceName,
    val line: Int,
) {
    class Runs internal constructor(
        piece: CasePieceName,
        line: Int,
        val cases: List<RunCase>,
    ) : CaseFile(piece, line)

    class GoldenSet internal constructor(
        piece: CasePieceName,
        line: Int,
        val cases: List<LlmCase>,
    ) : CaseFile(piece, line)

    companion object {
        const val RECIPE = "recipe"
        const val WORKFLOW = "workflow"
        const val LLM_CALL = "llm_call"

        /** What an expected result may name, and how a run may have ended. */
        private val RESULT =
            listOf("status", "returned", "decisions", "refused", "effects", "rounds", "failure").toTypedArray()
        private val STATUS = listOf("done", "partial", "failed")

        /** The most bytes of one case. */
        const val MAX_BYTES = 1024 * 1024

        /** `piece:` at the head of the file, or as the first name in braces: also of a file that cannot be read whole. */
        private val HEAD =
            Regex(
                "^\\x{FEFF}?[\"']?piece[\"']?\\s*:|\\A\\x{FEFF}?(?:\\s|#.*\\R|---)*+\\{\\s*[\"']?piece[\"']?\\s*:",
                RegexOption.MULTILINE,
            )

        /** Whether [text] is, or tries to be, a case file. A file that begins with `rules:` is a rule set's. */
        fun isCase(text: String): Boolean = HEAD.containsMatchIn(text)

        /** Null when [text] is no case file. */
        fun parse(text: String): CaseFile? {
            if (!isCase(text)) return null
            val root = CaseYaml.read(text) as? CaseValue.Fields ?: throw CaseFileException(1, "the file is a mapping")
            val head = root.fields["piece"] ?: return null
            val piece = piece(head, setOf("kind", "name"))
            return try {
                root.only("the file", "piece", "cases")
                val cases = root.fields["cases"] ?: throw CaseFileException(root.line, "the file has no `cases:`")
                if (cases !is CaseValue.Items) throw CaseFileException(root.lineOf("cases"), "`cases:` is a list")
                if (cases.items.isEmpty()) throw CaseFileException(root.lineOf("cases"), "there is no case in it")
                cases.sizes.forEachIndexed { i, size ->
                    if (size > MAX_BYTES) {
                        throw CaseFileException(
                            cases.items[i].line,
                            "the case has $size bytes, and $MAX_BYTES are the most",
                        )
                    }
                }
                if (piece.kind == LLM_CALL) {
                    val all = cases.items.map(::question)
                    once(all.map { it.name to it.line })
                    GoldenSet(piece, head.line, all)
                } else {
                    val all = cases.items.map { run(it, piece) }
                    once(all.map { it.name to it.line })
                    Runs(piece, head.line, all)
                }
            } catch (e: CaseFileException) {
                throw CaseFileException(e.line, e.detail, piece)
            }
        }

        private fun once(names: List<Pair<String, Int>>) {
            names.groupBy { it.first }.values.firstOrNull { it.size > 1 }?.let { (_, second) ->
                throw CaseFileException(second.second, "two cases are named `${second.first}`")
            }
        }

        private fun piece(
            v: CaseValue,
            allowed: Set<String>,
        ): CasePieceName {
            val said = "`piece:` is `{ kind: <kind>, name: <name> }`"
            if (v !is CaseValue.Fields) throw CaseFileException(v.line, said)
            v.only("`piece:`", *allowed.toTypedArray())
            val (kind, name) =
                listOf("kind", "name").map {
                    (v.fields[it] as? CaseValue.Text)?.text ?: throw CaseFileException(v.lineOf(it), said)
                }
            return when (kind) {
                RECIPE, WORKFLOW, LLM_CALL -> CasePieceName(kind, name)
                "rule_set" ->
                    throw CaseFileException(
                        v.lineOf("kind"),
                        "the cases of a rule set are in a file that begins with `rules:`",
                    )
                else ->
                    throw CaseFileException(
                        v.lineOf("kind"),
                        "`$kind` has no cases: the kind is `$RECIPE`, `$WORKFLOW` or `$LLM_CALL`",
                    )
            }
        }

        private fun run(
            v: CaseValue,
            piece: CasePieceName,
        ): RunCase {
            val c = case(v, "name", "piece", "request", "asOf", "responses", "result", "written")
            val own = c.fields["piece"]
            if (own != null) {
                val named = piece(own, setOf("kind", "name", "fingerprint"))
                if (named != piece) {
                    throw CaseFileException(own.line, "the case is one of the $named, and the file is for the $piece")
                }
            }
            val asOf = c.text("asOf", "the time of the run, as `2026-12-30T08:00:00Z`")
            return RunCase(
                name(c),
                v.line,
                (own as? CaseValue.Fields)?.fields?.get("fingerprint") as? CaseValue.Text,
                c.mapping("request"),
                try {
                    Instant.parse(asOf.text)
                } catch (_: DateTimeParseException) {
                    throw CaseFileException(asOf.line, "`asOf:` is the time of the run, as `2026-12-30T08:00:00Z`")
                },
                c.mapping("responses"),
                expected(c.mapping("result")),
                c.fields["written"]?.let(::steps).orEmpty(),
            )
        }

        /** A name that no result has would be an expectation that nobody looks at. */
        private fun expected(result: CaseValue.Fields): CaseValue.Fields {
            result.only("`result:`", *RESULT)
            val status = result.fields["status"]
            if ((status as? CaseValue.Text)?.text !in STATUS) {
                val how = STATUS.joinToString { "`$it`" }
                throw CaseFileException(result.lineOf("status"), "`result:` has `status:`, one of $how")
            }
            return result
        }

        private fun steps(v: CaseValue): List<CaseValue.Text> {
            val said = "`written:` is a list of steps"
            val all = v as? CaseValue.Items ?: throw CaseFileException(v.line, said)
            return all.items.map { it as? CaseValue.Text ?: throw CaseFileException(it.line, said) }
        }

        private fun question(v: CaseValue): LlmCase {
            val c = case(v, "name", "text", "parameters", "result")
            val result = c.mapping("result")
            result.only("`result:`", "rows")
            return LlmCase(
                name(c),
                v.line,
                c.text("text", "the text that is asked about"),
                if ("parameters" in c.fields) c.mapping("parameters").fields else emptyMap(),
                rows(result, "`result:`"),
                c,
            )
        }

        private fun case(
            v: CaseValue,
            vararg names: String,
        ): CaseValue.Fields {
            if (v !is CaseValue.Fields) throw CaseFileException(v.line, "a case is a mapping")
            v.only("a case", *names)
            return v
        }

        private fun name(c: CaseValue.Fields): String = c.text("name", "what the case shows").text

        private fun CaseValue.Fields.text(
            name: String,
            what: String,
        ): CaseValue.Text =
            fields[name] as? CaseValue.Text ?: throw CaseFileException(lineOf(name), "a case has a `$name:`, $what")

        private fun CaseValue.Fields.mapping(name: String): CaseValue.Fields {
            val value = fields[name] ?: throw CaseFileException(line, "a case has a `$name:`")
            return value as? CaseValue.Fields ?: throw CaseFileException(lineOf(name), "`$name:` is a mapping")
        }

        /** The `rows:` of [of], which [what] names. */
        internal fun rows(
            of: CaseValue.Fields,
            what: String,
        ): List<CaseValue.Fields> =
            rows(of.fields["rows"] ?: throw CaseFileException(of.line, "$what has `rows:`"), what)

        internal fun rows(
            value: CaseValue,
            what: String,
        ): List<CaseValue.Fields> {
            if (value !is CaseValue.Items) throw CaseFileException(value.line, "the rows of $what are a list")
            return value.items.map {
                it as? CaseValue.Fields
                    ?: throw CaseFileException(it.line, "a row of $what is a mapping of its columns")
            }
        }
    }
}

/** Refuses a name that [what] does not have. */
internal fun CaseValue.Fields.only(
    what: String,
    vararg names: String,
) {
    fields.keys.firstOrNull { it !in names }?.let {
        throw CaseFileException(lineOf(it), "$what has no `$it:`; it has ${names.joinToString { n -> "`$n:`" }}")
    }
}
