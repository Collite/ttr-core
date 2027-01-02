// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.DateText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.MdPath
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.model.MdStageRef
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.resolve.ColumnType
import java.util.Locale

/**
 * Renders the TTR-P [Expression] IR to a Polars-expression Python string (`pl.col(...)`,
 * operators, `.is_null()`, `pl.when(...)`, …). Polars comparison/boolean ops propagate nulls
 * SQL-style natively, so the 3VL rules need no wrapping here (documented in [needsThreeValued]);
 * decimal/datetime enforcement is a Load/Store-boundary concern handled by
 * [PreludeGenerator]/[TransferScriptEmitter], not per-expression.
 *
 * [mdStaging] (S4-B4) carries where a Polars-placed MD read's value was staged — the
 * [org.tatrman.ttrp.graph.movement.MdReadHoist] stratum moved each MD read into its own db island and
 * staged the 1-row result into a container IN port. An `mdPath` whose location is in the map renders
 * as `pl.lit(<port>.item(0, "<column>"), dtype=<port>.schema["<column>"])` (a scalar read of the staged frame, with
 * the type that it has there); one that is not (the S4-A binding context was never wired for this placement) still
 * raises `UNSUPPORTED_NODE`.
 */
class PolarsExprRenderer(
    private val mdStaging: Map<SourceLocation, MdStageRef> = emptyMap(),
    private val column: (ColumnRef) -> String = { it.column },
    private val bindings: String? = null,
    /** Whether the text is SQL that a database would run as it is: its `CONCAT` leaves an empty value out. */
    private val ofSql: Boolean = false,
    /** The table in the script that the columns are read from; without it nobody asks for their types. */
    private val frame: String? = null,
    /** What the rows of [frame] are grouped by, as its `group_by` has it. */
    private val keys: String = "",
) {
    private val ofRecipe = bindings != null

    /** The same for values over the table [frame] of the script, grouped by [keys]. */
    fun over(
        frame: String,
        keys: String = "",
    ) = PolarsExprRenderer(mdStaging, column, bindings, ofSql, frame, keys)

    /** [e] as a column of its own or as what an aggregate reads: nothing beside it gives a number of the text its size. */
    fun value(e: Expression): String = render(e, whole = !ofRecipe && isNarrow(e))

    /**
     * [e] inside another expression. Polars gives a whole number of the text 32 bits where only such numbers are around,
     * and their sum turns negative without a word. So there it gets 64, as every other whole number has them.
     */
    fun render(e: Expression): String = render(e, whole = !ofRecipe && e !is Literal && isNarrow(e))

    private fun render(
        e: Expression,
        whole: Boolean,
    ): String =
        when (e) {
            is ColumnRef -> "pl.col(${quote(column(e))})"
            is Literal ->
                decimal(e.value)
                    ?: "pl.lit(${literal(e.value)}${if (whole && isWhole(e.value)) ", dtype=pl.Int64" else ""})"
            is IsNull -> "${render(e.expr)}.${if (e.negated) "is_not_null" else "is_null"}()"
            is InList -> if (e.negated) "(~${inList(e)})" else inList(e)
            is Cast -> cast(e)
            is CaseWhen -> caseWhen(e, whole)
            is FunctionCall -> functionCall(e, whole)
            is AggregateCall -> aggregate(e)
            is MdPath ->
                mdStaging[e.location]?.let { ref ->
                    // The read was hoisted to a db island (S4-B4); its 1-row result is the staged
                    // frame `ref.port`. Pull the scalar as a Python value and splice it as a literal of its type.
                    "pl.lit(${ref.port}.item(0, ${quote(ref.column)}), dtype=${ref.port}.schema[${quote(ref.column)}])"
                } ?: throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "MD dot-path reached Polars emit unstaged (no md-source hoist for this placement)",
                    location = e.location,
                )
            is org.tatrman.ttrp.expr.ParamRef ->
                bindings?.let { "pl.lit($it[${quote(e.name)}])" }
                    ?: throw TtrpEmitException(
                        EmitDiagnosticId.UNSUPPORTED_NODE,
                        detail = "a parameter reference has no binding outside a recipe",
                        location = e.location,
                    )
            is org.tatrman.ttrp.expr.DurationExpr ->
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "an unlowered duration reached Polars emit",
                    location = e.location,
                )
            // TTRP 0.5: a cn definition form — refused at check (TTRP-CN-001); a program never emits one.
            is org.tatrman.ttrp.expr.ConceptForm ->
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "a conceptual-model form belongs in a cn `definition:` (TTRP-CN-001)",
                    location = e.location,
                )
        }

    /**
     * Without its negation. A list of values is asked with `is_in`, which takes a `NULL` in it for a value like any
     * other. So a list with something else than values is what SQL calls it, one comparison or the next.
     */
    private fun inList(e: InList): String {
        if (e.items.isEmpty()) {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail =
                    "a condition has an IN (SELECT …) beside something else, after a join or on a table with its " +
                        "full name; in Polars it has to be the whole WHERE of a SELECT from one input or one WITH",
                location = e.location,
                suggestedAlternative =
                    "put the table, the join or the rest of the condition into a WITH, and read that WHERE x " +
                        "${if (e.negated) "NOT IN" else "IN"} (SELECT …); or in the flow form " +
                        "join(right: …, kind: ${if (e.negated) "anti" else "semi"}, on: left.x = right.y)",
            )
        }
        val target = render(e.expr)
        val values = e.items.map { (it as? Literal)?.value?.takeIf { v -> v != LiteralValue.Null } }
        // `is_in` takes no text for a date, and a comparison gets one that is ([beside]).
        val dates = frame != null && e.expr !is Literal && e.items.any(::isDate)
        // `is_in` rounds a number with a point to the digits of a decimal column, `==` compares the two as they are.
        val rounded = values.any { it is LiteralValue.Num && !isWhole(it) }
        if (null !in values && !rounded && !dates) {
            return "$target.is_in([${values.joinToString(", ") { literal(it!!) }}])"
        }
        // One comparison for each text would be too deep for Python where the list is long.
        if (dates && values.all { it is LiteralValue.Str }) {
            val texts = values.joinToString(", ") { literal(it!!) }
            return "${PreludeGenerator.ONE_OF}($frame, $target, [$texts])"
        }
        return e.items.joinToString(" | ", "(", ")") { "($target == ${beside(it, e.expr) ?: render(it)})" }
    }

    /** Aggregate expression body, e.g. `pl.col("amount").sum().alias("total")` (alias added by caller). */
    fun aggregate(e: AggregateCall): String {
        // `COUNT(*)` counts rows, also those that are empty.
        if (e.args.isEmpty() && e.function.name == "count") return "pl.len().cast(pl.Int64)"
        val arg =
            e.args.singleOrNull() ?: throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail = "aggregate '${e.function.name}' takes one value in Polars",
                location = e.location,
            )
        // A constant is one value in Polars, whatever the rows are; a database has it in each row.
        val constant = NodeExpressions.walk(arg).none { it is ColumnRef }
        val values = value(arg).let { if (constant) "pl.repeat($it, pl.len())" else it }
        // Each different value once; an empty one counts in none of them.
        val base = if (e.distinct && e.function.name != "count") "$values.unique()" else values
        return when (e.function.name) {
            "sum" ->
                if (frame != null && canBeDecimal(arg)) {
                    "${PreludeGenerator.SUM}($frame, [$keys], $base)"
                } else {
                    "pl.when($base.count() > 0).then($base.sum()).otherwise(None)"
                }
            "avg" -> "$base.mean()"
            "min" -> "$base.min()"
            "max" -> "$base.max()"
            "count" -> {
                if (e.distinct) "$base.drop_nulls().n_unique().cast(pl.Int64)" else "$base.count().cast(pl.Int64)"
            }
            else ->
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "aggregate '${e.function.name}' has no Polars rendering",
                    location = e.location,
                )
        }
    }

    private fun functionCall(
        e: FunctionCall,
        whole: Boolean,
    ): String {
        val name = e.function.name
        val a =
            e.args.mapIndexed { i, arg ->
                beside(arg, e.args.getOrNull(1 - i).takeIf { name in COMPARISONS })
                    ?: if (whole && isNarrow(arg)) render(arg, whole = true) else render(arg)
            }
        if (name == "div") return "(${a[0]}.cast(pl.Float64) / ${a[1]}.cast(pl.Float64))"
        if (name == "mul" && frame != null && e.args.all(::canBeDecimal)) {
            return "${PreludeGenerator.TIMES}($frame, ${a[0]}, ${a[1]})"
        }
        BINARY[name]?.let { op -> return "(${a[0]} $op ${a[1]})" }
        return when (name) {
            "not" -> "(~${a[0]})"
            "neg" -> "(-${a[0]})"
            "nullif" -> "pl.when(${a[0]} == ${a[1]}).then(None).otherwise(${a[0]})"
            "coalesce" -> "pl.coalesce([${a.joinToString(", ")}])"
            "concat" -> "pl.concat_str([${a.joinToString(", ")}]${if (ofSql) ", ignore_nulls=True" else ""})"
            "ceil" -> "${a[0]}.ceil()"
            "abs" -> "${a[0]}.abs()"
            "lower" -> "${a[0]}.str.to_lowercase()"
            "upper" -> "${a[0]}.str.to_uppercase()"
            // Polars counts without a sign, so 3 less 5 would be 4294967294.
            "length" -> "${a[0]}.str.len_chars()${if (ofRecipe) "" else ".cast(pl.Int64)"}"
            "round" -> {
                val digits = digits(e)
                val rounded = "round($digits, mode=\"half_away_from_zero\")"
                if (bindings == null) return "${a[0]}.$rounded"
                // Among its databases a recipe rounds a float by the decimal that a person reads in it. Then the number
                // has only the digits that it is rounded to, so that a product of several such ones has room.
                val kept = minOf(digits.toInt(), PreludeGenerator.DECIMAL_DIGITS)
                "${a[0]}.map_batches(lambda s: ${PreludeGenerator.AS_DECIMAL}(s, $digits), " +
                    "return_dtype=${PreludeGenerator.DECIMAL}, is_elementwise=True)" +
                    ".$rounded.cast(pl.Decimal(${ColumnType.MAX_DECIMAL_PRECISION}, $kept))"
            }
            else -> noRendering(e)
        }
    }

    /**
     * A text of the program that writes a date, where it is compared with [other]: nobody knows the type of that here,
     * so the script asks for it ([PreludeGenerator.BESIDE]). Null for everything else.
     */
    private fun beside(
        e: Expression,
        other: Expression?,
    ): String? {
        if (frame == null || other == null || other is Literal || !isDate(e)) return null
        return "${PreludeGenerator.BESIDE}($frame, ${render(other)}, ${literal((e as Literal).value)})"
    }

    private fun isDate(e: Expression): Boolean = textOf(e)?.let(DateText::timestamp) != null

    private fun textOf(e: Expression): String? = ((e as? Literal)?.value as? LiteralValue.Str)?.value

    /** The digits of a `round`, a number in the text: Polars takes no column there, and no digits before the point. */
    private fun digits(e: FunctionCall): String {
        val given = e.args.getOrNull(1) ?: return "0"
        return ((given as? Literal)?.value as? LiteralValue.Num)?.raw?.takeIf { it.toUIntOrNull() != null }
            ?: throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail = "round takes its digits in Polars as a number from 0 upwards, written in the text",
                location = e.location,
            )
    }

    /**
     * Whether Polars would keep the number that [e] gives in 32 bits: wherever it looks for the type it finds whole
     * numbers of the text alone. A column beside them does not help where the type does not come from it, as in
     * `NULLIF(2000000000, a.id)`.
     */
    private fun isNarrow(e: Expression): Boolean =
        when (e) {
            is Literal -> isWhole(e.value) || e.value == LiteralValue.Null
            is CaseWhen -> (e.branches.map { it.second } + listOfNotNull(e.elseExpr)).all(::isNarrow)
            is FunctionCall -> givingType(e).let { it.isNotEmpty() && it.all(::isNarrow) }
            else -> false
        }

    /**
     * The arguments that give [e] its type in Polars; none where it has one of its own. Every function that is written
     * in [functionCall] stands here, for a number of the text that is left out turns over without a word.
     */
    private fun givingType(e: FunctionCall): List<Expression> =
        when (e.function.name) {
            "add", "sub", "mul", "coalesce" -> e.args
            "neg", "abs", "ceil", "round", "nullif" -> e.args.take(1)
            "div", "length" -> emptyList()
            "concat", "lower", "upper" -> emptyList()
            "not", "and", "or", "eq", "neq", "lt", "lte", "gt", "gte" -> emptyList()
            else -> noRendering(e)
        }

    private fun noRendering(e: FunctionCall): Nothing =
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail = "function '${e.function.name}' has no Polars rendering",
            location = e.location,
        )

    private fun isWhole(v: LiteralValue): Boolean = v is LiteralValue.Num && v.raw.toLongOrNull() != null

    /** Whether [e] can be a decimal when the script runs. Nobody knows the type of a column or a parameter before. */
    private fun canBeDecimal(e: Expression): Boolean =
        when (e) {
            is ColumnRef, is MdPath, is org.tatrman.ttrp.expr.ParamRef -> true
            is Literal -> decimal(e.value) != null
            is Cast -> ColumnType.plain(e.target) is TtrpType.Decimal
            is CaseWhen -> (e.branches.map { it.second } + listOfNotNull(e.elseExpr)).any(::canBeDecimal)
            is AggregateCall -> e.function.name in setOf("sum", "min", "max") && e.args.any(::canBeDecimal)
            // A recipe makes a decimal of whatever it rounds.
            is FunctionCall -> (ofRecipe && e.function.name == "round") || givingType(e).any(::canBeDecimal)
            else -> false
        }

    private fun caseWhen(
        e: CaseWhen,
        whole: Boolean,
    ): String {
        fun value(it: Expression) = if (whole) render(it, whole = true) else render(it)
        val sb = StringBuilder()
        e.branches.forEachIndexed { i, (cond, value) ->
            sb.append(if (i == 0) "pl.when(" else ".when(")
            sb
                .append(render(cond))
                .append(").then(")
                .append(value(value))
                .append(")")
        }
        sb.append(".otherwise(").append(e.elseExpr?.let(::value) ?: "None").append(")")
        return sb.toString()
    }

    private fun literal(v: LiteralValue): String =
        when (v) {
            is LiteralValue.Str -> quote(v.value)
            is LiteralValue.Bool -> if (v.value) "True" else "False"
            is LiteralValue.Num -> v.raw
            LiteralValue.Null -> "None"
        }

    /**
     * A cast to a number rounds a half, and each type in its own way; in Polars it cuts off or takes the even number.
     * Nobody knows the type here, so the script asks for it when it runs ([PreludeGenerator.TO_NUMBER]). A program
     * rounds as the database that it replaces, and a recipe in the one way that it has everywhere.
     */
    private fun cast(e: Cast): String {
        val type = polarsType(e)
        val target = ColumnType.plain(e.target)
        val digits = if (target is TtrpType.Decimal) target.scale ?: 0 else 0
        if (target.kind == TtrpType.Kind.TEMPORAL) return toDate(e, type, isDay = target == TtrpType.Date)
        if (target !is TtrpType.Decimal && target != TtrpType.Integer) return "${render(e.expr)}.cast($type)"
        val toNumber = if (bindings != null) PreludeGenerator.TO_NUMBER_OF_RECIPE else PreludeGenerator.TO_NUMBER
        return PreludeGenerator.toNumber(render(e.expr), type, digits, toNumber)
    }

    /** Polars casts no text to a date. A text of the program is read here, and a column when the script runs. */
    private fun toDate(
        e: Cast,
        type: String,
        isDay: Boolean,
    ): String {
        if ((e.expr as? Literal)?.value == LiteralValue.Null) return "${render(e.expr)}.cast($type)"
        val text =
            textOf(e.expr)
                ?: return "${render(e.expr)}.map_batches(lambda s: ${PreludeGenerator.TO_DATE}(s, $type), " +
                    "return_dtype=$type, is_elementwise=True)"
        val read =
            (if (isDay) DateText.date(text)?.atStartOfDay() else DateText.timestamp(text))
                ?: throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "${quote(text)} is no ${if (isDay) "date" else "timestamp"} that Polars reads",
                    location = e.location,
                    suggestedAlternative = TtrpDiagnosticId.TYP_004.suggestedAlternative,
                )
        val day = "%04d-%02d-%02d".format(Locale.ROOT, read.year, read.monthValue, read.dayOfMonth)
        if (isDay) return "pl.lit(${quote(day)}).str.to_date(\"%Y-%m-%d\")"
        val micros = "%06d".format(Locale.ROOT, read.nano / 1000)
        val time = "%02d:%02d:%02d.%s".format(Locale.ROOT, read.hour, read.minute, read.second, micros)
        return "pl.lit(${quote("$day $time")})" +
            ".str.to_datetime(\"%Y-%m-%d %H:%M:%S%.f\", time_unit=\"us\", time_zone=\"UTC\")"
    }

    /**
     * A number with a point is a decimal with the digits that it is written with, as a database reads it: as a float
     * 3 * 1.1 would not be 3.3. Beside a float column Polars makes a float of it. Null for every other value, and for a
     * number that has more digits than a decimal has room for; DuckDB reads that one as a float too.
     */
    private fun decimal(value: LiteralValue): String? {
        val number = (value as? LiteralValue.Num)?.raw ?: return null
        val digits = number.substringAfter('.', "").takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        if (number.trimStart('-', '0').count(Char::isDigit) > ColumnType.MAX_DECIMAL_PRECISION) return null
        return "pl.lit(${quote(number)}).cast(pl.Decimal(${ColumnType.MAX_DECIMAL_PRECISION}, ${digits.length}))"
    }

    private fun polarsType(e: Cast): String =
        // `bigint` or `money` is the plain type whose values it has.
        when (val t = ColumnType.plain(e.target)) {
            TtrpType.Integer -> "pl.Int64"
            TtrpType.Float, TtrpType.Double, TtrpType.Number -> "pl.Float64"
            TtrpType.Bool -> "pl.Boolean"
            TtrpType.Str -> "pl.String"
            TtrpType.Date -> "pl.Date"
            TtrpType.Timestamp, TtrpType.Datetime -> "pl.Datetime(\"us\", \"UTC\")"
            is TtrpType.Decimal ->
                if (t.precision != null) {
                    "pl.Decimal(${t.precision}, ${t.scale ?: 0})"
                } else {
                    noCast(e, "a decimal without its digits", "decimal(19, 2)", "pl.Decimal(38, ${t.scale ?: 0})")
                }
            else -> noCast(e, "`${t.canonical}`", "int, float, decimal(19, 2), text, bool or a date", "pl.String")
        }

    private fun noCast(
        e: Cast,
        type: String,
        instead: String,
        ofRecipe: String,
    ): String {
        // A recipe runs in Polars only to be compared with its databases, and there this has always been the type.
        if (bindings != null) return ofRecipe
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail = "a cast to $type has no form in Polars",
            location = e.location,
            suggestedAlternative = "cast to $instead",
        )
    }

    private fun quote(s: String): String = "\"${s.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    /** Operators known to diverge from SQL 3VL and thus needing a prelude helper (near-empty for Polars). */
    fun needsThreeValued(): Set<String> = emptySet()

    companion object {
        private val COMPARISONS = setOf("eq", "neq", "lt", "lte", "gt", "gte")

        private val BINARY =
            mapOf(
                "and" to "&",
                "or" to "|",
                "eq" to "==",
                "neq" to "!=",
                "lt" to "<",
                "lte" to "<=",
                "gt" to ">",
                "gte" to ">=",
                "add" to "+",
                "sub" to "-",
                "mul" to "*",
            )
    }
}
