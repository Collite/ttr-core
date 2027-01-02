// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.codePoints
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.DateText
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.expr.catalog.BuiltinCatalog
import org.tatrman.ttrp.expr.catalog.ReturnTypeRule

/**
 * Refuses a number beside a date or a time in a step: in a comparison, in an `in`, and among the values of a `case` or
 * a `coalesce`. Polars takes the date as its days since 1970 in most of them, without an error, and PostgreSQL ends.
 * The same with a cast of the one to the other.
 *
 * And it refuses a text that is no date where a date is asked for, which ends the run: another column beside a date on
 * Polars and PostgreSQL, and on Polars a text of the program that [DateText] does not read.
 *
 * It types an expression more carefully than [org.tatrman.ttrp.expr.ExpressionTypechecker], which takes the average of
 * a date for a decimal and what it does not know for the number beside it. Here such a type is not known, and nothing
 * is said. A message shows its piece as it is written in [source], the text of [file].
 */
internal class DateBesideNumber(
    private val source: String,
    private val file: String,
) {
    private val byPlace = LinkedHashMap<SourceLocation, TtrpDiagnostic>()

    /** One for each place, also where a step was looked at twice, and for a `between`, which is two comparisons. */
    val found: List<TtrpDiagnostic> get() = byPlace.values.toList()

    /**
     * The type of [expression], or null where it is not known. Refuses what stands in it, unless [isOnlyTyped].
     * [onPolars] says that it becomes a part of a Polars script, and [endsOnText] that its engine ends the run where a
     * column of texts stands beside a date.
     */
    fun typeOf(
        expression: Expression,
        isOnlyTyped: Boolean,
        onPolars: Boolean,
        endsOnText: Boolean,
        columnType: (ColumnRef) -> TtrpType?,
    ): TtrpType? {
        val reading = Reading(onPolars, endsOnText, columnType, ::written)
        val type = reading.typeOf(expression)
        if (!isOnlyTyped) reading.refused.forEach { byPlace.putIfAbsent(it.location, it) }
        return type
    }

    /**
     * [e], which reads the columns [read], as the person wrote it: in a step that is made from an SQL text, `q.d` is
     * `left.d`.
     */
    private fun written(
        e: Expression,
        read: List<ColumnRef>,
    ): String {
        val made = ExprText.render(e)
        val (from, to) = e.location.offsetStart to e.location.offsetEnd
        if (e.location.file != file || from !in 0..to || to > codePoints(source)) return made
        val piece =
            source
                .substring(source.offsetByCodePoints(0, from), source.offsetByCodePoints(0, to))
                .trim()
                .replace(BLANKS, " ")
        // A place that does not show the columns is not the one of this expression.
        return if (read.all { piece.contains(it.column, ignoreCase = true) }) piece else made
    }

    private class Reading(
        private val onPolars: Boolean,
        private val endsOnText: Boolean,
        private val columnType: (ColumnRef) -> TtrpType?,
        private val written: (Expression, List<ColumnRef>) -> String,
    ) {
        val refused = mutableListOf<TtrpDiagnostic>()
        private val read = mutableListOf<ColumnRef>()

        fun typeOf(e: Expression): TtrpType? =
            when (e) {
                is ColumnRef -> {
                    read += e
                    columnType(e)?.let(ColumnType::plain)
                }
                is Literal -> literal(e.value)
                is Cast -> cast(e)
                is IsNull -> {
                    typeOf(e.expr)
                    TtrpType.Bool
                }
                is InList -> {
                    together(e, listOf(e.expr) + e.items, isCompared = true)
                    TtrpType.Bool
                }
                is CaseWhen -> {
                    e.branches.forEach { typeOf(it.first) }
                    together(e, e.branches.map { it.second } + listOfNotNull(e.elseExpr))
                }
                is AggregateCall -> named(e.function, e.args.map(::typeOf))
                is FunctionCall -> call(e)
                else -> null
            }

        private fun literal(value: LiteralValue): TtrpType? =
            when (value) {
                is LiteralValue.Num -> if (value.raw.all { it.isDigit() }) TtrpType.Integer else TtrpType.Number
                is LiteralValue.Str -> TtrpType.Str
                is LiteralValue.Bool -> TtrpType.Bool
                is LiteralValue.Null -> null
            }

        private fun call(e: FunctionCall): TtrpType? =
            when {
                e.function in COMPARISONS -> {
                    together(e, e.args, isCompared = true)
                    TtrpType.Bool
                }
                e.function in ARITHMETIC -> {
                    val types = e.args.map(::typeOf)
                    val isWhole = e.function != CatalogId.DIV && types.all { it == TtrpType.Integer }
                    // A date and a number make a day on one engine and an error on the other.
                    if (types.any { it?.kind != TtrpType.Kind.NUMERIC }) {
                        null
                    } else if (isWhole) {
                        TtrpType.Integer
                    } else {
                        TtrpType.Number
                    }
                }
                e.function.name == "coalesce" -> together(e, e.args)
                else -> named(e.function, e.args.map(::typeOf))
            }

        /** What the catalogue says of [function]; a sum and an average are numbers only of numbers. */
        private fun named(
            function: CatalogId,
            arguments: List<TtrpType?>,
        ): TtrpType? {
            val entries = BuiltinCatalog.resolve(function.name)
            val entry = entries.firstOrNull { it.params.size == arguments.size } ?: return null
            if (function.name in OF_NUMBERS && arguments.any { it?.kind != TtrpType.Kind.NUMERIC }) return null
            return when (val rule = entry.returnType) {
                is ReturnTypeRule.Fixed -> rule.type
                is ReturnTypeRule.SameAsArg -> arguments.getOrNull(rule.index)
                is ReturnTypeRule.Promoted -> null
            }
        }

        private fun cast(e: Cast): TtrpType {
            val from = typeOf(e.expr)
            val to = ColumnType.plain(e.target)
            val text = textOf(e.expr)
            if (text != null) {
                if (isDay(to)) readable(e, text, to)
            } else if (from != null && e.expr !is Literal && setOf(from.kind, to.kind) == DATE_AND_NUMBER) {
                // The cast of a number in the text is refused where every cast is looked at.
                val said = "no cast rule ${from.canonical} → ${e.target.canonical}"
                refused += TtrpDiagnostic(TtrpDiagnosticId.TYP_002, Severity.ERROR, said, e.location)
            }
            return to
        }

        /** Refuses a [text] of the program that a script on Polars does not read as the type [to]. */
        private fun readable(
            whole: Expression,
            text: String,
            to: TtrpType,
        ) {
            val read = if (to == TtrpType.Date) DateText.date(text) else DateText.timestamp(text)
            if (!onPolars || read != null) return
            val why =
                if (DateText.timestamp(text) != null) {
                    "has a time of day, and a date has none"
                } else {
                    "is no date that a step on Polars reads"
                }
            refuseText(whole, "\"$text\" in `${piece(whole)}` $why")
        }

        private fun refuseText(
            whole: Expression,
            message: String,
        ) {
            refused += TtrpDiagnostic(TtrpDiagnosticId.TYP_004, Severity.ERROR, message, whole.location)
        }

        /**
         * Refuses a number beside a date among [values], and gives the type that all of them have, which is a timestamp
         * where one of them is and the others are dates. Where they are
         * compared, [isCompared], a text beside a date has to be one; as a value beside it Polars makes texts of both.
         */
        private fun together(
            whole: Expression,
            values: List<Expression>,
            isCompared: Boolean = false,
        ): TtrpType? {
            val before = refused.size
            val given = values.filterNot { it is Literal && it.value is LiteralValue.Null }
            val types = given.map(::typeOf)
            // One message is enough for what stands inside of another.
            if (refused.size > before) return null
            val date = types.firstOrNull { it != null && isDate(it) }
            val number = types.firstOrNull { it?.kind == TtrpType.Kind.NUMERIC }
            if (date != null && number != null) {
                refused += refusal(whole, date, number)
                return null
            }
            if (isCompared && date != null && isDay(date)) {
                val texts = given.zip(types).filter { (_, type) -> type?.kind == TtrpType.Kind.STRING }
                val written = texts.mapNotNull { (value, _) -> textOf(value) }
                if (written.size < texts.size && endsOnText) {
                    refuseText(whole, "a text stands beside a date in `${piece(whole)}`, and a text is not a date")
                } else {
                    // One message for each place.
                    written.forEach { if (refused.size == before) readable(whole, it, date) }
                }
            }
            val first = types.firstOrNull() ?: return null
            val known = types.takeIf { all -> all.all { it?.kind == first.kind } } ?: return null
            return if (isDay(first)) known.firstOrNull { it != TtrpType.Date } ?: first else first
        }

        private fun refusal(
            whole: Expression,
            date: TtrpType,
            number: TtrpType,
        ): TtrpDiagnostic {
            val word = if (isTime(date)) "time" else "date"
            val what = if (number == TtrpType.Integer) "a whole number" else "a number"
            return TtrpDiagnostic(
                TtrpDiagnosticId.TYP_003,
                Severity.ERROR,
                "$what stands beside a $word in `${piece(whole)}`, and a number is not a $word",
                whole.location,
            )
        }

        private fun piece(whole: Expression): String {
            val at = whole.location
            val text = written(whole, read.filter { it.location.offsetStart in at.offsetStart until at.offsetEnd })
            return if (text.length > LONGEST) text.take(LONGEST) + " …" else text
        }

        private fun textOf(e: Expression): String? = ((e as? Literal)?.value as? LiteralValue.Str)?.value
    }

    private companion object {
        const val LONGEST = 120
        val BLANKS = Regex("\\s+")
        val COMPARISONS =
            setOf(CatalogId.EQ, CatalogId.NEQ, CatalogId.LT, CatalogId.LTE, CatalogId.GT, CatalogId.GTE)
        val ARITHMETIC = setOf(CatalogId.ADD, CatalogId.SUB, CatalogId.MUL, CatalogId.DIV, CatalogId.NEG)
        val OF_NUMBERS = setOf("sum", "avg")
        val DATE_AND_NUMBER = setOf(TtrpType.Kind.TEMPORAL, TtrpType.Kind.NUMERIC)

        fun isTime(type: TtrpType): Boolean =
            type is TtrpType.Named && ColumnType.parse(type.name)?.kind == ColumnType.Kind.TIME

        fun isDate(type: TtrpType): Boolean = isDay(type) || isTime(type)

        /** A date, with or without a time of day. */
        fun isDay(type: TtrpType): Boolean = type.kind == TtrpType.Kind.TEMPORAL
    }
}
