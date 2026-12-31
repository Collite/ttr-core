// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cases

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.tatrman.ttr.metadata.model.AutomationClosedList
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime

/** What is wrong with a case, by the line of its file; a warning when it can still be run. */
data class CaseFinding(
    val id: TtrpDiagnosticId,
    val line: Int,
    val message: String,
    val warning: Boolean = false,
)

/** Holds the cases of a file against the piece they are of. Whether a case passes is asked of the service, which runs it. */
object CaseChecks {
    /** The outcomes of a write: the fields each has to have, and those it may have. */
    private val OUTCOMES: Map<String, Pair<List<String>, List<String>>> =
        linkedMapOf(
            "Returned" to (listOf("code", "outs") to emptyList()),
            "Refused" to (listOf("by", "reason") to listOf("code")),
            "NotSent" to (listOf("reason", "again") to listOf("code")),
            "NoAnswer" to (listOf("reason") to emptyList()),
            "TargetError" to (listOf("message") to listOf("code")),
        )
    private val ROUND = arrayOf("step", "round", "item", "outcome", "failedAt")
    private val FAILURE = arrayOf("step", "kind", "message")
    private const val OUTCOME = "outcome"
    private const val AFTER_SKIPPED = "afterSkippedWrite"

    /** `unknown` is a member of every closed list, and nobody writes it there. */
    private const val UNKNOWN = "unknown"

    /** The two names of an answer that is a template. */
    private const val TEMPLATE = "template"
    private const val PARAMS = "params"

    /** A number as JSON has it: `+5`, `05` and `.5` are none. */
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    fun check(
        file: CaseFile.Runs,
        piece: CasePiece,
    ): List<CaseFinding> = file.cases.flatMap { asked(it, file.piece) + Of(piece).run(it) }

    /** A case asks for the piece of its file: with another one it would be an answer of the wrong one. */
    private fun asked(
        c: RunCase,
        piece: CasePieceName,
    ): List<CaseFinding> =
        listOf(CaseFile.WORKFLOW, CaseFile.RECIPE).mapNotNull { kind ->
            val named = c.request.fields[kind] ?: return@mapNotNull null
            val name = (named as? CaseValue.Text)?.text
            if (kind == piece.kind && name == piece.name) return@mapNotNull null
            val other = if (name == null) "no $kind" else "the $kind `$name`"
            CaseFinding(
                TtrpDiagnosticId.CASE_002,
                c.request.lineOf(kind),
                "`request:` asks for $other, and the file is for the $piece",
            )
        }

    /** A warning for each case that was made on another text of the piece than the one with [fingerprint]. */
    fun olderThan(
        file: CaseFile.Runs,
        fingerprint: String,
    ): List<CaseFinding> =
        file.cases.mapNotNull { c ->
            val made = c.fingerprint?.takeIf { it.text != fingerprint } ?: return@mapNotNull null
            CaseFinding(
                TtrpDiagnosticId.CASE_007,
                made.line,
                "the case `${c.name}` was made when the ${file.piece} was another text (`${made.text}`); " +
                    "the one of this build is `$fingerprint`",
                warning = true,
            )
        }

