// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.workflow

import org.tatrman.ttr.metadata.model.AutomationDuration
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.CallRetry
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.WorkflowDeployment
import org.tatrman.ttr.metadata.model.WorkflowRunAs
import org.tatrman.ttrp.ast.InvokeKind
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RuleSetArg
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.ast.WorkflowHeaderKind
import org.tatrman.ttrp.ast.WorkflowStep
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.rules.CheckedBinding
import org.tatrman.ttrp.rules.CheckedInput
import org.tatrman.ttrp.rules.PaddedText
import org.tatrman.ttrp.rules.RuleExpr
import org.tatrman.ttrp.rules.RuleMode
import org.tatrman.ttrp.rules.RuleNames
import org.tatrman.ttrp.rules.RuleType
import org.tatrman.ttrp.rules.RuleTyper

/** The workflows of a project by name, only those every check passed, and what the checks found. */
data class WorkflowLibrary(
    val workflows: Map<String, CheckedWorkflow>,
    val diagnostics: List<TtrpDiagnostic>,
) {
    /**
     * What there is to say in [file], which holds the workflows [declared]. A workflow that did not pass always leaves an
     * error there: when what stopped it lies in another file only, the error names that.
     */
    fun ownOf(
        file: String,
        declared: List<WorkflowDecl>,
        more: List<TtrpDiagnostic> = emptyList(),
    ): WorkflowLibrary {
        val own = diagnostics.filter { it.location.file == file } + more
        if (own.any { it.severity == Severity.ERROR }) return copy(diagnostics = own)
        val why = diagnostics.firstOrNull { it.severity == Severity.ERROR }
        val silent =
            declared.filter { it.name !in workflows }.map { w ->
                TtrpDiagnostic(
                    TtrpDiagnosticId.WF_007,
                    Severity.ERROR,
                    "the workflow `${w.name}` does not pass its checks" +
                        (why?.let { ": ${it.location.file}:${it.location.line} ${it.message}" } ?: ""),
                    w.nameLocation,
                )
            }
        return copy(diagnostics = own + silent)
    }
}

/** A recipe of the project: compiled, or the document whose errors keep it from being so. */
sealed interface RecipeLookup {
    data class Compiled(
        val plan: TtrpPipeline.PlanResult,
    ) : RecipeLookup

    data class Broken(
        val file: String,
    ) : RecipeLookup

    /** Written more than once: nothing says which is meant. */
    data class Doubled(
        val files: List<String>,
    ) : RecipeLookup
}

/**
 * Checks the workflows of a project together (TTRP-WF-*). A name is a workflow's in the whole project; a schema is the
 * document's own, else one its imports bring in. [recipe] is asked for a recipe by name, and answers null for none.
 */
