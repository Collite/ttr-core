// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttr.metadata.model.AutomationParameter
import org.tatrman.ttr.parser.model.AutoValue
import org.tatrman.ttr.semantics.ParameterType
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RuleSetArg
import org.tatrman.ttrp.ast.RuleSetCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.rules.CheckedInput
import org.tatrman.ttrp.rules.CheckedOutcome
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleLibrary
import org.tatrman.ttrp.rules.RuleType

/**
 * Connects the inputs of the rule set a decision names (TTRP-REC-100…104). A set input takes a port; a value input takes
 * a column of a port, or a parameter; an input that is not written takes what has its name. Every rows it reads carry the
 * recipe's key, so that the decision knows which candidate they belong to.
 */
internal class DecisionRules(
    private val recipe: RecipeDecl,
    private val library: RuleLibrary?,
    private val candidatesRow: Row?,
    private val contexts: List<ContextInfo>,
    private val keyColumns: List<String>,
    /** The closed list a column of a context is an item of, where that is known. */
    private val listOf: (context: String, column: String) -> String?,
    private val parameterOf: (String) -> AutomationParameter?,
) {
    val diagnostics = mutableListOf<TtrpDiagnostic>()

    /**
     * An input reads what is wrong itself, and that is reported there: a context whose schema or LLM call is not found,
     * or a parameter that the imports lack or have twice, or that has no type that one has.
     */
    private var incomplete = false

    /** An `in` port of the decision: the rows behind it; [context] is null for the candidates. */
    private data class Port(
        val name: String,
        val context: String?,
        val row: Row?,
        val keyed: Boolean,
    )

    private val candidatesPort =
        recipe.candidates
            .firstOrNull()
            ?.ports
            ?.firstOrNull { it.kind == PortKind.OUT }
            ?.name

    private val ports: Map<String, Port> =
        recipe.decisions
            .firstOrNull()
            ?.ports
            .orEmpty()
            .mapNotNull { p ->
                if (p.name == candidatesPort) {
                    Port(p.name, null, candidatesRow, keyed = true)
                } else {
                    contexts
                        .firstOrNull { it.name == p.name }
                        ?.let { Port(p.name, it.name, it.row, it.contextClass == ContextClass.PER_CANDIDATE) }
                }
            }.associateBy { it.name }

    fun check(call: RuleSetCall): RecipeRules? {
        val ruleSet = library?.ruleSets?.get(call.name)
        if (ruleSet == null) {
            val file = library?.written?.get(call.name)
            fail(
                TtrpDiagnosticId.REC_100,
                if (file == null) {
                    "no rule set of this project is named `${call.name}`${library?.unread.orEmpty()}"
                } else if (call.name in library.doubled) {
                    "the rule set `${call.name}` is written twice, in " +
                        library.doubled.getValue(call.name).joinToString(" and in ")
                } else {
                    "the rule set `${call.name}` has an error of its own, in $file"
                },
                call.nameLocation,
            )
            return null
        }
        for ((name, args) in call.args.groupBy { it.name }) {
            if (ruleSet.inputs.none { it.name == name }) {
                fail(TtrpDiagnosticId.REC_102, "`${call.name}` has no input `$name`", args.first().location)
            } else {
                args.drop(1).forEach {
                    fail(
                        TtrpDiagnosticId.REC_102,
                        "the input `$name` of `${call.name}` is connected twice",
                        it.location,
                    )
                }
            }
        }
        checkValueNames(ruleSet, call)
        val inputs = LinkedHashMap<String, RecipeRuleInput>()
        for (input in ruleSet.inputs) {
            val arg = call.args.firstOrNull { it.name == input.name }
            val connected = if (arg == null) byName(input, call) else written(input, arg)
            connected?.let { inputs[input.name] = it }
        }
        return RecipeRules(ruleSet, inputs).takeIf { diagnostics.isEmpty() && !incomplete }
    }

    /** A verdict row has the key columns beside the values the rule set sets. */
    private fun checkValueNames(
        ruleSet: CheckedRuleSet,
        call: RuleSetCall,
    ) = ruleSet.values.keys.forEach { value ->
        val key = keyColumns.firstOrNull { it.equals(value, ignoreCase = true) } ?: return@forEach
        fail(
            TtrpDiagnosticId.REC_104,
            "`${ruleSet.name}` sets a value `$value`, and `$key` is a key column of the recipe",
            call.nameLocation,
        )
    }

    private fun byName(
        input: CheckedInput,
        call: RuleSetCall,
    ): RecipeRuleInput? {
        val at = call.location
        if (input.isSet) {
            ports[input.name]?.let { return set(input, it, at) }
            fail(
                TtrpDiagnosticId.REC_101,
                "nothing is connected to the set `${input.name}` of `${call.name}`, and the decision has no port of " +
                    "that name",
                at,
            )
            return null
        }
        val columns = ports.values.filter { it.row?.containsKey(input.name) == true }
        val parameter = input.name.takeIf { n -> recipe.parameters.any { it.text == n } }
        val found = columns.map { "`${it.name}.${input.name}`" } + listOfNotNull(parameter?.let { "`:$it`" })
        if (found.size != 1) {
            fail(
                TtrpDiagnosticId.REC_101,
                "nothing is connected to `${input.name}` of `${call.name}`, and " +
                    if (found.isEmpty()) {
                        "no column and no parameter has that name"
                    } else {
                        "${found.joinToString(" and ")} have that name"
                    },
                at,
            )
            return null
        }
        return if (parameter !=
            null
        ) {
            parameter(input, parameter, at)
        } else {
            column(input, columns.single(), input.name, at)
        }
    }

    private fun written(
        input: CheckedInput,
        arg: RuleSetArg,
    ): RecipeRuleInput? {
        val value = arg.value
        val at = arg.location
        if (value is ParamRef) {
            if (input.isSet) {
                return wrong(
                    "`${input.name}` is a set, and it is given the parameter `:${value.name}`",
                    at,
                )
            }
            return parameter(input, value.name, at)
        }
        if (value !is ColumnRef) {
            return wrong(
                "`${input.name}` is given `${ExprText.render(
                    value,
                )}`; it takes a port, a column of a port or a parameter — " +
                    "compute the value in a context or in the rule set",
                at,
            )
        }
        val portName = value.port ?: value.column
        val port =
            ports[portName] ?: return wrong(
                "`${input.name}` is given `${ExprText.render(value)}`, and the decision has no port `$portName`",
                at,
            )
        val whole = value.port == null
        return when {
            input.isSet && whole -> set(input, port, at)
            input.isSet ->
                wrong("`${input.name}` is a set, and it is given one column, `$portName.${value.column}`", at)
            whole ->
                wrong(
                    "`${input.name}` is one value, and it is given the rows of `$portName`; name one of its columns",
                    at,
                )
            else -> column(input, port, value.column, at)
        }
    }

    private fun set(
        input: CheckedInput,
        port: Port,
        at: SourceLocation,
    ): RecipeRuleInput? {
        if (!keyed(input, port, at)) return null
        val row = port.row ?: return unknownRow(input, port, at)
        val columns = input.columns.orEmpty()
        val missing = columns.keys.filter { it !in row }
        if (missing.isNotEmpty()) {
            return wrong(
                "the rows of `${port.name}` have no ${missing.joinToString(", ") { "`$it`" }}, which the set " +
                    "`${input.name}` needs",
                at,
            )
        }
        for ((name, type) in columns) {
            if (!fits(row[name], type)) return wrongType("`$name` of the set `${input.name}`", type, row[name], at)
            otherList(port, name, type)?.let {
                return wrong(
                    "`$name` of the set `${input.name}` is $type, and it is given an item of closed_list.$it",
                    at,
                )
            }
        }
        return RecipeRuleInput.Rows(port.context, columns.keys.associateWith { it })
    }

    private fun column(
        input: CheckedInput,
        port: Port,
        column: String,
        at: SourceLocation,
    ): RecipeRuleInput? {
        if (!keyed(input, port, at)) return null
        val row = port.row ?: return unknownRow(input, port, at)
        if (column !in row) return wrong("the rows of `${port.name}` have no column `$column`", at)
        val type = requireNotNull(input.type)
        if (!fits(row[column], type)) return wrongType("`${input.name}`", type, row[column], at)
        otherList(port, column, type)?.let {
            return wrong("`${input.name}` is $type, and it is given an item of closed_list.$it", at)
        }
        return RecipeRuleInput.Rows(port.context, mapOf(input.name to column))
    }

    /** The closed list a column is an item of, when the input wants an item of another. */
    private fun otherList(
        port: Port,
        column: String,
        wanted: RuleType,
    ): String? =
        port.context?.let { listOf(it, column) }?.takeIf { wanted.closedList != null && it != wanted.closedList }

    private fun parameter(
        input: CheckedInput,
        name: String,
        at: SourceLocation,
    ): RecipeRuleInput? {
        val type = requireNotNull(input.type)
        val given =
            when {
                name == AS_OF -> TtrpType.Datetime
                recipe.parameters.any { it.text == name } -> {
                    val parameter = parameterOf(name)
                    val known = ParameterType.of(parameter?.type)
                    if (parameter == null || known == null) {
                        incomplete = true
                        return null
                    }
                    known.bound(parameter.scale)
                }
                else -> {
                    fail(TtrpDiagnosticId.REC_020, "`:$name` is not in the recipe's `parameters:`", at)
                    return null
                }
            }
        // A column without a scale is what the database says; a parameter is written by a person, who can write one.
        if (given is TtrpType.Decimal && given.scale == null && type.column.kind == ColumnType.Kind.DECIMAL) {
            return wrong(
                "`${input.name}` is $type, and the parameter `$name` is a decimal without a scale, so its value " +
                    "could be rounded; give its type one: `{ type: decimal, length: 12, precision: 2 }`",
                at,
                hint = null,
            )
        }
        val scale = (given as? TtrpType.Decimal)?.scale
        val most = type.column.scale
        if (type.column.kind == ColumnType.Kind.DECIMAL && scale != null && most != null && scale > most) {
            return wrong(
                "`${input.name}` is $type, and the parameter `$name` has the scale $scale, so its value could be " +
                    "rounded; give its type a scale of $most or less",
                at,
                hint = null,
            )
        }
        if (!fits(given, type)) return wrongType("`${input.name}`", type, given, at)
        val written = parameterOf(name)?.value as? AutoValue.Num
        val value = written?.text?.toBigDecimalOrNull()?.stripTrailingZeros()
        if (given is TtrpType.Decimal && value != null && value.scale() > (given.scale ?: value.scale())) {
            return wrong(
                "the value ${value.toPlainString()} of the parameter `$name` has more digits after the point than " +
                    "its type, whose scale is ${given.scale}, so it would be rounded",
                at,
                hint = null,
            )
        }
        return RecipeRuleInput.Parameter(name)
    }

    private fun keyed(
        input: CheckedInput,
        port: Port,
        at: SourceLocation,
    ): Boolean {
        if (unknownGiven(port)) return false
        val whole = port.keyed && (port.row == null || port.row.keys.containsAll(keyColumns))
        // A per-candidate context without the key under its own name is reported where it is written (REC-004).
        if (!port.keyed) {
            wrong(
                "`${input.name}` is given `${port.name}`, whose rows do not say which candidate they belong to " +
                    "(${keyColumns.joinToString(", ") { "`$it`" }})",
                at,
            )
        }
        return whole
    }

    private fun unknownGiven(port: Port): Boolean {
        val form = recipe.contexts.firstOrNull { it.name == port.context }?.form
        val unknown = port.row == null && (form is IslandForm.Given || form is IslandForm.Llm)
        if (unknown) incomplete = true
        return unknown
    }

    private fun unknownRow(
        input: CheckedInput,
        port: Port,
        at: SourceLocation,
    ): RecipeRuleInput? {
        if (unknownGiven(port)) return null
        return wrong("`${input.name}` is given `${port.name}`, whose columns are not known", at)
    }

    private fun wrongType(
        what: String,
        wanted: RuleType,
        given: TtrpType?,
        at: SourceLocation,
    ): RecipeRuleInput? {
        val type = given?.let { ColumnType.spelled(it) } ?: "a value whose type is not known"
        val digits = wanted.column.scale
        if (digits != null && given?.let { ColumnType.plain(it) } is TtrpType.Decimal) {
            return wrong(
                "$what is $wanted, and it is given $type, so its value could be rounded; round it in the recipe, " +
                    "`round(…, $digits)`, or give the input more digits",
                at,
                hint = null,
            )
        }
        if (wanted == RuleType.INT && given?.let { RecipeTime.isNumber(it) } == true) {
            return wrong(
                "$what is $wanted, and it is given $type; round and cast it in the recipe, `cast(round(…) as int)`",
                at,
                hint = null,
            )
        }
        return wrong("$what is $wanted, and it is given $type", at)
    }

    /** [hint] is null where the message itself says what to write. */
    private fun wrong(
        message: String,
        at: SourceLocation,
        hint: String? = TtrpDiagnosticId.REC_103.suggestedAlternative,
    ): RecipeRuleInput? {
        fail(TtrpDiagnosticId.REC_103, message, at, hint)
        return null
    }

    private fun fail(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
        hint: String? = id.suggestedAlternative,
    ) {
        diagnostics += TtrpDiagnostic(id, Severity.ERROR, message, at, hint)
    }

    companion object {
        private const val AS_OF = "as_of"

        /** The routes the rule set can take, each once, in the order they are written. */
        fun routes(ruleSet: CheckedRuleSet): List<String> =
            (ruleSet.rows.map { it.outcome } + listOfNotNull<CheckedOutcome>(ruleSet.otherwise))
                .map { it.route }
                .distinct()

        /** Whether every value of [from] is one of [to]. A decimal whose digits nobody knows is taken at its word. */
        internal fun fits(
            from: TtrpType?,
            to: RuleType,
        ): Boolean =
            when (val given = from?.let { ColumnType.plain(it) }) {
                null -> false
                TtrpType.Integer -> to.isNumeric
                TtrpType.Float, TtrpType.Double -> to == RuleType.FLOAT
                TtrpType.Number -> to == RuleType.FLOAT || to.column.kind == ColumnType.Kind.DECIMAL
                is TtrpType.Decimal ->
                    to == RuleType.FLOAT ||
                        to.column.kind == ColumnType.Kind.DECIMAL &&
                        (given.scale ?: 0) <= (to.column.scale ?: 0)
                TtrpType.Bool -> to.column.kind == ColumnType.Kind.BOOL
                TtrpType.Str -> to.column.kind == ColumnType.Kind.TEXT
                TtrpType.Date -> to.column.kind == ColumnType.Kind.DATE
                TtrpType.Timestamp, TtrpType.Datetime -> to.column.isTimestamp
                else -> false
            }
    }
}