    private class Of(
        private val piece: CasePiece,
    ) {
        private val found = mutableListOf<CaseFinding>()

        fun run(c: RunCase): List<CaseFinding> {
            for ((path, answer) in c.responses.fields) {
                val line = c.responses.lineOf(path)
                when (val step = step(path, line)) {
                    null -> {}
                    is CaseStep.Read -> reading { read(path, answer, step) }
                    is CaseStep.Write -> outcome(path, answer, line)
                    is CaseStep.Decide -> reading { decide(path, answer, step) }
                    is CaseStep.Do, is CaseStep.Loop, CaseStep.Quiet ->
                        fail(
                            TtrpDiagnosticId.CASE_003,
                            line,
                            "the step `$path` asks nobody, so nothing answers it; " +
                                "an answer belongs to a `call` or a `decide`",
                        )
                }
            }
            for (w in c.written) {
                val step = step(w.text, w.line) ?: continue
                if (step != CaseStep.Write) {
                    fail(TtrpDiagnosticId.CASE_003, w.line, "`written:` names `${w.text}`, which is no write")
                } else if (w.text !in c.responses.fields) {
                    val said = "`written:` names `${w.text}`, which has no outcome in the case"
                    fail(TtrpDiagnosticId.CASE_003, w.line, said)
                }
            }
            result(c.result)
            skipped(c)
            return found
        }

        private fun fail(
            id: TtrpDiagnosticId,
            line: Int,
            message: String,
        ) {
            found += CaseFinding(id, line, message)
        }

        /** What cannot be read is said, and the rest of the case is looked at all the same. */
        private fun reading(action: () -> Unit) =
            try {
                action()
            } catch (e: CaseFileException) {
                fail(TtrpDiagnosticId.CASE_001, e.line, e.detail)
            }

        private fun step(
            path: String,
            line: Int,
        ): CaseStep? =
            piece.step(path) ?: null.also {
                fail(TtrpDiagnosticId.CASE_003, line, "the ${piece.name} has no step `$path`")
            }

        private fun fields(
            answer: CaseValue,
            path: String,
        ): CaseValue.Fields =
            answer as? CaseValue.Fields ?: throw CaseFileException(answer.line, "the answer to `$path` is a mapping")

        private fun after(answer: CaseValue.Fields) {
            val value = answer.fields[AFTER_SKIPPED] ?: return
            if (!isFlag(value)) throw CaseFileException(value.line, "`$AFTER_SKIPPED:` is `true` or `false`")
        }

        private fun read(
            path: String,
            answer: CaseValue,
            step: CaseStep.Read,
        ) {
            val a = fields(answer, path)
            a.only("the answer to `$path`", "rows", AFTER_SKIPPED)
            after(a)
            columns(CaseFile.rows(a, "the answer to `$path`"), step.columns, "`$path`")
        }

        private fun columns(
            rows: List<CaseValue.Fields>,
            columns: Set<String>,
            what: String,
        ) {
            // Of a column that is wrong in every row, the first row says enough.
            val wrong = linkedMapOf<String, Int>()
            for (r in rows) for (n in r.fields.keys) if (n !in columns) wrong.putIfAbsent(n, r.lineOf(n))
            for ((name, line) in wrong) {
                fail(TtrpDiagnosticId.CASE_005, line, "$what has no column `$name`; it has ${list(columns)}")
            }
        }

        private fun decide(
            path: String,
            answer: CaseValue,
            step: CaseStep.Decide,
        ) {
            val a = fields(answer, path)
            a.only("the answer to `$path`", "reads", "answers", AFTER_SKIPPED)
            after(a)
            val reads = a.fields["reads"] ?: throw CaseFileException(a.line, "the answer to `$path` has `reads:`")
            val read = fields(reads, "$path, reads")
            val unnamed =
                read.fields
                    .filterKeys { it !in step.reads }
                    .map { (n, v) -> columnsOf(CaseFile.rows(v, "the read `$n`")) }
            for ((name, value) in read.fields) {
                val rows = CaseFile.rows(value, "the read `$name`")
                val now = step.reads[name]
                if (now != null) {
                    columns(rows, now, "the read `$name`")
                } else {
                    renamed(name, read.lineOf(name), columnsOf(rows), unnamed, step.reads - read.fields.keys, path)
                }
            }
            val answers = a.fields["answers"] ?: return
            val given = fields(answers, "$path, answers")
            for ((name, value) in given.fields) {
                val columns = step.answers[name]
                if (columns == null) {
                    val has =
                        if (step.answers.isEmpty()) {
                            "it asks no LLM"
                        } else {
                            "its contexts that ask an LLM are ${list(step.answers.keys)}"
                        }
                    fail(
                        TtrpDiagnosticId.CASE_005,
                        given.lineOf(name),
                        "no context `$name` of `$path` is answered by an LLM; $has",
                    )
                    continue
                }
                val at = value as? CaseValue.Fields
                at ?: throw CaseFileException(value.line, "the answers for `$name` are a mapping with `rows:`")
                at.only("the answers for `$name`", "rows")
                columns(CaseFile.rows(at, "the answers for `$name`"), columns, "the context `$name`")
            }
        }

        private fun columnsOf(rows: List<CaseValue.Fields>) = rows.flatMap { it.fields.keys }.toSet()

        /**
         * A read has a name by its text, so a changed text of the recipe gives it another one. The rows are still what they
         * were, and of the reads that the case does not have, [left], one may be the same.
         */
        private fun renamed(
            name: String,
            line: Int,
            columns: Set<String>,
            /** The columns of each read of the case that has such a name. */
            unnamed: List<Set<String>>,
            left: Map<String, Set<String>>,
            path: String,
        ) {
            val alone = unnamed.count { it == columns } == 1
            val same =
                left
                    .filterValues { it == columns }
                    .keys
                    .singleOrNull()
                    ?.takeIf { alone }
            val what =
                when {
                    same != null -> "write `$same`, which has the same columns"
                    left.isEmpty() -> "every read of today is in the case"
                    else -> left.entries.joinToString("; ", "not in the case are ") { "`${it.key}`: ${list(it.value)}" }
                }
            found +=
                CaseFinding(
                    TtrpDiagnosticId.CASE_007,
                    line,
                    "`$path` has no read `$name`: a changed text of a recipe gives its reads new names; $what",
                    warning = true,
                )
        }

        private fun outcome(
            path: String,
            answer: CaseValue,
            line: Int,
        ) {
            fun wrong(
                at: Int,
                message: String,
            ) = fail(TtrpDiagnosticId.CASE_004, at, message)

            val a = answer as? CaseValue.Fields
            if (a == null || OUTCOME !in a.fields) {
                return wrong(line, "the write `$path` is answered by `$OUTCOME:`, one of ${list(OUTCOMES.keys)}")
            }
            val said = a.fields.getValue(OUTCOME)
            if (said is CaseValue.Null) {
                return wrong(
                    a.lineOf(OUTCOME),
                    "nobody has said how the write `$path` ended, for a dry run does not write: " +
                        "write one of ${list(OUTCOMES.keys)} there, and its step into `written:`",
                )
            }
            val name = (said as? CaseValue.Text)?.text
            val (needs, may) =
                OUTCOMES[name] ?: return wrong(
                    a.lineOf(OUTCOME),
                    (if (name == null) "that is no outcome" else "`$name` is no outcome") +
                        " of the write `$path`; one is ${list(OUTCOMES.keys)}",
                )
            val every = needs + may
            for (field in a.fields.keys - OUTCOME) {
                if (field !in every) {
                    wrong(a.lineOf(field), "`$name` has no `$field:`; it has ${every.joinToString { "`$it:`" }}")
                }
            }
            for (field in needs) if (field !in a.fields) wrong(a.line, "`$name` of the write `$path` has no `$field:`")
            for (field in every) {
                val value = a.fields[field] ?: continue
                val why =
                    when (field) {
                        "again" -> "`true` or `false`".takeUnless { isFlag(value) }
                        "outs" -> "a mapping".takeUnless { value is CaseValue.Fields }
                        "code" -> code(value, isNumber = name == "Returned")
                        else -> "a text".takeUnless { value is CaseValue.Text }
                    }
                if (why != null) wrong(a.lineOf(field), "`$field:` of the write `$path` is $why")
            }
        }

        /** What `code:` is, when [value] is not that. A procedure returns a number; the others are codes as they were told. */
        private fun code(
            value: CaseValue,
            isNumber: Boolean,
        ): String? =
            when {
                value is CaseValue.Null -> null
                isNumber -> "a whole number, or null".takeIf { value.isQuoted() || value.said()?.toIntOrNull() == null }
                else -> "a text, or null".takeIf { value.said() == null }
            }

        private fun CaseValue.said(): String? = (this as? CaseValue.Text)?.text

        private fun CaseValue.isQuoted() = this is CaseValue.Text && quoted

        /** A dry run skipped each write. With an outcome in the case none was, and the expected result has to say so too. */
        private fun skipped(c: RunCase) {
            for (entry in (c.result.fields["effects"] as? CaseValue.Items)?.items.orEmpty()) {
                val effect = entry as? CaseValue.Fields ?: continue
                val path = (effect.fields["step"] as? CaseValue.Text)?.text ?: continue
                val outcome = (c.responses.fields[path] as? CaseValue.Fields)?.fields?.get(OUTCOME)
                if (outcome !is CaseValue.Text || effect.fields["effect"]?.said() != "skipped") continue
                found +=
                    CaseFinding(
                        TtrpDiagnosticId.CASE_007,
                        effect.lineOf("effect"),
                        "the write `$path` has the outcome `${outcome.text}`, and `result:` still says that it was " +
                            "`skipped`; write there what comes of that outcome, also in what follows from it",
                        warning = true,
                    )
            }
        }

        /** The steps that the expected result names. */
        private fun result(result: CaseValue.Fields) {
            fun named(
                of: CaseValue?,
                field: String = "step",
            ) {
                val step = (of as? CaseValue.Fields)?.fields?.get(field) as? CaseValue.Text ?: return
                step(step.text, step.line)
            }
            for (list in listOf("decisions", "refused", "effects", "rounds")) {
                val value = result.fields[list] ?: continue
                val entries = value as? CaseValue.Items
                if (entries == null) {
                    fail(TtrpDiagnosticId.CASE_001, result.lineOf(list), "`$list:` of `result:` is a list")
                    continue
                }
                for (item in entries.items) {
                    val entry = item as? CaseValue.Fields
                    if (entry == null || entry.fields["step"] !is CaseValue.Text) {
                        val said = "an entry of `$list:` is a mapping that names its `step:`"
                        fail(TtrpDiagnosticId.CASE_001, item.line, said)
                        continue
                    }
                    if (list == "rounds") reading { entry.only("an entry of `rounds:`", *ROUND) }
                    named(entry)
                    if (list == "rounds") named(entry, "failedAt")
                }
            }
            val failure = result.fields["failure"] ?: return
            if (failure is CaseValue.Null) return
            if (failure !is CaseValue.Fields) {
                val said = "`failure:` of `result:` is a mapping, or null"
                return fail(TtrpDiagnosticId.CASE_001, result.lineOf("failure"), said)
            }
            reading { failure.only("`failure:`", *FAILURE) }
            named(failure)
        }
    }