class WorkflowChecker(
    private val index: ModelIndex,
    private val recipe: (String) -> RecipeLookup?,
    /** What a finding adds that names a recipe or a workflow the project does not have. */
    private val unread: () -> String = { "" },
) {
    private val schemas = WorkflowSchemas(index)
    private val diagnostics = mutableListOf<TtrpDiagnostic>()
    private val declared = LinkedHashMap<String, Pair<TtrpDocument, WorkflowDecl>>()
    private val checked = mutableMapOf<String, CheckedWorkflow?>()
    private val underway = mutableListOf<String>()

    /** The circles found so far, each from one workflow back to itself. */
    private val circles = mutableListOf<List<String>>()

    /** The files of a name that is written more than once. */
    private val several = mutableMapOf<String, MutableSet<String>>()
    private val taint = WorkflowTaint { llmCallOf(it.operation) }

    /**
     * [only]: the names to check, with what they run; all of them when it is null. [isBroken] says of the file of
     * another workflow whether it has an error that these checks do not see; none of its workflows is run then, for
     * what the parser made of the text may lack a step. [alsoIn] tells the files that a workflow of a document is written
     * in as well and that gave no workflow, because they cannot be read.
     */
    fun check(
        documents: List<TtrpDocument>,
        only: Set<String>? = null,
        alsoIn: (name: String, file: String) -> List<String> = { _, _ -> emptyList() },
        isBroken: (file: String) -> Boolean = { false },
    ): WorkflowLibrary {
        this.isBroken = { name -> (only == null || name !in only) && isBroken(fileOf(name)) }
        for (doc in documents) {
            for (decl in doc.statements.filterIsInstance<WorkflowDecl>()) {
                val first = declared[decl.name]?.second?.nameLocation
                if (first == null) {
                    declared[decl.name] = doc to decl
                } else {
                    several.getOrPut(decl.name) { linkedSetOf(first.file) } += decl.nameLocation.file
                    twice(decl.name, first, decl.nameLocation)
                    if (first.file != decl.nameLocation.file) twice(decl.name, decl.nameLocation, first)
                }
            }
        }
        for ((name, written) in declared) {
            val at = written.second.nameLocation
            for (file in alsoIn(name, at.file).filterNot { it in several[name].orEmpty() }) {
                several.getOrPut(name) { linkedSetOf(at.file) } += file
                report(TtrpDiagnosticId.WF_001, "the workflow `$name` is also written in $file", at)
            }
        }
        declared.keys.filter { only == null || it in only }.forEach { workflow(it) }
        return WorkflowLibrary(
            checked.mapNotNull { (name, w) -> w?.let { name to it } }.toMap(),
            diagnostics.distinct(),
        )
    }

    private fun report(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
        severity: Severity = Severity.ERROR,
    ) {
        diagnostics += TtrpDiagnostic(id, severity, message, at)
    }

    private fun twice(
        name: String,
        first: SourceLocation,
        at: SourceLocation,
    ) = report(TtrpDiagnosticId.WF_001, "the workflow `$name` is also written in ${first.file}:${first.line}", at)

    private var isBroken: (name: String) -> Boolean = { false }

    private fun fileOf(name: String): String =
        declared
            .getValue(name)
            .second.nameLocation.file

    private fun workflow(name: String): CheckedWorkflow? {
        if (name in checked) return checked[name]
        val (doc, decl) = declared.getValue(name)
        underway += name
        val result = if (isBroken(name)) null else OneWorkflow(doc, decl).check()
        underway -= name
        checked[name] = result
        return result
    }

    private fun llmCallOf(o: AutomationOperation): AutomationLlmCall? {
        val name = o.llmCall ?: return null
        val all = index.automationAll().filterIsInstance<AutomationLlmCall>().filter { it.qname.name == name }
        return all.firstOrNull { index.packageOf(it) == index.packageOf(o) } ?: all.firstOrNull()
    }

    /** Where a step stands: the blocks around it, outermost first, each with the number of its branch. */
    private class Place(
        val step: WorkflowStep,
        val around: List<Pair<WorkflowStep, Int>>,
    )

    /** What a step leaves for the later ones. */
    private class Output(
        /** The columns of its row or rows; null for the one value of a `let`. */
        val columns: Map<String, RuleType>?,
        val set: Boolean,
        val value: RuleType? = null,
        /** The columns that can be null although the step has run. */
        val optional: Set<String> = emptySet(),
        /** The one value of a `let` can be null. */
        val mayBeMissing: Boolean = false,
        /** The columns that a write answers, and the one value of a `let` that can be null because of one. */
        val ofWrite: Set<String?> = emptySet(),
        /** The columns that are there once the write is done. */
        val whenDone: Set<String> = emptySet(),
        /** What is known of the text of a column, or under null of the one value of a `let`. */
        val held: Map<String?, HeldText> = emptyMap(),
    )

    /** The checks of one workflow. Every problem is reported; the result is null when there was an error. */
    private inner class OneWorkflow(
        private val doc: TtrpDocument,
        private val decl: WorkflowDecl,
    ) {
        private var sound = true
        private val places = linkedMapOf<String, Place>()
        private val items = mutableMapOf<String, WorkflowStep.ForEach>()
        private val names = java.util.IdentityHashMap<WorkflowStep, String>()

        /** The condition of an `if` and the value of a `switch`: what they say of the steps in their branches. */
        private val tested = java.util.IdentityHashMap<WorkflowStep, WorkflowExpr>()

        /** The constant of each `case` of a `switch`. */
        private val constants = java.util.IdentityHashMap<WorkflowStep, List<RuleExpr.Const?>>()

        /** Null for a step with an error of its own: what reads it says nothing more. */
        private val outputs = mutableMapOf<String, Output?>()
        private var request: WorkflowSchema? = null
        private val operations =
            index.automationInScope(ModelIndex.importsOf(doc)).filterIsInstance<AutomationOperation>()

        fun fail(
            id: TtrpDiagnosticId,
            message: String,
            at: SourceLocation,
        ) {
            sound = false
            report(id, message, at)
        }

        fun check(): CheckedWorkflow? {
            val policy = headers()
            anId(decl.name, "a workflow", decl.nameLocation)
            request = schema(WorkflowHeaderKind.REQUEST)
            val result = schema(WorkflowHeaderKind.RESULT)
            name(decl.steps, emptyList())
            made()
            ends(decl.steps, decl.location, inLoop = false)
            val steps = steps(decl.steps, "", emptyList(), result)
            if (!sound) return null
            val w = CheckedWorkflow(decl.name, decl, request!!, result!!, policy, steps)
            val found = taint.follow(w)
            val judged = w.copy(taints = found.calls.mapValues { it.value.taint })
            found.freeText.forEach { h ->
                val step = "`${h.step.name}`" + (h.through.lastOrNull()?.let { " of the workflow `${it.name}`" } ?: "")
                fail(
                    TtrpDiagnosticId.WF_021,
                    "$step hands `${h.ref.text}` to a rule set, which reads free text of it that an LLM wrote",
                    h.via?.location ?: h.ref.location,
                )
            }
            found.writes.forEach { judge(judged, it) }
            if (sound) {
                onBehalfOf(judged)
                asksAnAgent(judged)
            }
            return judged.takeIf { sound }
        }

        // ---- headers ----

        private fun headers(): LlmPolicy {
            for ((kind, all) in decl.headers.groupBy { it.kind }) {
                all.drop(1).forEach {
                    fail(TtrpDiagnosticId.WF_002, "`${kind.spelling}:` is written twice", it.location)
                }
            }
            val written = decl.header(WorkflowHeaderKind.LLM) ?: return LlmPolicy.CLOSED_STATIC_LIST
            return LlmPolicy.entries.firstOrNull { it.spelling == written.text } ?: LlmPolicy.CLOSED_STATIC_LIST.also {
                fail(TtrpDiagnosticId.WF_002, "`llm: ${written.text}` is no choice here", written.location)
            }
        }

        private fun schema(kind: WorkflowHeaderKind): WorkflowSchema? {
            val written = decl.header(kind)
            if (written == null) {
                fail(
                    TtrpDiagnosticId.WF_002,
                    "the workflow `${decl.name}` has no `${kind.spelling}:`",
                    decl.nameLocation,
                )
                return null
            }
            return when (val found = schemas.inDocument(written.text, doc)) {
                is WorkflowSchemas.Found.Schema -> found.schema
                is WorkflowSchemas.Found.Not -> {
                    fail(
                        TtrpDiagnosticId.WF_002,
                        "`${kind.spelling}: ${written.text}` — ${found.why}",
                        written.location,
                    )
                    null
                }
            }
        }

        // ---- names and places ----

        private fun name(
            steps: List<WorkflowStep>,
            around: List<Pair<WorkflowStep, Int>>,
        ) {
            for (s in steps) {
                s.name?.let { claim(it, Place(s, around)) }
                (s as? WorkflowStep.ForEach)?.let { loop ->
                    claim(loop.item, Place(loop, around + (loop to 0)))
                    items[loop.item.text] = loop
                }
                s.blocks.forEachIndexed { i, block -> name(block, around + (s to i)) }
            }
        }

        private fun claim(
            name: Name,
            place: Place,
        ) {
            if (name.text == REQUEST || name.text.startsWith(RESERVED)) {
                fail(TtrpDiagnosticId.WF_004, "`${name.text}` cannot name a step", name.location)
            }
            if (place.step.name === name) nameable(name.text, name.location)
            val before = places.entries.firstOrNull { it.key.equals(name.text, ignoreCase = true) }
            if (before == null) {
                places[name.text] = place
                if (place.step !is WorkflowStep.ForEach || place.step.name === name) names[place.step] = name.text
            } else {
                val line = before.value.step.location.line
                fail(TtrpDiagnosticId.WF_003, "`${name.text}` is already written in line $line", name.location)
            }
        }

        /** The process makes its own names from a step's: the name, two underscores and a word. */
        private fun nameable(
            name: String,
            at: SourceLocation,
        ) {
            if (JOINT in name) {
                fail(TtrpDiagnosticId.WF_004, "`$name` cannot name a step, for it holds `$JOINT`", at)
            }
            anId(name, "a step", at)
        }

        /** A name is part of the ids of a process in XML, and of names that the engine keeps in columns of 255. */
        private fun anId(
            name: String,
            whose: String,
            at: SourceLocation,
        ) {
            val sign = name.firstOrNull { c -> NOT_IN_XML_NAMES.any { c in it } }
            if (sign != null) {
                fail(TtrpDiagnosticId.WF_004, "`$name` cannot name $whose, for no id in XML holds `$sign`", at)
            }
            if (name.length <= LONGEST_NAME) return
            fail(
                TtrpDiagnosticId.WF_004,
                "`$name` has ${name.length} characters, and $whose's name has at most $LONGEST_NAME",
                at,
            )
        }

        /** The names of what is written without one: its kind and its number among those of its kind. */
        private fun made() {
            val counts = mutableMapOf<String, Int>()
            for (s in decl.allSteps) {
                val kind =
                    when (s) {
                        is WorkflowStep.If -> "if"
                        is WorkflowStep.Switch -> "switch"
                        is WorkflowStep.ForEach -> "for_each"
                        else -> continue
                    }
                if (s.name != null) continue
                val made = "${kind}_${counts.merge(kind, 1, Int::plus)}"
                names[s] = made
                nameable(made, s.location)
                places.entries.firstOrNull { it.key.equals(made, ignoreCase = true) }?.let { (written, place) ->
                    fail(
                        TtrpDiagnosticId.WF_003,
                        "`$written` is also the name the compiler gives to the `${kind.replace('_', ' ')}` " +
                            "in line ${s.location.line} — name one of the two otherwise",
                        place.step.name?.location ?: place.step.location,
                    )
                }
            }
        }

        // ---- the ways through ----

        /** Whether every way through [steps] ends the run; reports a step no way reaches and a way without an end. */
        private fun ends(
            steps: List<WorkflowStep>,
            at: SourceLocation,
            inLoop: Boolean,
        ) {
            check(steps, inLoop)
            if (!inLoop && steps.none { it.ends() }) {
                fail(
                    TtrpDiagnosticId.WF_018,
                    "the workflow `${decl.name}` can come to its end without a `return` or a `fail`",
                    steps.lastOrNull()?.location ?: at,
                )
            }
        }

        private fun check(
            steps: List<WorkflowStep>,
            inLoop: Boolean,
        ) {
            val end = steps.indexOfFirst { it.ends() }
            if (end >= 0 && end < steps.size - 1) {
                fail(
                    TtrpDiagnosticId.WF_018,
                    "nothing runs after the end in line ${steps[end].location.line}",
                    steps[end + 1].location,
                )
            }
            for (s in steps) {
                if (s is WorkflowStep.Return && inLoop) {
                    fail(
                        TtrpDiagnosticId.WF_018,
                        "a `return` inside a `for each` — all rounds run, and the workflow answers after them",
                        s.location,
                    )
                }
                s.blocks.forEach { check(it, inLoop || s is WorkflowStep.ForEach) }
            }
        }

        private fun WorkflowStep.ends(): Boolean =
            when (this) {
                is WorkflowStep.Return, is WorkflowStep.Fail -> true
                is WorkflowStep.If -> otherwise != null && blocks.all { b -> b.any { it.ends() } }
                is WorkflowStep.Switch -> otherwise != null && blocks.all { b -> b.any { it.ends() } }
                else -> false
            }

        // ---- the steps ----

        private fun steps(
            steps: List<WorkflowStep>,
            path: String,
            around: List<Pair<WorkflowStep, Int>>,
            result: WorkflowSchema?,
        ): List<CheckedStep> =
            steps.mapNotNull { s ->
                val here = Here(around, s)
                val name = names[s] ?: s.name?.text ?: ""
                when (s) {
                    is WorkflowStep.Invoke ->
                        when (s.kind) {
                            InvokeKind.CALL -> call(s, name, path + name, here)
                            InvokeKind.DECIDE -> decide(s, name, path + name, here)
                            InvokeKind.DO -> run(s, name, path + name, here)
                        }
                    is WorkflowStep.Let -> {
                        val value = here.expression(s.value)
                        outputs[name] =
                            value?.let {
                                val missing = WorkflowMissing.mayBe(it.expr, it.missing())
                                val ofWrite = if (missing && it.missingOfWrite()) setOf(null) else emptySet()
                                Output(
                                    null,
                                    false,
                                    it.expr.type ?: RuleType.TEXT,
                                    mayBeMissing = missing,
                                    ofWrite = ofWrite,
                                    held =
                                        held(it.expr, it.inputs, null)
                                            ?.let { h -> mapOf<String?, HeldText>(null to h) }
                                            .orEmpty(),
                                )
                            }
                        value?.let { CheckedStep.Let(name, path + name, it, s.location) }
                    }
                    is WorkflowStep.If -> {
                        val on = here.expression(s.condition, condition = true)?.also { tested[s] = it }
                        val branches =
                            listOf(
                                WorkflowBranch(TRUE, "then", steps(s.then, path, around + (s to 0), result)),
                                WorkflowBranch(
                                    null,
                                    "else",
                                    steps(s.otherwise.orEmpty(), path, around + (s to 1), result),
                                ),
                            )
                        on?.let { CheckedStep.Choice(name, path + name, false, it, branches, s.location) }
                    }
                    is WorkflowStep.Switch -> {
                        val on = here.expression(s.value)?.also { tested[s] = it }
                        val values = cases(s, on, here).also { constants[s] = it }
                        val branches =
                            s.cases.mapIndexed { i, c ->
                                val inner = steps(c.steps, path, around + (s to i), result)
                                values[i]?.let { WorkflowBranch(it, "case_${i + 1}", inner) }
                            } +
                                WorkflowBranch(
                                    null,
                                    "else",
                                    steps(s.otherwise.orEmpty(), path, around + (s to s.cases.size), result),
                                )
                        on?.let {
                            CheckedStep.Choice(name, path + name, true, it, branches.filterNotNull(), s.location)
                        }
                    }
                    is WorkflowStep.ForEach -> {
                        val over = over(s, here)
                        outputs[s.item.text] =
                            over?.let { ref ->
                                val rows = outputs[ref.source]
                                Output(
                                    rows?.columns,
                                    set = false,
                                    optional = rows?.optional.orEmpty(),
                                    held = rows?.held.orEmpty(),
                                )
                            }
                        val inner = steps(s.steps, "$path$name/", around + (s to 0), result)
                        over?.let { CheckedStep.ForEach(name, path + name, it, s.item.text, inner, s.location) }
                    }
                    is WorkflowStep.While -> {
                        fail(TtrpDiagnosticId.WF_015, "a workflow has no `while`", s.location)
                        steps(s.steps, path, around + (s to 0), result)
                        null
                    }
                    is WorkflowStep.Return ->
                        CheckedStep.Return(
                            arguments(
                                s.fields,
                                result,
                                "the result `${result?.name}`",
                                s.location,
                                here,
                                result = true,
                            ),
                            s.location,
                        )
                    is WorkflowStep.Fail -> CheckedStep.Fail(s.message, s.location)
                }
            }

        private fun over(
            s: WorkflowStep.ForEach,
            here: Here,
        ): WorkflowRef? {
            val written = s.over.parts.joinToString(".")
            val ref = here.reference(s.over.parts, s.over.location) ?: return null
            if (!ref.set || ref.source !in places) {
                fail(TtrpDiagnosticId.WF_016, "`$written` is no set that an earlier step returned", s.over.location)
                return null
            }
            return ref
        }

        private fun cases(
            s: WorkflowStep.Switch,
            on: WorkflowExpr?,
            here: Here,
        ): List<RuleExpr.Const?> {
            val seen = mutableSetOf<Any?>()
            return s.cases.map { c ->
                val written = "`${ExprText.render(c.value)}`"
                val typed = here.expression(c.value) ?: return@map null
                val value = typed.expr as? RuleExpr.Const
                val text = value?.text
                val at = c.value.location
                when {
                    value == null || text == null -> {
                        fail(TtrpDiagnosticId.WF_019, "$written is no constant", at)
                        null
                    }
                    text == "else" -> {
                        fail(
                            TtrpDiagnosticId.WF_019,
                            "the text `else` cannot be a case, for it names the last branch",
                            at,
                        )
                        null
                    }
                    on != null && !RuleType.comparable(on.expr.type, value.type) -> {
                        fail(
                            TtrpDiagnosticId.WF_019,
                            "$written is ${value.type}, and the `switch` is ${on.expr.type}",
                            at,
                        )
                        null
                    }
                    value.type == RuleType.TEXT && PaddedText.isPadded(text) -> {
                        fail(TtrpDiagnosticId.EXP_007, PaddedText.said(text), at)
                        null
                    }
                    !seen.add(value.value) -> {
                        fail(TtrpDiagnosticId.WF_019, "$written is written twice", at)
                        null
                    }
                    on != null && neverEqual(held(on.expr, on.inputs, null), held(value, emptyList(), null)) -> {
                        noTemplate("`case ${ExprText.render(c.value)}`", on.expr, value, on.inputs, null, at)
                        null
                    }
                    else -> value
                }
            }
        }

        // ---- call, decide, do ----

        private fun call(
            s: WorkflowStep.Invoke,
            name: String,
            path: String,
            here: Here,
        ): CheckedStep.Call? {
            outputs[name] = null
            val operation = operations.firstOrNull { it.qname.name == s.target.text }
            if (operation == null) {
                fail(
                    TtrpDiagnosticId.WF_005,
                    "no `def operation` of the imports is named `${s.target.text}`",
                    s.target.location,
                )
                return null
            }
            llmCallOf(operation)?.let(index::templateError)?.let {
                fail(
                    TtrpDiagnosticId.WF_005,
                    "`${operation.qname.name}` cannot be called — $it",
                    s.target.location,
                )
                return null
            }
            val (timeout, retry) = own(s, name, operation)
            val asked = schemaOf(operation, operation.request, "request", s)
            val words = operation.operationKind == "golem" && operation.response == null
            val answered = if (words) WORDS else schemaOf(operation, operation.response, "response", s)
            val own = setOfNotNull(operation.idempotency, operation.async?.completionToken)
            s.args.filter { it.name in own }.forEach {
                fail(
                    TtrpDiagnosticId.WF_008,
                    "the service itself writes `${it.name}` of `${operation.qname.name}`; no step gives it",
                    it.location,
                )
            }
            val wanted = asked?.copy(columns = asked.columns.filterNot { it.name in own })
            val args =
                arguments(
                    s.args.filterNot { it.name in own },
                    wanted,
                    "`${operation.qname.name}`",
                    s.location,
                    here,
                )
            if (answered == null) return null
            val writes = operation.write != false
            val columns = answered.columns.associate { it.name to it.type }.toMutableMap()
            if (writes) {
                for (o in WRITE_OUTPUTS) {
                    if (columns.keys.any { it.equals(o, ignoreCase = true) }) {
                        fail(
                            TtrpDiagnosticId.WF_005,
                            "the response of `${operation.qname.name}` has a column `$o`, and every write has an " +
                                "output of that name",
                            s.target.location,
                        )
                    }
                    columns[o] = RuleType.TEXT
                }
            }
            val set =
                when (operation.operationKind) {
                    "query" -> true
                    "golem" -> !words
                    "llm" -> llmRows(operation)
                    else -> false
                }
            // A write that was refused, or is not known to be done, answers no column of its response.
            outputs[name] =
                if (writes) {
                    val whenDone = columns.keys - WRITE_OUTPUTS.toSet() - optional(answered)
                    val ofWrite = columns.keys - EFFECT
                    Output(columns, set, optional = ofWrite, ofWrite = ofWrite, whenDone = whenDone)
                } else {
                    Output(columns, set, optional = optional(answered), held = templated(operation, columns.keys))
                }
            return CheckedStep.Call(
                name,
                path,
                operation,
                args,
                asked,
                answered,
                set,
                timeout ?: operation.timeout,
                retry ?: operation.retry,
                s.location,
            )
        }

        // ---- what is known of a text ----

        /** The columns of [operation] that an LLM answers with a template. */
        private fun templated(
            operation: AutomationOperation,
            columns: Set<String>,
        ): Map<String?, HeldText> =
            llmCallOf(operation)
                ?.returns
                ?.fields
                .orEmpty()
                .filterKeys { it in columns }
                .mapNotNull { (name, c) -> (c as? LlmFieldClass.TemplateList)?.let { name to HeldText(it.name) } }
                .toMap()

        /** What the fields of the result of [w] hold, whichever `return` answers. */
        private fun returned(w: CheckedWorkflow): Map<String?, HeldText> {
            val returns = w.allSteps.filterIsInstance<CheckedStep.Return>()
            return w.result.columns
                .mapNotNull { c ->
                    HeldText.oneOf(returns.mapNotNull { it.value[c.name] }.map { it.held })?.let { c.name to it }
                }.toMap()
        }

        /** What is known of the text [e] gives; [set] is the set whose members it is asked of. */
        private fun held(
            e: RuleExpr,
            inputs: Collection<WorkflowInput>,
            set: String?,
        ): HeldText? =
            when (e) {
                is RuleExpr.Const -> e.text?.takeIf { e.type == RuleType.TEXT }?.let { HeldText(null, setOf(it)) }
                is RuleExpr.Input -> inputs.firstOrNull { it.name == e.name }?.ref?.held
                is RuleExpr.Member ->
                    inputs.firstOrNull { it.name == set }?.let { outputs[it.ref.source]?.held?.get(e.column) }
                is RuleExpr.Call ->
                    e.takeIf { it.function == "coalesce" }?.let { anyOf(it.args, inputs, set) }
                is RuleExpr.Case -> anyOf(e.branches.map { it.second } + listOfNotNull(e.otherwise), inputs, set)
                else -> null
            }

        /** The literal `null` is no text, so it says nothing of one. */
        private fun anyOf(
            all: List<RuleExpr>,
            inputs: Collection<WorkflowInput>,
            set: String?,
        ) = HeldText.oneOf(all.filterNot { it is RuleExpr.Const && it.text == null }.map { held(it, inputs, set) })

        private fun neverEqual(
            a: HeldText?,
            b: HeldText?,
        ) = a != null && b != null && (a.templates ?: b.templates) != null && !a.mayBe(b)

        /** Says that [a] and [b], of which one holds a template's answer, are never equal. */
        private fun noTemplate(
            written: String,
            a: RuleExpr,
            b: RuleExpr,
            inputs: Collection<WorkflowInput>,
            set: String?,
            at: SourceLocation,
        ) {
            val (left, right) = held(a, inputs, set) to held(b, inputs, set)
            val list = left?.templates ?: right?.templates
            val text = (if (left?.templates == null) left else right)?.constants?.firstOrNull()
            fail(
                TtrpDiagnosticId.WF_032,
                "$written compares `$text` with an answer of the template list `$list`. A step holds the whole " +
                    "answer, `{\"template\":\"…\",\"params\":{…}}`, or `${HeldText.UNKNOWN}`, so the two are never equal",
                at,
            )
        }

        private fun optional(s: WorkflowSchema) =
            s.columns
                .filter { it.optional }
                .map { it.name }
                .toSet()

        /** The time-out and the retry the step itself has; null where it has none. */
        private fun own(
            s: WorkflowStep.Invoke,
            name: String,
            operation: AutomationOperation,
        ): Pair<AutomationDuration?, CallRetry?> {
            var timeout: AutomationDuration? = null
            var retry: CallRetry? = null

            fun no(
                message: String,
                at: SourceLocation,
            ) = fail(TtrpDiagnosticId.WF_028, message, at)
            for (all in s.settings.groupBy { it.name.text }.values) {
                val it = all.first()
                all.drop(1).forEach { no("`${it.name.text}` is written twice", it.location) }
                val amount = it.amount?.toLongOrNull()?.takeIf { n -> n > 0 }
                when (it.name.text) {
                    TIMEOUT ->
                        if (amount == null || it.word !in DURATION_UNITS) {
                            no("`$it` is no time: write a number above zero and a unit, `30 seconds`", it.location)
                        } else {
                            timeout = AutomationDuration(amount.toDouble(), it.word!!)
                        }
                    RETRY -> {
                        val sends = amount?.takeIf { n -> n <= Int.MAX_VALUE && it.word == null }?.toInt()
                        when {
                            it.amount == null && it.word == NO_RETRY -> retry = CallRetry.None
                            sends == null ->
                                no("`$it` is neither `none` nor a number of sends above zero", it.location)
                            operation.write != false && operation.idempotency == null ->
                                no(
                                    "`$name` cannot have a `retry`: `${operation.qname.name}` writes and has no key " +
                                        "that would tell a second send from the first",
                                    it.location,
                                )
                            else -> retry = CallRetry.Sends(sends)
                        }
                    }
                    else -> no("a `call` has no `${it.name.text}`, only `timeout` and `retry`", it.location)
                }
            }
            return timeout to retry
        }

        private fun noneOfItsOwn(s: WorkflowStep.Invoke) =
            s.settings.forEach {
                val what = "a `${s.kind.spelling}` has no `${it.name.text}`, only a `call` has settings"
                fail(TtrpDiagnosticId.WF_028, what, it.location)
            }

        private fun llmRows(o: AutomationOperation): Boolean = llmCallOf(o)?.returns?.rows == true

        private fun schemaOf(
            o: AutomationOperation,
            name: String?,
            property: String,
            s: WorkflowStep.Invoke,
        ): WorkflowSchema? {
            val found = name?.let { schemas.ofOperation(it, o) }
            if (found is WorkflowSchemas.Found.Schema) return found.schema
            val why = (found as? WorkflowSchemas.Found.Not)?.why ?: "it has no `$property:`"
            fail(TtrpDiagnosticId.WF_005, "`${o.qname.name}` cannot be called — $why", s.target.location)
            return null
        }

        private fun decide(
            s: WorkflowStep.Invoke,
            name: String,
            path: String,
            here: Here,
        ): CheckedStep.Decide? {
            outputs[name] = null
            noneOfItsOwn(s)
            val plan =
                when (val found = recipe(s.target.text)) {
                    null -> {
                        fail(
                            TtrpDiagnosticId.WF_006,
                            "no recipe of this project is named `${s.target.text}`${unread()}",
                            s.target.location,
                        )
                        return null
                    }
                    is RecipeLookup.Broken -> {
                        fail(
                            TtrpDiagnosticId.WF_006,
                            "the recipe `${s.target.text}` has an error of its own, in ${found.file}",
                            s.target.location,
                        )
                        return null
                    }
                    is RecipeLookup.Doubled -> {
                        fail(
                            TtrpDiagnosticId.WF_006,
                            "the recipe `${s.target.text}` is written twice, in ${found.files.joinToString(
                                " and in ",
                            )}",
                            s.target.location,
                        )
                        return null
                    }
                    is RecipeLookup.Compiled -> found.plan
                }
            val model = requireNotNull(plan.recipe)
            val document = requireNotNull(plan.frontendReport).document
            val given =
                document.statements
                    .filterIsInstance<RecipeDecl>()
                    .flatMap { it.contexts }
                    .mapNotNull { c -> (c.form as? IslandForm.Given)?.let { c.name to it.schema } }
                    .toMap()
            val key = keySchema(model)
            val keyed = s.args.any { a -> key.columns.any { it.name == a.name } }
            val (sets, values) = s.args.partition { it.name in given }
            val wanted = if (keyed) key else key.copy(columns = emptyList())
            val keys = arguments(values, wanted, "the recipe `${model.name}`", s.location, here)
            val rows = given(sets, given, document, model.name, s, here)
            // A route may have no reason, a row may set no value, and a candidate without a verdict has no route.
            val decided =
                mapOf("route" to RuleType.TEXT, "because" to RuleType.TEXT) +
                    model.rules
                        ?.ruleSet
                        ?.values
                        .orEmpty()
            val columns = key.columns + decided.map { (n, t) -> WorkflowColumn(n, t, optional = true) }
            val several =
                model.rules?.let { it.ruleSet.mode == RuleMode.ALL } ?: (model.switchMode == "overlapping")
            val out = WorkflowSchema(model.name, columns)
            val set = !keyed || several
            outputs[name] = Output(columns.associate { it.name to it.type }, set, optional = optional(out))
            return CheckedStep.Decide(name, path, plan, keys, rows, out, set, s.location)
        }

        /** The recipe's key as its entity types it. */
        private fun keySchema(model: org.tatrman.ttrp.graph.recipe.RecipeModel): WorkflowSchema =
            WorkflowSchema(
                model.name,
                model.keyAttributes.zip(model.keyColumns).map { (written, column) ->
                    val parts = written.split('.')
                    val attribute =
                        index
                            .entitiesNamed(parts.dropLast(1).lastOrNull() ?: "")
                            .flatMap { it.attributes }
                            .firstOrNull { it.qname.name.substringAfterLast('.') == parts.last() }
                    val type = attribute?.let { ColumnType.of(it.type, it.length, it.precision) }
                    WorkflowColumn(column, type?.let { RuleType.of(it) } ?: RuleType.TEXT)
                },
            )

        private fun given(
            args: List<RuleSetArg>,
            given: Map<String, String>,
            document: TtrpDocument,
            recipe: String,
            s: WorkflowStep.Invoke,
            here: Here,
        ): Map<String, WorkflowRef> {
            for ((name, all) in args.groupBy { it.name }) {
                all.drop(1).forEach {
                    fail(TtrpDiagnosticId.WF_008, "`$name` is given twice", it.location)
                }
            }
            val refs = mutableMapOf<String, WorkflowRef>()
            for ((name, schema) in given) {
                val arg = args.firstOrNull { it.name == name }
                if (arg == null) {
                    fail(TtrpDiagnosticId.WF_008, "the recipe `$recipe` is handed no set `$name`", s.location)
                    continue
                }
                val ref = here.argument(arg) ?: continue
                if (!ref.set) {
                    fail(
                        TtrpDiagnosticId.WF_017,
                        "`$name` of `$recipe` is a set, and `${ref.text}` is one value",
                        arg.location,
                    )
                    continue
                }
                refs[name] = ref
                val wanted = (schemas.inDocument(schema, document) as? WorkflowSchemas.Found.Schema)?.schema ?: continue
                val has = outputs[ref.source]?.columns.orEmpty()
                for (c in wanted.columns) {
                    val type = has[c.name]
                    if (type == null || !fits(type, c.type)) {
                        fail(
                            TtrpDiagnosticId.WF_010,
                            "`$name` of `$recipe` has a column `${c.name}`, ${c.type}, and in `${ref.text}` it is " +
                                (type?.toString() ?: "missing"),
                            arg.location,
                        )
                    }
                }
            }
            return refs
        }

        private fun run(
            s: WorkflowStep.Invoke,
            name: String,
            path: String,
            here: Here,
        ): CheckedStep.Do? {
            outputs[name] = null
            noneOfItsOwn(s)
            val target = s.target.text
            if (target !in declared) {
                fail(
                    TtrpDiagnosticId.WF_007,
                    "no workflow of this project is named `$target`${unread()}",
                    s.target.location,
                )
                return null
            }
            val files = several[target]
            if (files != null) {
                // Each document that writes it says so itself.
                sound = false
                if (decl.nameLocation.file !in files) {
                    fail(
                        TtrpDiagnosticId.WF_007,
                        "the workflow `$target` is written twice, in ${files.joinToString(" and in ")}",
                        s.target.location,
                    )
                }
                return null
            }
            if (target in underway) {
                circles += underway.dropWhile { it != target }
                circle(target, s.target.location)
                return null
            }
            val called = workflow(target)
            if (called == null) {
                if (circle(target, s.target.location)) return null
                fail(
                    TtrpDiagnosticId.WF_007,
                    "the workflow `$target` has an error of its own, in ${fileOf(target)}",
                    s.target.location,
                )
                return null
            }
            val args = arguments(s.args, called.request, "the workflow `$target`", s.location, here)
            outputs[name] =
                Output(
                    called.result.columns.associate { it.name to it.type },
                    set = false,
                    optional = optional(called.result),
                    held = returned(called),
                )
            return CheckedStep.Do(name, path, called, args, s.location)
        }

        /** Names the circle that goes from this workflow to [target], when one does; each of its members says so. */
        private fun circle(
            target: String,
            at: SourceLocation,
        ): Boolean {
            val found =
                circles.firstNotNullOfOrNull { c ->
                    val i = c.indexOf(decl.name)
                    if (i >= 0 && c[(i + 1) % c.size] == target) c.drop(i) + c.take(i) + decl.name else null
                } ?: return false
            fail(TtrpDiagnosticId.WF_020, "`${found.joinToString("` runs `")}`", at)
            return true
        }

        private fun fits(
            given: RuleType?,
            wanted: RuleType,
        ): Boolean =
            when {
                given == null -> true
                given.isNumeric && wanted.isNumeric ->
                    wanted == RuleType.FLOAT || (given != RuleType.FLOAT && scale(given) <= scale(wanted))
                given.isTemporal && wanted.isTemporal -> given == wanted || wanted == RuleType.TIMESTAMP
                else -> given.column.kind == wanted.column.kind
            }

        private fun scale(t: RuleType) = t.column.scale ?: 0

        /** One value for each column of [wanted], by name; one that is optional may be left out. */
        private fun arguments(
            args: List<RuleSetArg>,
            wanted: WorkflowSchema?,
            what: String,
            at: SourceLocation,
            here: Here,
            /** What is given goes into the result, where only what a write answers is asked about. */
            result: Boolean = false,
        ): Map<String, WorkflowRef> {
            val refs = linkedMapOf<String, WorkflowRef>()
            for (arg in args) {
                val ref = here.argument(arg)
                if (wanted == null) continue
                val column = wanted.columns.firstOrNull { it.name == arg.name }
                when {
                    column == null -> fail(TtrpDiagnosticId.WF_008, "$what takes no `${arg.name}`", arg.location)
                    arg.name in refs -> fail(TtrpDiagnosticId.WF_008, "`${arg.name}` is given twice", arg.location)
                    ref == null -> Unit
                    ref.set ->
                        fail(
                            TtrpDiagnosticId.WF_017,
                            "`${ref.text}` is a set, and `${arg.name}` of $what is one value",
                            arg.location,
                        )
                    !fits(ref.type, column.type) ->
                        fail(
                            TtrpDiagnosticId.WF_010,
                            "`${arg.name}` of $what is ${column.type}, and `${ref.text}` is ${ref.type}",
                            arg.location,
                        )
                    else -> {
                        refs[arg.name] = ref
                        if (ref.mayBeMissing && !column.optional && (ref.ofWrite || !result)) {
                            report(
                                TtrpDiagnosticId.WF_030,
                                "`${ref.text}` may be missing, and $what requires `${arg.name}`",
                                arg.location,
                                Severity.WARNING,
                            )
                        }
                    }
                }
            }
            val missing =
                wanted?.columns.orEmpty().filter { c -> !c.optional && args.none { it.name == c.name } }
            if (missing.isNotEmpty()) {
                fail(
                    TtrpDiagnosticId.WF_008,
                    "$what is given no ${missing.joinToString(", ") { "`${it.name}`" }}",
                    at,
                )
            }
            return refs
        }

        // ---- references ----

        /** What a step at one place can name. */
        private inner class Here(
            private val around: List<Pair<WorkflowStep, Int>>,
            private val own: WorkflowStep,
        ) {
            private val step: SourceLocation get() = own.location

            /** What a condition around this step, or one before it that ends the run, says is not null here. */
            private val present: Set<String> by lazy {
                val found = mutableSetOf<String>()

                /** What a write answers is there where its `effect` is that it was done. */
                fun done(
                    c: WorkflowExpr,
                    name: String,
                    value: String?,
                ) {
                    val ref = c.inputs.first { it.name == name }.ref
                    if (value != DONE || ref.column != EFFECT) return
                    found += outputs[ref.source]?.whenDone.orEmpty().map { "${ref.source}.$it" }
                }

                fun told(
                    s: WorkflowStep,
                    holds: Boolean,
                ) = tested[s]?.let { c ->
                    val names = WorkflowMissing.present(c.expr, holds)
                    found += c.inputs.filter { it.name in names }.map { it.ref.text }
                    if (holds) WorkflowMissing.equal(c.expr).forEach { (name, value) -> done(c, name, value) }
                }

                // A case is a constant and never null, so a value that equals one is there.
                fun matched(s: WorkflowStep.Switch) =
                    tested[s]?.let { on ->
                        val name = (on.expr as? RuleExpr.Input)?.name
                        found += on.inputs.filter { it.name == name }.map { it.ref.text }
                    }
                var list = decl.steps
                for ((inside, branch) in around + (own to -1)) {
                    for (before in list.takeWhile { it !== inside }) {
                        if (before is WorkflowStep.If) {
                            if (before.then.any { it.ends() }) told(before, holds = false)
                            if (before.otherwise.orEmpty().any { it.ends() }) told(before, holds = true)
                        }
                        if (before is WorkflowStep.Switch && before.otherwise.orEmpty().any { it.ends() }) {
                            matched(before)
                        }
                    }
                    if (branch < 0) break
                    if (inside is WorkflowStep.If) told(inside, holds = branch == 0)
                    if (inside is WorkflowStep.Switch && branch < inside.cases.size) {
                        matched(inside)
                        val on = tested[inside]
                        val name = (on?.expr as? RuleExpr.Input)?.name
                        if (on != null && name != null) done(on, name, constants[inside]?.get(branch)?.text)
                    }
                    list = inside.blocks[branch]
                }
                found
            }

            /** On every way to this step the one that has the name has run. It is no step of another branch: see [visible]. */
            private fun hasRun(name: String): Boolean {
                val there = places.getValue(name).around
                return there.size <= around.size &&
                    there.zip(around).all { (a, b) -> a.first === b.first }
            }

            /** A step that did not run returned no set, which is something else than an empty one. */
            fun whole(
                set: String,
                at: SourceLocation,
                more: String = "",
            ) {
                if (hasRun(set)) return
                val there = places.getValue(set).step.location
                fail(
                    TtrpDiagnosticId.WF_029,
                    "`$set` is a set, and the step that returns it (line ${there.line}) may not have run here$more",
                    at,
                )
            }

            private fun missing(
                text: String,
                source: String,
                optional: Boolean,
            ) = (optional || !hasRun(source)) && text !in present

            fun argument(arg: RuleSetArg): WorkflowRef? {
                val e = arg.value as? ColumnRef
                if (e == null) {
                    fail(
                        TtrpDiagnosticId.WF_009,
                        "`${arg.name}: ${ExprText.render(arg.value)}` is no reference",
                        arg.location,
                    )
                    return null
                }
                return reference((e.port?.split('.') ?: emptyList()) + e.column, e.location)
            }

            fun reference(
                parts: List<String>,
                at: SourceLocation,
                /** A set is said to be uncertain here; otherwise the caller says it. */
                certain: Boolean = true,
            ): WorkflowRef? {
                val text = parts.joinToString(".")
                val first = parts.first()
                if (first == REQUEST) {
                    val fields = request ?: return null
                    val column = fields.columns.firstOrNull { parts.size == 2 && it.name == parts[1] }
                    if (column == null) {
                        fail(
                            TtrpDiagnosticId.WF_011,
                            "the request has no field `${parts.drop(1).joinToString(".")}`",
                            at,
                        )
                        return null
                    }
                    return WorkflowRef(
                        text,
                        REQUEST,
                        column.name,
                        false,
                        column.type,
                        at,
                        column.optional && text !in present,
                    )
                }
                if (!visible(first, text, at)) return null
                if (first !in outputs) {
                    fail(TtrpDiagnosticId.WF_011, "`$first` is a step without an output", at)
                    return null
                }
                val output = outputs[first] ?: return null.also { sound = false }
                val columns = output.columns
                if (columns == null) {
                    if (parts.size == 1) {
                        val missing = missing(text, first, output.mayBeMissing)
                        val ofWrite = missing && null in output.ofWrite
                        return WorkflowRef(
                            text,
                            first,
                            null,
                            false,
                            output.value,
                            at,
                            missing,
                            ofWrite,
                            output.held[null],
                        )
                    }
                    fail(TtrpDiagnosticId.WF_011, "`$first` is one value and has no `${parts[1]}`", at)
                    return null
                }
                if (parts.size == 1) {
                    if (output.set) {
                        if (certain) whole(first, at)
                        return WorkflowRef(text, first, null, true, null, at)
                    }
                    fail(TtrpDiagnosticId.WF_017, "`$first` is a row — name one of its columns", at)
                    return null
                }
                val type = columns[parts[1]]
                if (type == null || parts.size > 2) {
                    val known = columns.keys.joinToString(", ") { "`$it`" }
                    fail(
                        TtrpDiagnosticId.WF_011,
                        "`$first` has no output `${parts.drop(1).joinToString(".")}`, but $known",
                        at,
                    )
                    return null
                }
                // The one value of a set is null when the set is empty.
                val missing = missing(text, first, output.set || parts[1] in output.optional)
                val ofWrite = missing && parts[1] in output.ofWrite
                return WorkflowRef(text, first, parts[1], false, type, at, missing, ofWrite, output.held[parts[1]])
            }

            private fun visible(
                name: String,
                text: String,
                at: SourceLocation,
            ): Boolean {
                val place = places[name]
                if (place == null) {
                    fail(TtrpDiagnosticId.WF_011, "nothing is named `$name` here", at)
                    return false
                }
                val line = place.step.location.line
                val common =
                    around
                        .zip(place.around)
                        .takeWhile { (a, b) ->
                            a.first === b.first && a.second == b.second
                        }.size
                val theirs = place.around.getOrNull(common)
                val ours = around.getOrNull(common)
                return when {
                    theirs != null && ours != null && theirs.first === ours.first -> {
                        fail(
                            TtrpDiagnosticId.WF_012,
                            "`$text` is read in another branch than the one that has it (line $line): never do both run",
                            at,
                        )
                        false
                    }
                    name !in outputs && place.step.location.offsetEnd > step.offsetStart -> {
                        fail(TtrpDiagnosticId.WF_013, "`$text` is read before the step in line $line has run", at)
                        false
                    }
                    place.around.drop(common).any { it.first is WorkflowStep.ForEach } ||
                        (place.step is WorkflowStep.ForEach && name !in items) -> {
                        fail(
                            TtrpDiagnosticId.WF_014,
                            "`$text` is of a `for each` (line $line), and is read outside it",
                            at,
                        )
                        false
                    }
                    else -> true
                }
            }

            fun expression(
                e: Expression,
                condition: Boolean = false,
            ): WorkflowExpr? {
                val before = sound
                sound = true
                val names = Inputs(this, e.location)
                val typed = RuleTyper(names).value(e, inBinding = true)
                if (condition && typed != null && typed.type != null && typed.type != RuleType.BOOL) {
                    fail(
                        TtrpDiagnosticId.RUL_009,
                        "`${ExprText.render(e)}` is ${typed.type}, not a condition",
                        e.location,
                    )
                }
                // An expression that is wrong has its message, and what it asks of a set is not said beside it.
                if (typed != null) names.summarised.forEach { (set, said) -> whole(set, said.first, said.second) }
                val fine = sound && typed != null
                sound = before && fine
                return if (fine) WorkflowExpr(typed!!, names.inputs.values.toList()) else null
            }
        }

        /** The names an expression uses, each with the name its SQL has for it. */
        private inner class Inputs(
            private val here: Here,
            private val expression: SourceLocation,
        ) : RuleNames {
            val inputs = linkedMapOf<String, WorkflowInput>()
            private val broken = mutableSetOf<String>()

            /** The sets the expression is computed from, each with what to say when it may not have been read. */
            val summarised = linkedMapOf<String, Pair<SourceLocation, String>>()

            /** The reference that was read last. */
            private var asked = ""

            override val where = "a workflow"

            override fun input(name: String): CheckedInput? {
                val output = outputs[name]?.takeIf { it.set } ?: return null
                val ref = here.reference(listOf(name), expression, certain = false)
                if (ref == null) {
                    broken += name
                    return null
                }
                summarised.putIfAbsent(name, expression to "")
                val input = inputs.getOrPut(name) { WorkflowInput(free(name), ref, output.columns) }
                return CheckedInput(input.name, output.columns, null)
            }

            override fun reference(
                parts: List<String>,
                at: SourceLocation,
            ): RuleExpr? {
                val first = parts.first()
                if (parts.size == 1 && outputs[first]?.set == true) return null
                val ref = here.reference(parts, at)
                asked = parts.joinToString(".")
                if (ref == null) {
                    broken += first
                    return null
                }
                val input = inputs.getOrPut(ref.text) { WorkflowInput(free(parts.joinToString("_")), ref) }
                return RuleExpr.Input(input.name, ref.type ?: RuleType.TEXT)
            }

            private fun free(wanted: String): String =
                generateSequence(wanted) { "${it}_" }.first { n -> inputs.values.none { it.name.equals(n, true) } }

            override fun summarised(
                set: String,
                at: SourceLocation,
            ) {
                val alone = "; `$asked` alone is allowed, and is null then"
                if (outputs[set]?.set == true) summarised.putIfAbsent(set, at to alone)
            }

            override fun mayBeEqual(
                a: RuleExpr,
                b: RuleExpr,
                set: String?,
                e: Expression,
            ): Boolean {
                val all = inputs.values
                if (!neverEqual(held(a, all, set), held(b, all, set))) return true
                noTemplate("`${ExprText.render(e)}`", a, b, all, set, e.location)
                return false
            }

            override fun binding(name: String): CheckedBinding? = null

            override fun isDeclared(name: String): Boolean = name in places

            override fun isBroken(name: String): Boolean = name in broken || (name in outputs && outputs[name] == null)

            override fun isRuleSet(name: String): Boolean = false

            override fun fail(
                id: TtrpDiagnosticId,
                message: String,
                at: SourceLocation,
            ) = this@OneWorkflow.fail(id, message, at)
        }

        private fun WorkflowExpr.missing() = inputs.filter { it.ref.mayBeMissing }.map { it.name }.toSet()

        /** Whether a value that can be null can be so because of what a write answers. */
        private fun WorkflowExpr.missingOfWrite(): Boolean {
            val ofWrite = inputs.filter { it.ref.ofWrite }.map { it.name }.toSet()
            return WorkflowMissing.mayBe(expr, ofWrite) || !WorkflowMissing.mayBe(expr, missing() - ofWrite)
        }

        // ---- what a write may depend on ----

        private fun judge(
            w: CheckedWorkflow,
            write: WorkflowTaint.Write,
        ) {
            val d = write.dependence
            val at = write.via?.location ?: write.step.location
            val inside = write.through.lastOrNull()
            val what =
                "the write `${write.step.name}`" + (inside?.let { " of the workflow `${it.name}`" } ?: "")
            val policies = (listOf(w) + write.through).filter { it.llm == LlmPolicy.CLOSED_STATIC_LIST }
            when {
                d.taint == Taint.FREE -> {
                    val how = if (write.arguments.taint == Taint.FREE) "is given" else "is reached on"
                    fail(TtrpDiagnosticId.WF_021, "$what $how free text that an LLM wrote", at)
                }
                d.silent.isNotEmpty() ->
                    fail(
                        TtrpDiagnosticId.WF_023,
                        "$what follows the typing of ${d.silent.sorted().joinToString(", ") { "`$it`" }}, " +
                            "which does not say that a write may",
                        at,
                    )
                d.taint != Taint.TEMPLATED -> Unit
                policies.isNotEmpty() && inside == null ->
                    fail(
                        TtrpDiagnosticId.WF_022,
                        "$what depends on a template that an LLM filled, and the workflow allows closed lists only",
                        at,
                    )
                policies.isNotEmpty() ->
                    fail(
                        TtrpDiagnosticId.WF_024,
                        "$what depends on a template that an LLM filled, and `${policies.first().name}` allows " +
                            "closed lists only",
                        at,
                    )
                inside != null && !inside.needsApproval(write.step) ->
                    fail(
                        TtrpDiagnosticId.WF_025,
                        "$what depends here on a template that an LLM filled, and by its own text it asks for no approval",
                        at,
                    )
            }
        }

        private fun deployments(w: CheckedWorkflow) =
            index
                .objectsByQname.values
                .filterIsInstance<WorkflowDeployment>()
                .filter { it.workflow == w.name }
                .sortedBy { it.qname.name }

        /** The first call of an agent that [w] reaches, itself or through a `do`, with the workflow that holds it. */
        private fun agentCall(w: CheckedWorkflow): Pair<CheckedWorkflow, CheckedStep.Call>? =
            w.allSteps.firstNotNullOfOrNull { s ->
                when (s) {
                    is CheckedStep.Call -> (w to s).takeIf { s.operation.operationKind == "golem" }
                    is CheckedStep.Do -> agentCall(s.workflow)
                    else -> null
                }
            }

        /** An agent is asked with the token of a service, and a run as the caller or the user has none. */
        private fun asksAnAgent(w: CheckedWorkflow) {
            val (holder, step) = agentCall(w) ?: return
            val where = "`${step.name}`" + if (holder === w) "" else " of the workflow `${holder.name}`"
            for (d in deployments(w)) {
                val whom =
                    when (d.runAs) {
                        WorkflowRunAs.Caller -> "as the caller"
                        WorkflowRunAs.OnBehalfOf -> "on behalf of the user"
                        else -> continue
                    }
                report(
                    TtrpDiagnosticId.WF_031,
                    "the deployment `${d.qname.name}` runs `${w.name}` $whom, and the service asks no agent then: " +
                        "the step $where cannot run",
                    decl.nameLocation,
                    Severity.WARNING,
                )
            }
        }

        private fun onBehalfOf(w: CheckedWorkflow) {
            if (!w.writes) return
            deployments(w)
                .filter { it.runAs == WorkflowRunAs.OnBehalfOf }
                .forEach {
                    report(
                        TtrpDiagnosticId.WF_026,
                        "`${w.name}` writes, and the deployment `${it.qname.name}` runs it on behalf of the user: " +
                            "every user needs the right to the write",
                        decl.nameLocation,
                        Severity.WARNING,
                    )
                }
        }
    }

    companion object {
        const val REQUEST = "request"
        private const val RESERVED = "ttr"
        private const val JOINT = "__"
        private const val LONGEST_NAME = 64

        /** What the lexer takes as part of a name and the XML 1.0 of the Java platform does not. */
        private val NOT_IN_XML_NAMES =
            listOf(
                0xD7..0xD7,
                0xF7..0xF7,
                0x132..0x133,
                0x13F..0x140,
                0x149..0x149,
                0x17F..0x17F,
                0x1C4..0x1CC,
                0x1F1..0x1F3,
                0x1F6..0x1F9,
                0x218..0x24F,
            ).map { Char(it.first)..Char(it.last) }
        private const val REFUSED_BY = "refusedBy"
        private const val REASON = "reason"
        private const val EFFECT = "effect"

        /** The `effect` of a write that its target has confirmed. */
        private const val DONE = "done_confirmed"
        val WRITE_OUTPUTS = listOf(EFFECT, REFUSED_BY, REASON)

        /** What an agent answers whose operation has no `response`: its words, in one row. */
        private val WORDS = WorkflowSchema("words", listOf(WorkflowColumn("text", RuleType.TEXT)))
        private const val TIMEOUT = "timeout"
        private const val RETRY = "retry"
        private const val NO_RETRY = "none"

        /** The units of a `def operation`'s `timeout:`, as the validators of the model take them. */
        private val DURATION_UNITS =
            setOf("seconds", "minutes", "hours", "days", "working_days", "weeks", "months")
        private val TRUE = RuleExpr.Const("true", RuleType.BOOL)
    }
}
