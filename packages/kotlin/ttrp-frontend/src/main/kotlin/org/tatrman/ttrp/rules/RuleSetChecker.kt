// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import org.tatrman.ttrp.ast.CellTest
import org.tatrman.ttrp.ast.RuleCell
import org.tatrman.ttrp.ast.RuleIf
import org.tatrman.ttrp.ast.RuleInput
import org.tatrman.ttrp.ast.RuleOutcome
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ModelIndex
import org.tatrman.ttrp.yaml.PieceFiles
import org.tatrman.ttr.metadata.model.AutomationClosedList
import java.math.BigDecimal

/** The rule sets of a project by name — only those every check passed — and what the checks found. */
data class RuleLibrary(
    val ruleSets: Map<String, CheckedRuleSet>,
    val diagnostics: List<TtrpDiagnostic>,
    /** Every rule set that is written, with the document it is in; one that is not in [ruleSets] has an error. */
    val written: Map<String, String> = emptyMap(),
    /** The documents of each rule set that is written more than once; none of them is in [ruleSets]. */
    val doubled: Map<String, List<String>> = emptyMap(),
    /** What a finding adds that names a rule set the project does not have. */
    val unread: String = "",
) {
    /** The findings inside [file]: a rule set of another document is that document's to report. */
    fun diagnosticsOf(file: String): List<TtrpDiagnostic> = diagnostics.filter { it.location.file == file }
}

/**
 * Checks the rule sets of a project together (TTRP-RUL-*): a rule set is a named piece of the project, so a name written
 * in one document finds the rule set of another. A schema is the document's own `def schema`, else a row schema of the
 * model that the document's imports bring into scope.
 */