    /** Holds a golden set against [call]; [closed] and [templates] find a list by its name. */
    fun check(
        file: CaseFile.GoldenSet,
        call: AutomationLlmCall,
        closed: (String) -> AutomationClosedList?,
        templates: (String) -> AutomationTemplateList?,
    ): List<CaseFinding> {
        val found = mutableListOf<CaseFinding>()

        fun wrong(
            line: Int,
            message: String,
        ) {
            found += CaseFinding(TtrpDiagnosticId.CASE_005, line, message)
        }
        val text =
            call.params.entries
                .firstOrNull { it.value == "text" }
                ?.key
        if (text == null) {
            wrong(file.line, "the ${file.piece} has no parameter of the type `text`, so no text can be asked about")
            return found
        }
        val others = call.params.keys - text
        val returns = call.returns?.fields.orEmpty()
        for (c in file.cases) {
            for (name in c.parameters.keys) {
                when (name) {
                    in others -> {}
                    text ->
                        wrong(
                            c.lineOfParameter(name),
                            "`$name` is what `text:` of the case holds; leave it out here",
                        )
                    else ->
                        wrong(
                            c.lineOfParameter(name),
                            "the ${file.piece} has no parameter `$name`" +
                                if (others.isEmpty()) "" else "; beside the text it has ${list(others)}",
                        )
                }
            }
            for (name in others - c.parameters.keys) {
                wrong(
                    c.line,
                    "the case `${c.name}` has no `$name` under `parameters:`, which the ${file.piece} is asked with",
                )
            }
            if (call.returns?.rows != true && c.rows.size != 1) {
                wrong(c.line, "the ${file.piece} answers one row, and the case `${c.name}` expects ${c.rows.size}")
            } else if (c.rows.isEmpty()) {
                wrong(
                    c.line,
                    "the case `${c.name}` expects no row, and an answer without one does not fit in a run: where " +
                        "nothing is to be found, expect a row of `$UNKNOWN`",
                )
            }
            for (r in c.rows) {
                for ((name, value) in r.fields) {
                    val kind = returns[name]
                    if (kind == null) {
                        wrong(r.lineOf(name), "the ${file.piece} answers no `$name`; it answers ${list(returns.keys)}")
                    } else if (kind is LlmFieldClass.ClosedList) {
                        val items = closed(kind.name)?.items?.map { it.name } ?: continue
                        val said = (value as? CaseValue.Text)?.text
                        if (said != UNKNOWN && said !in items) {
                            val what = if (said == null) "" else "`$said` is no item of `${kind.name}`; "
                            wrong(r.lineOf(name), "$what`$name` is one of ${list(items + UNKNOWN)}")
                        }
                    } else if (kind is LlmFieldClass.TemplateList) {
                        val of = templates(kind.name) ?: continue
                        template(name, value, r.lineOf(name), of)?.let { (line, what) -> wrong(line, what) }
                    }
                }
                for (name in returns.keys - r.fields.keys) {
                    wrong(r.line, "a row of the case `${c.name}` has no `$name`, which the ${file.piece} answers")
                }
            }
        }
        return found
    }

