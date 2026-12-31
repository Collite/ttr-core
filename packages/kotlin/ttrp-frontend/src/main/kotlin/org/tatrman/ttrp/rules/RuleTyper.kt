// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Digits
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** What the expressions of one rule set can name, and where their problems go. */
interface RuleNames {
    fun input(name: String): CheckedInput?

    fun binding(name: String): CheckedBinding?

    fun isDeclared(name: String): Boolean

    /** Declared, and already reported as wrong: what uses it says nothing more. */
    fun isBroken(name: String): Boolean

    fun isRuleSet(name: String): Boolean

    /** What a reference names that is no input of its own name, such as an output of a step; null when it names none. */
    fun reference(
        parts: List<String>,
        at: SourceLocation,
    ): RuleExpr? = null

    /** `the(<set>.<column>)` was read as the reference `<set>.<column>`; what holds for a summary holds for it. */
    fun summarised(
        set: String,
        at: SourceLocation,
    ) = Unit

    /**
     * [a] is asked whether it is [b], which has a type that compares with it; [e] is the expression that asks. A
     * column of the set [set] is a [RuleExpr.Member] in it. False when that is an error, which has been reported.
     */
    fun mayBeEqual(
        a: RuleExpr,
        b: RuleExpr,
        set: String?,
        e: Expression,
    ): Boolean = true

    /** How a problem names the place of the expression. */
    val where: String get() = "a rule set"

    fun fail(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
    )
}

/**
 * Resolves and types the expressions of a rule set: TTR-P's expression language, less what a pure function of declared
 * inputs has no use for (a `:parameter`, a duration, a cast), plus the summaries of a set. Null = reported.
 */