class RuleSetChecker(
    private val modelIndex: ModelIndex? = null,
) {
    private val diagnostics = mutableListOf<TtrpDiagnostic>()
    private val declared = LinkedHashMap<String, Pair<TtrpDocument, RulesDecl>>()
    private val checked = mutableMapOf<String, CheckedRuleSet?>()
    private val underway = mutableListOf<String>()

    /** Where each rule set under way is used by the one before it. */
    private val usedAt = mutableMapOf<String, SourceLocation>()

    /** The uses that close a circle; the circle has been reported for them. */
    private val circular = mutableSetOf<SourceLocation>()

    /** The rule sets that no one may use although their own checks say nothing: see [check]. */
    private val doubled = LinkedHashMap<String, MutableSet<String>>()
    private var misread: Set<String> = emptySet()

    /**
     * Checks the rule sets of [documents]. One in a document of [misread], the files in which the parser found an error,
     * is checked like the others and then given to nobody: what is left of it is not what was written. So is one that is
     * written twice, for nothing says which of the two is meant; [alsoIn] tells the files that a rule set of a document is
     * written in as well and that gave no rule set, because they cannot be read.
     */
    fun check(
        documents: List<TtrpDocument>,
        misread: Set<String> = emptySet(),
        alsoIn: (name: String, file: String) -> List<String> = { _, _ -> emptyList() },
    ): RuleLibrary {
        this.misread = misread
        for (doc in documents) {
            for (decl in doc.statements.filterIsInstance<RulesDecl>()) {
                val first = declared[decl.name]
                when {
                    decl.name in RESERVED_RULE_SETS ->
                        report(
                            TtrpDiagnosticId.RUL_017,
                            "a rule set cannot be named `${decl.name}` — that is a function",
                            decl.nameLocation,
                        )
                    first != null -> {
                        val there = first.second.nameLocation
                        doubled.getOrPut(decl.name) { linkedSetOf(there.file) } += decl.nameLocation.file
                        twice(decl.name, there, decl.nameLocation)
                        if (there.file != decl.nameLocation.file) twice(decl.name, decl.nameLocation, there)
                    }
                    else -> declared[decl.name] = doc to decl
                }
            }
        }
        for ((name, written) in declared) {
            val at = written.second.nameLocation
            val files = doubled[name].orEmpty()
            for (file in alsoIn(name, at.file).filterNot { it in files }) {
                doubled.getOrPut(name) { linkedSetOf(at.file) } += file
                report(TtrpDiagnosticId.RUL_001, "the rule set `$name` is also written in $file", at)
            }
        }
        declared.keys.toList().forEach { ruleSet(it) }
        val sound = declared.keys.mapNotNull { name -> checked[name]?.let { name to it } }.toMap()
        return RuleLibrary(
            sound,
            diagnostics.toList(),
            declared.mapValues { it.value.second.nameLocation.file },
            doubled.mapValues { it.value.toList() },
        )
    }

    private fun report(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
    ) {
        diagnostics += TtrpDiagnostic(id, Severity.ERROR, message, at)
    }

    private fun twice(
        name: String,
        first: SourceLocation,
        at: SourceLocation,
    ) = report(TtrpDiagnosticId.RUL_001, "the rule set `$name` is also written in ${first.file}:${first.line}", at)

    private fun ruleSet(name: String): CheckedRuleSet? {
        if (name in checked) return checked[name]
        val (doc, decl) = declared.getValue(name)
        underway += name
        val result = OneRuleSet(doc, decl).check()?.takeUnless { name in doubled || decl.nameLocation.file in misread }
        underway -= name
        checked[name] = result
        return result
    }

    /** The checks of one rule set. Every problem is reported; the result is null when there was any. */
    private inner class OneRuleSet(
        private val doc: TtrpDocument,
        private val decl: RulesDecl,
    ) : RuleNames {
        private var sound = true
        private val inputs = LinkedHashMap<String, CheckedInput>()
        private val written = decl.bindings.associateBy { it.name }
        private val bound = LinkedHashMap<String, CheckedBinding?>()
        private val path = mutableListOf<String>()
        private val schemas = LinkedHashMap<String, Map<String, RuleType>>()
        private val typer = RuleTyper(this)

        override fun fail(
            id: TtrpDiagnosticId,
            message: String,
            at: SourceLocation,
        ) {
            sound = false
            report(id, message, at)
        }

        fun check(): CheckedRuleSet? {
            names()
            decl.inputs.forEach { i -> if (i.name !in inputs) input(i)?.let { inputs[i.name] = it } }
            decl.bindings.forEach { binding(it.name) }
            val decision = decl.decisions.firstOrNull()
            if (decl.decisions.size != 1) {
                fail(
                    TtrpDiagnosticId.RUL_013,
                    if (decision == null) {
                        "`${decl.name}` has no decision"
                    } else {
                        "`${decl.name}` has ${decl.decisions.size} decisions"
                    },
                    decl.decisions.getOrNull(1)?.location ?: decl.nameLocation,
                )
            }
            val values = LinkedHashMap<String, RuleType>()
            val untyped = mutableSetOf<String>()
            val outcomes = Outcomes(values, untyped)
            var mode = RuleMode.FIRST
            val rows = mutableListOf<CheckedRow>()
            var otherwise: CheckedOutcome? = null
            when (decision) {
                is RuleTable -> {
                    mode = mode(decision)
                    val columns = decision.columns.map { typer.name(it.parts, it.location) }
                    val names = decision.columns.map { it.parts.joinToString(".") }
                    columns.forEachIndexed { i, c ->
                        if (c != null && columns.indexOf(c) < i) {
                            fail(
                                TtrpDiagnosticId.RUL_002,
                                "the `switch` has the column `${names[i]}` twice",
                                decision.columns[i].location,
                            )
                        }
                    }
                    if (decision.rows.isEmpty()) {
                        fail(TtrpDiagnosticId.RUL_013, "the `switch` of `${decl.name}` has no row", decision.location)
                    }
                    for (row in decision.rows) {
                        val tests =
                            row.cells.mapIndexedNotNull { i, c ->
                                columns[i]?.let { cell(c, it, names[i], mode) }
                            }
                        rows += CheckedRow(tests, outcomes.check(row.outcome), row.location)
                    }
                    otherwise = decision.otherwise?.let { outcomes.check(it) }
                    // A table of a YAML text with an error has cells and rows that are not what was written.
                    val asWritten = !(decl.nameLocation.file in misread && PieceFiles.isYaml(decl.nameLocation.file))
                    if (sound && asWritten) {
                        val seen = columns.mapIndexed { i, c -> RuleCoverage.Column(names[i], c!!) }
                        for (f in RuleCoverage(
                            decl.name,
                            seen,
                            rows,
                            mode,
                            otherwise != null,
                            decision.location,
                            ::domain,
                        ).findings()) {
                            if (f.severity == Severity.ERROR) sound = false
                            diagnostics += TtrpDiagnostic(f.id, f.severity, f.message, f.at)
                        }
                    }
                }
                is RuleIf -> {
                    for ((condition, outcome) in decision.branches) {
                        val test =
                            typer
                                .condition(
                                    condition,
                                )?.let { listOf(CheckedTest.Condition(it, ExprText.render(condition))) }
                        rows += CheckedRow(test.orEmpty(), outcomes.check(outcome), outcome.location)
                    }
                    otherwise = outcomes.check(decision.otherwise)
                }
                null -> Unit
            }
            (untyped - values.keys).forEach { values[it] = RuleType.TEXT }
            if (!sound) return null
            val ordered = ordered()
            val uses =
                ordered.filterIsInstance<CheckedBinding.Use>().associate {
                    it.ruleSet.name to
                        it.ruleSet.fingerprint
                }
            return CheckedRuleSet(
                name = decl.name,
                inputs = inputs.values.toList(),
                bindings = ordered,
                mode = mode,
                rows = rows,
                otherwise = otherwise,
                values = values,
                fingerprint = RuleText.fingerprint(decl, schemas, uses),
                uses = uses.keys,
                location = decl.location,
                written = decl,
            )
        }

        /** Each input and each binding has one name of its own, written once. */
        private fun names() {
            val seen = mutableMapOf<String, String>()
            val all =
                decl.inputs.map { Triple(it.name, "input", it.location) } +
                    decl.bindings.map { Triple(it.name, "named value", it.location) }
            for ((name, what, at) in all) {
                if (isReserved(name)) {
                    fail(TtrpDiagnosticId.RUL_017, "`$name` cannot name an input or a value", at)
                }
                seen.put(name.lowercase(), what)?.let { before ->
                    fail(TtrpDiagnosticId.RUL_002, "`$name` is already the name of an $before".fixArticle(), at)
                }
            }
        }

        private fun String.fixArticle(): String = replace("an named", "a named")

        private fun input(i: RuleInput): CheckedInput? {
            if (i.isSet) {
                return schema(i)?.let { CheckedInput(i.name, it, null) }
            }
            val type = type(i.type)
            if (type == null) {
                fail(TtrpDiagnosticId.RUL_004, "`${i.type}` is not a type of one value", i.location)
                return null
            }
            return CheckedInput(i.name, null, type)
        }

        private fun type(spelling: String): RuleType? {
            if (spelling.startsWith(CLOSED_LIST)) {
                val list = spelling.removePrefix(CLOSED_LIST)
                val known = modelIndex?.automationAll()?.any { it.kind == "closed_list" && it.qname.name == list }
                return if (known == false) null else RuleType(RuleType.TEXT.column, closedList = list)
            }
            return ColumnType.parse(spelling)?.let { RuleType.of(it) }
        }

        private fun schema(i: RuleInput): Map<String, RuleType>? {
            schemas[i.type]?.let { return it }
            val own = doc.statements.filterIsInstance<SchemaDecl>().filter { it.name == i.type }
            val columns: List<Pair<String, RuleType?>> =
                if (own.size > 1) {
                    fail(
                        TtrpDiagnosticId.RUL_004,
                        "the schema `${i.type}` is written twice in this document",
                        i.location,
                    )
                    return null
                } else if (own.isNotEmpty()) {
                    own.first().columns.map { it.name to type(it.type) }
                } else {
                    val found = modelIndex?.findRowSchemas(i.type, ModelIndex.importsOf(doc)).orEmpty()
                    if (found.size != 1) {
                        val why =
                            when {
                                found.size > 1 -> "several row schemas in scope: ${found.joinToString {
                                    it.qualifiedName
                                }}"
                                ColumnType.parse(i.type) != null -> "a set has rows, so its type is a schema"
                                else -> "neither this document nor its imports bring in a schema of that name"
                            }
                        fail(TtrpDiagnosticId.RUL_004, "`set of ${i.type}` — $why", i.location)
                        return null
                    }
                    found.single().columns.map { c ->
                        c.name to ColumnType.of(c.type, c.length, c.precision)?.let { RuleType.of(it) }
                    }
                }
            columns.filter { it.second == null }.forEach { (name, _) ->
                fail(
                    TtrpDiagnosticId.RUL_004,
                    "the column `$name` of `${i.type}` has a type a rule set does not take",
                    i.location,
                )
            }
            columns.groupBy { it.first.lowercase() }.values.firstOrNull { it.size > 1 }?.let {
                fail(TtrpDiagnosticId.RUL_004, "`${i.type}` has the column `${it.last().first}` twice", i.location)
                return null
            }
            val typed = columns.mapNotNull { (name, type) -> type?.let { name to it } }.toMap()
            return typed.also { schemas[i.type] = it }
        }

        // ---- names ----

        override fun input(name: String): CheckedInput? = inputs[name]

        override fun isDeclared(name: String): Boolean = name in written || decl.inputs.any { it.name == name }

        override fun isBroken(name: String): Boolean =
            (name in bound && bound[name] == null) || (decl.inputs.any { it.name == name } && name !in inputs)

        override fun binding(name: String): CheckedBinding? {
            if (name in bound) return bound[name]
            val b = written[name] ?: return null
            if (name in path) {
                val cycle = path.dropWhile { it != name } + name
                fail(TtrpDiagnosticId.RUL_005, "`${cycle.joinToString("` uses `")}`", b.location)
                bound[name] = null
                return null
            }
            path += name
            val value = (b.value as? FunctionCall)?.takeIf { it.isUse() }
            val result =
                if (value != null) {
                    use(name, value)
                } else {
                    typer.value(b.value, inBinding = true)?.let {
                        if (it.type == null) {
                            fail(TtrpDiagnosticId.RUL_009, "`$name` is only `null`, so it has no kind", b.location)
                            null
                        } else {
                            CheckedBinding.Value(name, it)
                        }
                    }
                }
            path -= name
            if (name !in bound) bound[name] = result
            return bound[name]
        }

        private fun FunctionCall.isUse() = function.value.isNotEmpty() && function.name in declared

        override fun isRuleSet(name: String): Boolean = name in declared

        /** The bindings, each after those it uses ([bound] is filled depth first, so its order is that order). */
        private fun ordered(): List<CheckedBinding> = bound.values.filterNotNull()

        // ---- using another rule set ----

        private fun use(
            name: String,
            call: FunctionCall,
        ): CheckedBinding.Use? {
            val used = call.function.name
            if (used in underway) {
                circle(underway.dropWhile { it != used }, call.location)
                return null
            }
            usedAt[used] = call.location
            val target = ruleSet(used)
            if (target == null) {
                sound = false
                // The used rule set's own findings say why, in its own document; from another one they are not seen.
                val there = declared.getValue(used).second.location
                if (there.file != call.location.file && call.location !in circular) {
                    fail(
                        TtrpDiagnosticId.RUL_019,
                        "`$used` does not pass its checks — see ${there.file}:${there.line}",
                        call.location,
                    )
                }
                return null
            }
            if (target.mode == RuleMode.ALL) {
                fail(
                    TtrpDiagnosticId.RUL_018,
                    "`$used` has `mode: all` and can give several routes, so it has no one value to use",
                    call.location,
                )
                return null
            }
            val given = mutableMapOf<String, Expression>()
            call.args.forEachIndexed { i, arg ->
                val to = call.argNames.getOrNull(i)
                when {
                    to == null ->
                        fail(
                            TtrpDiagnosticId.RUL_008,
                            "`$used` takes its inputs by name: `<input>: <value>`",
                            arg.location,
                        )
                    target.inputs.none { it.name == to } ->
                        fail(TtrpDiagnosticId.RUL_008, "`$used` has no input `$to`", arg.location)
                    given.put(to, arg) != null ->
                        fail(TtrpDiagnosticId.RUL_008, "`$used` is given `$to` twice", arg.location)
                }
            }
            val values = LinkedHashMap<String, RuleExpr>()
            val sets = LinkedHashMap<String, String>()
            for (i in target.inputs) {
                val arg = given[i.name]
                when {
                    arg == null ->
                        if (call.argNames.none { it == null } || call.args.isEmpty()) {
                            fail(TtrpDiagnosticId.RUL_008, "`$used` is not given its input `${i.name}`", call.location)
                        }
                    i.isSet -> setArgument(used, i, arg)?.let { sets[i.name] = it }
                    else -> valueArgument(used, i, arg)?.let { values[i.name] = it }
                }
            }
            return CheckedBinding.Use(name, target, values, sets)
        }

        /** Reports the circle of [members], closed at [closing], once in every document that takes part. */
        private fun circle(
            members: List<String>,
            closing: SourceLocation,
        ) {
            sound = false
            val uses = members.mapIndexed { i, m -> m to (members.getOrNull(i + 1)?.let(usedAt::getValue) ?: closing) }
            circular += uses.map { it.second }
            for ((name, at) in uses.reversed().distinctBy { it.second.file }) {
                val from = members.indexOf(name)
                val turned = members.drop(from) + members.take(from) + name
                report(TtrpDiagnosticId.RUL_006, "`${turned.joinToString("` uses `")}`", at)
            }
        }

        private fun setArgument(
            used: String,
            input: CheckedInput,
            arg: Expression,
        ): String? {
            val name = (arg as? ColumnRef)?.takeIf { it.port == null }?.column
            val own = name?.let { inputs[it] }
            if (name != null && isBroken(name)) return null
            if (own == null || !own.isSet) {
                fail(
                    TtrpDiagnosticId.RUL_008,
                    "`${input.name}` of `$used` is a set — give it a set input",
                    arg.location,
                )
                return null
            }
            for ((column, type) in input.columns.orEmpty()) {
                val given = own.columns.orEmpty()[column]
                // `unknown` stands for a missing value only in a closed list, so a set keeps its lists on the way in.
                if (given == null || !fits(given, type) || given.closedList != type.closedList) {
                    fail(
                        TtrpDiagnosticId.RUL_008,
                        "`${input.name}` of `$used` needs a column `$column` of type $type, and `$name` has " +
                            (given?.let { "one of type $it" } ?: "none"),
                        arg.location,
                    )
                    return null
                }
            }
            return name
        }

        private fun valueArgument(
            used: String,
            input: CheckedInput,
            arg: Expression,
        ): RuleExpr? {
            val declared = input.type ?: return null
            val value = typer.value(arg)?.let { typer.asType(it, declared, arg.location) } ?: return null
            if (!fits(value.type, declared)) {
                fail(
                    TtrpDiagnosticId.RUL_008,
                    "`${input.name}` of `$used` is ${declared.article()}, and it is given ${value.type?.article()}",
                    arg.location,
                )
                return null
            }
            // The used rule set compares with it under the input's name, where nobody sees the text any more.
            typer.padded(value)?.let {
                fail(TtrpDiagnosticId.EXP_007, PaddedText.said(it), arg.location)
                return null
            }
            return value
        }

        /** Whether [from] goes into [to] without losing anything. */
        private fun fits(
            from: RuleType?,
            to: RuleType,
        ): Boolean =
            when {
                from == null || from.column.kind == to.column.kind && !to.isNumeric -> true
                !from.isNumeric || !to.isNumeric -> false
                to == RuleType.FLOAT || from == RuleType.INT -> true
                from == RuleType.FLOAT || to == RuleType.INT -> false
                else -> (from.column.scale ?: 0) <= (to.column.scale ?: 0)
            }

        // ---- the decision ----

        private fun mode(t: RuleTable): RuleMode {
            val written = t.mode ?: return RuleMode.EXCLUSIVE
            return RuleMode.of(written) ?: RuleMode.EXCLUSIVE.also {
                fail(TtrpDiagnosticId.RUL_014, "`mode: $written` is not a mode", t.location)
            }
        }

        private fun cell(
            c: RuleCell,
            column: RuleExpr,
            name: String,
            mode: RuleMode,
        ): CheckedTest? =
            if (c.tests.isEmpty()) {
                null
            } else {
                CheckedTest.Cell(column, c.tests.mapNotNull { test(it, column, mode) }, name, RuleText.cell(c))
            }

        /** What the checks know of a column's values beyond its type. */
        private fun domain(e: RuleExpr): RuleDomain =
            when (e) {
                is RuleExpr.Binding -> (bound[e.name] as? CheckedBinding.Value)?.let { domain(it.expr) } ?: RuleDomain()
                is RuleExpr.Used -> {
                    val used = (bound[e.binding] as? CheckedBinding.Use)?.ruleSet
                    if (used == null || e.output != "route") {
                        RuleDomain()
                    } else {
                        val outcomes = used.rows.map { it.outcome } + listOfNotNull(used.otherwise)
                        RuleDomain(
                            members = outcomes.map { it.route }.toSet(),
                            canBeMissing = used.otherwise == null && used.mode != RuleMode.EXCLUSIVE,
                        )
                    }
                }
                is RuleExpr.Summary ->
                    when (e.kind) {
                        SummaryKind.COUNT -> RuleDomain(least = BigDecimal.ZERO, canBeMissing = false)
                        SummaryKind.EXISTS -> RuleDomain(canBeMissing = e.condition != null)
                        else -> RuleDomain()
                    }
                is RuleExpr.IsNull -> RuleDomain(canBeMissing = false)
                // A closed list's missing value is its member `unknown`.
                is RuleExpr.Input ->
                    e.type.closedList?.let { RuleDomain(members(it), canBeMissing = false) } ?: RuleDomain()
                else -> RuleDomain()
            }

        /** The members of a closed list; null when the model is not at hand or has two of that name. */
        private fun members(list: String): Set<String>? =
            modelIndex
                ?.automationAll()
                ?.filterIsInstance<AutomationClosedList>()
                ?.filter { it.qname.name == list }
                ?.singleOrNull()
                ?.let { found -> found.items.map { it.name }.toSet() + "unknown" }

        private fun test(
            t: CellTest,
            column: RuleExpr,
            mode: RuleMode,
        ): CheckedCellTest? =
            when (t) {
                is CellTest.Missing -> CheckedCellTest.Missing
                is CellTest.Not -> CheckedCellTest.Not(t.tests.mapNotNull { test(it, column, mode) })
                is CellTest.Compare ->
                    against(t.value, column, mode, ordered = t.op !in EQUALITY, t.location)?.let {
                        CheckedCellTest.Compare(t.op, it)
                    }
                is CellTest.Range -> {
                    val from = against(t.from, column, mode, ordered = true, t.location)
                    val to = against(t.to, column, mode, ordered = true, t.location)
                    if (from == null || to == null) {
                        null
                    } else {
                        if (empty(from, to, t)) {
                            fail(
                                TtrpDiagnosticId.RUL_023,
                                "no value is in the range `${RuleText.test(t)}`",
                                t.location,
                            )
                        }
                        CheckedCellTest.Range(from, t.fromIncluded, to, t.toIncluded)
                    }
                }
            }

        private fun empty(
            from: RuleExpr,
            to: RuleExpr,
            t: CellTest.Range,
        ): Boolean {
            if (from !is RuleExpr.Const || to !is RuleExpr.Const) return false
            val a = RuleCoverage.value(from) as? BigDecimal ?: return false
            val b = RuleCoverage.value(to) as? BigDecimal ?: return false
            return a > b || (a.compareTo(b) == 0 && !(t.fromIncluded && t.toIncluded))
        }

        /** What a cell compares its column with. */
        private fun against(
            e: Expression,
            column: RuleExpr,
            mode: RuleMode,
            ordered: Boolean,
            at: SourceLocation,
        ): RuleExpr? {
            val value = typer.value(e) ?: return null
            if (value.type == null) {
                fail(
                    TtrpDiagnosticId.RUL_009,
                    "nothing compares with `null` — the cell for a missing value is `null`",
                    at,
                )
                return null
            }
            if (mode == RuleMode.EXCLUSIVE && value !is RuleExpr.Const && value !is RuleExpr.Input) {
                fail(
                    TtrpDiagnosticId.RUL_016,
                    "`${ExprText.render(e)}` is computed, and a cell of an `exclusive` table " +
                        "tests against a constant or an input",
                    at,
                )
                return null
            }
            return typer.comparison(column, value, ordered, at)?.second
        }

        private inner class Outcomes(
            private val values: MutableMap<String, RuleType>,
            private val untyped: MutableSet<String>,
        ) {
            fun check(o: RuleOutcome): CheckedOutcome {
                val set = LinkedHashMap<String, RuleExpr>()
                for (v in o.values) {
                    if (isReserved(v.name)) {
                        fail(TtrpDiagnosticId.RUL_017, "`${v.name}` cannot name a value of a verdict", v.location)
                    }
                    if (set.keys.any { it.equals(v.name, ignoreCase = true) }) {
                        fail(TtrpDiagnosticId.RUL_002, "the row sets `${v.name}` twice", v.location)
                    }
                    (values.keys + untyped).firstOrNull { it != v.name && it.equals(v.name, ignoreCase = true) }?.let {
                        if (it !in set) {
                            fail(
                                TtrpDiagnosticId.RUL_002,
                                "`${v.name}` and `$it` of another row differ only in capitals",
                                v.location,
                            )
                        }
                    }
                    val value = typer.value(v.value) ?: continue
                    set[v.name] = value
                    val before = values[v.name]
                    val type = RuleType.common(before, value.type)
                    when {
                        type != null -> values[v.name] = type
                        before == null -> untyped += v.name
                        else ->
                            fail(
                                TtrpDiagnosticId.RUL_009,
                                "`${v.name}` is ${before.article()} in another row and ${value.type?.article()} here",
                                v.location,
                            )
                    }
                }
                return CheckedOutcome(o.route, because(o), set)
            }

            private fun because(o: RuleOutcome): List<BecausePart> {
                val text = o.because ?: return emptyList()
                val parts = mutableListOf<BecausePart>()
                var at = 0

                fun literal(s: String) {
                    if ('{' in s || '}' in s) {
                        fail(
                            TtrpDiagnosticId.RUL_003,
                            "the reason has a brace that is not part of a `{name}`",
                            o.location,
                        )
                    }
                    if (s.isNotEmpty()) parts += BecausePart.Text(s)
                }
                for (m in FILL.findAll(text)) {
                    literal(text.substring(at, m.range.first))
                    at = m.range.last + 1
                    typer.name(m.groupValues[1].trim().split('.'), o.location)?.let { parts += BecausePart.Fill(it) }
                }
                literal(text.substring(at))
                return parts
            }
        }
    }

    companion object {
        internal const val CLOSED_LIST = "closed_list."
        private val EQUALITY = setOf("=", "<>")
        private val FILL = Regex("""\{([^{}]*)}""")
        private val RESERVED_RULE_SETS = RuleTyper.FUNCTIONS + SummaryKind.entries.map { it.spelling }

        /** The island's own columns: a value or an input of such a name would hide one. */
        internal fun isReserved(name: String) =
            name.lowercase().let { it == "route" || it == "because" || it.startsWith("ttr_") }
    }
}

internal fun RuleType.article(): String = (if (toString().first() in "aeiou") "an " else "a ") + this