    /**
     * The line and what is wrong with [value], the answer that is expected in the field [name] of the templates [of]; null for
     * nothing. It is the object that an LLM answers, or that object as the text which a step's column holds.
     */
    private fun template(
        name: String,
        value: CaseValue,
        line: Int,
        of: AutomationTemplateList,
    ): Pair<Int, String>? {
        val text = (value as? CaseValue.Text)?.text
        if (text == UNKNOWN) return null
        val answer = value as? CaseValue.Fields ?: text?.let(::json)
        if (answer == null || answer.fields.keys != setOf(TEMPLATE, PARAMS)) {
            return line to "`$name` is `{ $TEMPLATE: …, $PARAMS: { … } }`, or `$UNKNOWN` alone"
        }

        // In a text the lines are that text's own.
        fun at(
            fields: CaseValue.Fields,
            field: String,
        ) = if (text == null) fields.lineOf(field) else line
        val chosen = (answer.fields[TEMPLATE] as? CaseValue.Text)?.text
        if (chosen == UNKNOWN) return at(answer, TEMPLATE) to "`$name` is `$UNKNOWN` alone where no template fits"
        val wanted =
            of.items.firstOrNull { it.name == chosen }?.params
                ?: return at(answer, TEMPLATE) to
                    (if (chosen == null) "" else "`$chosen` is no template of `${of.qname.name}`; ") +
                    "`$name` has one of ${list(of.items.map { it.name })}, or is `$UNKNOWN`"
        val given =
            answer.fields[PARAMS] as? CaseValue.Fields
                ?: return at(answer, PARAMS) to "`$PARAMS:` of `$name` is a mapping, `{}` for a template without any"
        (given.fields.keys - wanted.keys).firstOrNull()?.let {
            return at(given, it) to "the template `$chosen` has no parameter `$it`; it has ${list(wanted.keys)}"
        }
        (wanted.keys - given.fields.keys).firstOrNull()?.let {
            return at(answer, PARAMS) to
                "the template `$chosen` has `$it` too; write `$it: null` where the text does not give it"
        }
        for ((param, type) in wanted) {
            val form = missed(type, given.fields.getValue(param), json = text != null) ?: continue
            return at(given, param) to "`$param` of the template `$chosen` is `$type`: $form, or `null`"
        }
        return null
    }

