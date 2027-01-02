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

    /** The type of [expression], or null where it is not known. Refuses what stands in it, unless [isOnlyTyped]. */
    fun typeOf(
        expression: Expression,
        isOnlyTyped: Boolean,
        columnType: (ColumnRef) -> TtrpType?,
    ): TtrpType? {
        val reading = Reading(columnType, ::written)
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
                is Cast -> {
                    typeOf(e.expr)
                    ColumnType.plain(e.target)
                }
                is IsNull -> {
                    typeOf(e.expr)
                    TtrpType.Bool
                }
                is InList -> {
                    together(e, listOf(e.expr) + e.items)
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
                    together(e, e.args)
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

        /** Refuses a number beside a date among [values], and gives the type that all of them have. */
        private fun together(
            whole: Expression,
            values: List<Expression>,
        ): TtrpType? {
            val before = refused.size
            val readBefore = read.size
            val types = values.filterNot { it is Literal && it.value is LiteralValue.Null }.map(::typeOf)
            // One message is enough for what stands inside of another.
            if (refused.size > before) return null
            val date = types.firstOrNull { it != null && isDate(it) }
            val number = types.firstOrNull { it?.kind == TtrpType.Kind.NUMERIC }
            if (date != null && number != null) {
                refused += refusal(whole, read.drop(readBefore), date, number)
                return null
            }
            val first = types.firstOrNull() ?: return null
            return first.takeIf { types.all { it?.kind == first.kind } }
        }

        private fun refusal(
            whole: Expression,
            read: List<ColumnRef>,
            date: TtrpType,
            number: TtrpType,
        ): TtrpDiagnostic {
            val word = if (isTime(date)) "time" else "date"
            val what = if (number == TtrpType.Integer) "a whole number" else "a number"
            val text = written(whole, read)
            val piece = if (text.length > LONGEST) text.take(LONGEST) + " …" else text
            return TtrpDiagnostic(
                TtrpDiagnosticId.TYP_003,
                Severity.ERROR,
                "$what stands beside a $word in `$piece`, and a number is not a $word",
                whole.location,
            )
        }
    }

    private companion object {
        const val LONGEST = 120
        val BLANKS = Regex("\\s+")
        val COMPARISONS =
            setOf(CatalogId.EQ, CatalogId.NEQ, CatalogId.LT, CatalogId.LTE, CatalogId.GT, CatalogId.GTE)
        val ARITHMETIC = setOf(CatalogId.ADD, CatalogId.SUB, CatalogId.MUL, CatalogId.DIV, CatalogId.NEG)
        val OF_NUMBERS = setOf("sum", "avg")

        fun isTime(type: TtrpType): Boolean =
            type is TtrpType.Named && ColumnType.parse(type.name)?.kind == ColumnType.Kind.TIME

        fun isDate(type: TtrpType): Boolean = type.kind == TtrpType.Kind.TEMPORAL || isTime(type)
    }
}