class RuleTyper(
    private val names: RuleNames,
) {
    /** The set a summary's condition runs over; null outside one. */
    private var members: CheckedInput? = null

    /** A summary is a named value's: elsewhere it has no name to refuse by, nor to record. */
    private var summaries = false

    fun value(
        e: Expression,
        inBinding: Boolean = false,
    ): RuleExpr? {
        // Naming a value can check the binding of that name first, in the middle of this one.
        val outer = members to summaries
        members = null
        summaries = inBinding
        return try {
            type(e)
        } finally {
            members = outer.first
            summaries = outer.second
        }
    }

    fun condition(e: Expression): RuleExpr? = value(e)?.let { bool(it, e) }

    private fun bool(
        x: RuleExpr,
        e: Expression,
    ): RuleExpr? =
        x.takeIf { it.type == null || it.type?.column?.kind == RuleType.BOOL.column.kind }
            ?: wrong("`${ExprText.render(e)}` is ${x.type?.article()}, not a condition", e.location)

    private fun wrong(
        message: String,
        at: SourceLocation,
    ): RuleExpr? = refuse(TtrpDiagnosticId.RUL_009, message, at)

    private fun refuse(
        id: TtrpDiagnosticId,
        message: String,
        at: SourceLocation,
    ): RuleExpr? {
        names.fail(id, message, at)
        return null
    }

    private fun type(e: Expression): RuleExpr? =
        when (e) {
            is Literal -> literal(e.value)
            is ColumnRef -> name((e.port?.split('.') ?: emptyList()) + e.column, e.location)
            is FunctionCall -> call(e)
            is AggregateCall ->
                if (e.distinct || SummaryKind.of(e.function.name) == null) {
                    notHere("`${ExprText.render(e)}`", e.location)
                } else {
                    summary(SummaryKind.of(e.function.name)!!, e.args, e)
                }
            is CaseWhen -> case(e)
            is InList -> {
                val value = type(e.expr)
                val items = e.items.map { type(it) }
                if (value == null || items.any { it == null }) {
                    null
                } else {
                    val pairs = items.map { comparison(value, it!!, ordered = false, e.location) }
                    when {
                        pairs.any { it == null } -> null
                        !pairs.all { names.mayBeEqual(it!!.first, it.second, members?.name, e) } -> null
                        else -> RuleExpr.In(value, pairs.map { it!!.second }, e.negated)
                    }
                }
            }
            is IsNull -> type(e.expr)?.let { RuleExpr.IsNull(it, e.negated) }
            else -> notHere("`${ExprText.render(e)}`", e.location)
        }

    private fun notHere(
        what: String,
        at: SourceLocation,
    ): RuleExpr? = refuse(TtrpDiagnosticId.RUL_010, "$what has no place in ${names.where}", at)

    private fun literal(v: LiteralValue): RuleExpr =
        when (v) {
            is LiteralValue.Str -> RuleExpr.Const(v.value, RuleType.TEXT)
            is LiteralValue.Bool -> RuleExpr.Const(v.value.toString(), RuleType.BOOL)
            is LiteralValue.Num -> {
                val number = BigDecimal(v.raw)
                val whole = number.scale() <= 0 && number.precision() <= MAX_INT_DIGITS
                RuleExpr.Const(
                    number.toPlainString(),
                    if (whole) RuleType.INT else RuleType.decimal(maxOf(number.scale(), 0)),
                )
            }
            LiteralValue.Null -> RuleExpr.Const(null, null)
        }

    // ---- names ----

    fun name(
        parts: List<String>,
        at: SourceLocation,
    ): RuleExpr? {
        val written = parts.joinToString(".")
        val set = members
        if (set != null) {
            val columns = set.columns.orEmpty()
            if (parts.size == 2 && parts[0] == set.name) {
                return columns[parts[1]]?.let { RuleExpr.Member(parts[1], it) } ?: unknownColumn(set, parts[1], at)
            }
            val column = columns[parts.first()]
            if (column != null && parts.size == 1) {
                if (names.isDeclared(parts.first())) {
                    return refuse(
                        TtrpDiagnosticId.RUL_012,
                        "`$written` is a column of `${set.name}` and also a name of ${names.where} — write " +
                            "`${set.name}.$written` for the column",
                        at,
                    )
                }
                return RuleExpr.Member(written, column)
            }
        }
        names.reference(parts, at)?.let { return it }
        val first = parts.first()
        val input = names.input(first)
        val binding = if (input == null) names.binding(first) else null
        return when {
            input != null && input.isSet ->
                refuse(
                    TtrpDiagnosticId.RUL_011,
                    "`$written` is a set, not a value — summarise it: `count(${input.name})`, `sum(${input.name}.<column>)`",
                    at,
                )
            input != null && parts.size == 1 -> RuleExpr.Input(first, input.type!!)
            binding is CheckedBinding.Value && parts.size == 1 -> RuleExpr.Binding(first, binding.expr.type)
            binding is CheckedBinding.Use && parts.size <= 2 -> used(binding, parts.getOrNull(1) ?: "route", at)
            names.isBroken(first) -> null
            else -> refuse(TtrpDiagnosticId.RUL_003, "nothing is named `$written` here", at)
        }
    }

    private fun unknownColumn(
        set: CheckedInput,
        column: String,
        at: SourceLocation,
    ): RuleExpr? = refuse(TtrpDiagnosticId.RUL_003, "the set `${set.name}` has no column `$column`", at)

    private fun used(
        b: CheckedBinding.Use,
        output: String,
        at: SourceLocation,
    ): RuleExpr? {
        val type = if (output == "route" || output == "because") RuleType.TEXT else b.ruleSet.values[output]
        return type?.let { RuleExpr.Used(b.name, output, it) }
            ?: refuse(TtrpDiagnosticId.RUL_003, "`${b.ruleSet.name}` gives no value `$output`", at)
    }

    // ---- calls ----

    private fun call(e: FunctionCall): RuleExpr? {
        OPERATORS[e.function]?.let { return operator(it, e) }
        val name = e.function.name
        SummaryKind.of(name)?.let { return summary(it, e.args, e) }
        if (names.isRuleSet(name)) {
            return refuse(
                TtrpDiagnosticId.RUL_018,
                "the rule set `$name` is used inside an expression — give it a named value of its own",
                e.location,
            )
        }
        if (name !in FUNCTIONS) {
            return refuse(TtrpDiagnosticId.RUL_007, "no function and no rule set is named `$name`", e.location)
        }
        val args = e.args.map { type(it) }
        if (args.any { it == null }) return null
        return function(name, args.filterNotNull(), e)
    }

    private fun operator(
        op: String,
        e: FunctionCall,
    ): RuleExpr? {
        val args =
            e.args
                .map { type(it) }
                .takeIf { a -> a.none { it == null } }
                ?.filterNotNull() ?: return null
        when (op) {
            "and", "or", "not" -> {
                if (args.withIndex().any { (i, a) -> bool(a, e.args[i]) == null }) return null
                return RuleExpr.Op(op, args, RuleType.BOOL)
            }
            "=", "<>", "<", "<=", ">", ">=" -> {
                if (args.any { it is RuleExpr.Const && it.text == null }) {
                    return wrong("nothing compares with `null` — write `is null` or `is not null`", e.location)
                }
                val equality = op == "=" || op == "<>"
                val (a, b) = comparison(args[0], args[1], ordered = !equality, e.location) ?: return null
                if (equality && !names.mayBeEqual(a, b, members?.name, e)) return null
                return RuleExpr.Op(op, listOf(a, b), RuleType.BOOL)
            }
        }
        args.firstOrNull { it.type?.isNumeric == false }?.let {
            return wrong(
                "`$op` computes with numbers, and `${ExprText.render(e)}` has ${it.type?.article()}",
                e.location,
            )
        }
        if (op == "neg") {
            (args[0] as? RuleExpr.Const)?.text?.let {
                return RuleExpr.Const(BigDecimal(it).negate().toPlainString(), args[0].type)
            }
            return RuleExpr.Op(op, args, args[0].type ?: RuleType.INT)
        }
        val a = args[0].type ?: RuleType.INT
        val b = args[1].type ?: RuleType.INT
        val digits = listOf(a, b).map { it.column.scale ?: 0 }
        val type =
            when {
                a == RuleType.FLOAT || b == RuleType.FLOAT -> RuleType.FLOAT
                op == "/" -> RuleType.decimal(RuleType.QUOTIENT_SCALE)
                a == RuleType.INT && b == RuleType.INT -> RuleType.INT
                op == "*" -> RuleType.decimal(minOf(Digits.together(digits) ?: 0, RuleType.MAX_SCALE))
                else -> RuleType.decimal(Digits.most(digits) ?: 0)
            }
        return RuleExpr.Op(op, args, type)
    }

    /** Both sides ready to compare: a date written as text becomes one, and the kinds agree. */
    fun comparison(
        a: RuleExpr,
        b: RuleExpr,
        ordered: Boolean,
        at: SourceLocation,
    ): Pair<RuleExpr, RuleExpr>? {
        val x = b.type?.let { asType(a, it, at) ?: return null } ?: a
        val y = x.type?.let { asType(b, it, at) ?: return null } ?: b
        if (!RuleType.comparable(x.type, y.type)) {
            wrong(
                "${x.type?.article()} does not compare with ${y.type?.article()}".replaceFirstChar { it.uppercase() },
                at,
            )
            return null
        }
        val type = x.type ?: y.type
        if (ordered && type != null && !type.isNumeric && !type.isTemporal) {
            wrong("$type has no order here — only numbers and dates do", at)
            return null
        }
        if (!ordered) {
            listOf(x, y).firstNotNullOfOrNull(::padded)?.let {
                refuse(TtrpDiagnosticId.EXP_007, PaddedText.said(it), at)
                return null
            }
        }
        return x to y
    }

    /** The text with blanks at its end that [x] is, also under a name of its own; null for anything else. */
    fun padded(x: RuleExpr): String? =
        when (x) {
            is RuleExpr.Const -> x.text?.takeIf { x.type == RuleType.TEXT && PaddedText.isPadded(it) }
            is RuleExpr.Binding -> (names.binding(x.name) as? CheckedBinding.Value)?.let { padded(it.expr) }
            else -> null
        }

    /** A text constant where a date is expected, read as that date; anything else as it is. */
    fun asType(
        x: RuleExpr,
        to: RuleType,
        at: SourceLocation,
    ): RuleExpr? {
        if (!to.isTemporal || x !is RuleExpr.Const || x.text == null || x.type != RuleType.TEXT) return x
        return try {
            if ('T' in x.text || ' ' in x.text.trim()) {
                val moment = LocalDateTime.parse(x.text.trim().replace(' ', 'T'))
                RuleExpr.Const(moment.format(MOMENT), RuleType.TIMESTAMP)
            } else {
                RuleExpr.Const(LocalDate.parse(x.text.trim()).toString(), RuleType.DATE)
            }
        } catch (_: DateTimeParseException) {
            wrong("`${x.text}` is not a date — write `2026-01-31` or `2026-01-31T08:00:00`", at)
        }
    }

    /** The number a constant stands for, also behind a minus; null for anything computed. */
    private fun constant(x: RuleExpr): BigDecimal? =
        when {
            x is RuleExpr.Const -> x.text?.let { BigDecimal(it) }
            x is RuleExpr.Op && x.op == "neg" -> constant(x.args.single())?.negate()
            else -> null
        }

    private fun function(
        name: String,
        args: List<RuleExpr>,
        e: FunctionCall,
    ): RuleExpr? {
        fun takes(what: String) = wrong("`$name` takes $what", e.location)

        fun text(x: RuleExpr) = x.type == null || x.type?.column?.kind == RuleType.TEXT.column.kind

        fun number(x: RuleExpr) = x.type == null || x.type!!.isNumeric
        val first = args.firstOrNull() ?: return takes("at least one value")
        return when (name) {
            "coalesce" -> {
                var type: RuleType? = null
                for (a in args) {
                    if (!RuleType.comparable(type, a.type)) return takes("values of one kind")
                    type = RuleType.common(type, a.type)
                }
                RuleExpr.Call(name, args, type)
            }
            "concat" -> if (args.all(::text)) RuleExpr.Call(name, args, RuleType.TEXT) else takes("texts")
            "upper", "lower" ->
                if (args.size == 1 && text(first)) RuleExpr.Call(name, args, RuleType.TEXT) else takes("one text")
            "length" ->
                if (args.size == 1 &&
                    text(first)
                ) {
                    RuleExpr.Call(name, args, RuleType.INT)
                } else {
                    takes("one text")
                }
            "substring" ->
                when {
                    args.size !in 2..3 || !text(first) || args.drop(1).any { it.type != RuleType.INT } ->
                        takes("a text, a start and, if you like, a length")
                    (constant(args[1]) ?: BigDecimal.ONE) < BigDecimal.ONE -> takes("a start of 1 or more")
                    args.size == 3 && (constant(args[2]) ?: BigDecimal.ZERO).signum() < 0 ->
                        takes("a length of 0 or more")
                    else -> RuleExpr.Call(name, args, RuleType.TEXT)
                }
            "abs" ->
                if (args.size == 1 && number(first)) {
                    RuleExpr.Call(name, args, first.type ?: RuleType.INT)
                } else {
                    takes("one number")
                }
            "ceil" ->
                if (args.size == 1 &&
                    number(first)
                ) {
                    RuleExpr.Call(name, args, RuleType.INT)
                } else {
                    takes("one number")
                }
            else -> { // round
                val places = if (args.size == 1) 0 else (args[1] as? RuleExpr.Const)?.text?.toIntOrNull()
                if (args.size > 2 || !number(first) || places == null || places !in 0..RuleType.MAX_SCALE) {
                    takes("a number and, if you like, how many places, `0` to `${RuleType.MAX_SCALE}`")
                } else {
                    RuleExpr.Call(name, listOf(first), RuleType.decimal(places))
                }
            }
        }
    }

    private fun case(e: CaseWhen): RuleExpr? {
        val branches = e.branches.map { (w, t) -> type(w)?.let { bool(it, w) } to type(t) }
        val otherwise = e.elseExpr?.let { type(it) ?: return null }
        if (branches.any { it.first == null || it.second == null }) return null
        val results = branches.map { it.second!! } + listOfNotNull(otherwise)
        var type: RuleType? = null
        for (r in results) {
            if (!RuleType.comparable(type, r.type)) {
                return wrong("one branch gives ${type?.article()} and another ${r.type?.article()}", e.location)
            }
            type = RuleType.common(type, r.type)
        }
        return RuleExpr.Case(branches.map { it.first!! to it.second!! }, otherwise, type)
    }

    // ---- summaries ----

    private fun summary(
        kind: SummaryKind,
        args: List<Expression>,
        e: Expression,
    ): RuleExpr? {
        val written = ExprText.render(e)

        fun misused(why: String) = refuse(TtrpDiagnosticId.RUL_011, "`$written` — $why", e.location)
        if (members != null) return misused("a summary inside the condition of another; give it a named value first")
        if (!summaries) return misused("a set is summarised in a named value: `<name> := $written`")
        val ref = args.firstOrNull() as? ColumnRef
        // Of a step's set, `the(<set>.<column>)` is what `<set>.<column>` is.
        if (kind == SummaryKind.THE && args.size == 1 && ref?.port != null) {
            names.reference(ref.port.split('.') + ref.column, ref.location)?.let {
                names.summarised(ref.port, ref.location)
                return it
            }
            if (names.isBroken(ref.port)) return null
        }
        val wantsColumn = kind in COLUMN_KINDS
        val set = names.input((if (wantsColumn) ref?.port else ref?.column) ?: "")
        if (ref != null && names.isBroken(if (wantsColumn) ref.port ?: "" else ref.column)) return null
        val shape =
            when {
                wantsColumn -> "`${kind.spelling}(<set>.<column>)`"
                kind == SummaryKind.COUNT -> "`count(<set>)`"
                kind == SummaryKind.EXISTS -> "`exists(<set>)` or `exists(<set>, <condition>)`"
                else -> "`every(<set>, <condition>)`"
            }
        val sizes =
            when (kind) {
                SummaryKind.EXISTS -> 1..2
                SummaryKind.EVERY -> 2..2
                else -> 1..1
            }
        if (ref == null || set == null || !set.isSet || (!wantsColumn && ref.port != null) || args.size !in sizes) {
            return misused("it is written $shape")
        }
        if (wantsColumn) {
            val type = set.columns.orEmpty()[ref.column] ?: return unknownColumn(set, ref.column, e.location)
            val ordered = type.isNumeric || (type.isTemporal && kind != SummaryKind.SUM)
            if (kind != SummaryKind.THE &&
                !ordered
            ) {
                return wrong("`$written` — the column is ${type.article()}", e.location)
            }
            val result =
                if (kind == SummaryKind.SUM &&
                    type.column.scale != null
                ) {
                    RuleType.decimal(type.column.scale)
                } else {
                    type
                }
            return RuleExpr.Summary(kind, set.name, ref.column, null, result)
        }
        val condition =
            args.getOrNull(1)?.let { c ->
                members = set
                try {
                    type(c)?.let { bool(it, c) } ?: return null
                } finally {
                    members = null
                }
            }
        val type = if (kind == SummaryKind.COUNT) RuleType.INT else RuleType.BOOL
        return RuleExpr.Summary(kind, set.name, null, condition, type)
    }

    companion object {
        private const val MAX_INT_DIGITS = 18
        private val MOMENT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val COLUMN_KINDS = setOf(SummaryKind.SUM, SummaryKind.MIN, SummaryKind.MAX, SummaryKind.THE)
        val FUNCTIONS = setOf("coalesce", "concat", "upper", "lower", "length", "substring", "abs", "ceil", "round")
        private val OPERATORS =
            mapOf(
                CatalogId.AND to "and",
                CatalogId.OR to "or",
                CatalogId.NOT to "not",
                CatalogId.EQ to "=",
                CatalogId.NEQ to "<>",
                CatalogId.LT to "<",
                CatalogId.LTE to "<=",
                CatalogId.GT to ">",
                CatalogId.GTE to ">=",
                CatalogId.ADD to "+",
                CatalogId.SUB to "-",
                CatalogId.MUL to "*",
                CatalogId.DIV to "/",
                CatalogId.NEG to "neg",
            )
    }
}