    /**
     * What a template's parameter of [type] is written like, where [value] is none; null where it is one. The service
     * reads an answer by the same rule, and takes a decimal of 38 digits at most. In YAML a day or a time needs no
     * quotes, in [json] it does.
     */
    private fun missed(
        type: String,
        value: CaseValue,
        json: Boolean,
    ): String? {
        if (value is CaseValue.Null) return null
        val said = value as? CaseValue.Text
        val number = said?.takeIf { !it.quoted && NUMBER.matches(it.text) }?.text
        val text = said?.takeIf { it.quoted || !json }?.text
        val (right, form) =
            when (type) {
                "int" ->
                    (number != null && reads { BigDecimal(number).longValueExact() }) to
                        "a whole number of 64 bits at most, without quotes"
                "decimal" -> (number != null && reads { BigDecimal(number) }) to "a number without quotes"
                "bool" -> isFlag(value) to "`true` or `false` without quotes"
                "date" ->
                    (text != null && reads { LocalDate.parse(text) }) to
                        "a day that exists, such as `\"2026-12-30\"`"
                "timestamp" ->
                    (text != null && reads { OffsetDateTime.parse(text) }) to
                        "a time with its offset, such as `\"2026-12-30T08:00:00Z\"`"
                // The check of the list says that no template takes it.
                else -> return null
            }
        return if (right) null else form
    }

    private fun reads(read: () -> Any): Boolean =
        try {
            read()
            true
        } catch (_: ArithmeticException) {
            false
        } catch (_: NumberFormatException) {
            false
        } catch (_: DateTimeException) {
            false
        }

    /** The object that [text] is in JSON; null when it is none. */
    private fun json(text: String): CaseValue.Fields? =
        try {
            // The reader of the cases first: it has a bound for what is nested, and the JSON parser has none for lists.
            val read = CaseYaml.read(text) as? CaseValue.Fields
            Json.parseToJsonElement(text)
            read
        } catch (_: SerializationException) {
            null
        } catch (_: CaseFileException) {
            null
        }

    private fun isFlag(v: CaseValue) = v is CaseValue.Text && !v.quoted && v.text in setOf("true", "false")

    private fun list(names: Collection<String>): String =
        if (names.isEmpty()) "none" else names.joinToString { "`$it`" }
}
