// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.TtrpType

/** The values of a `case` and a `coalesce` get one type where some are a cast to a date and some are columns. */
class StepDatesTest :
    FunSpec({
        val at = SourceLocation.UNKNOWN
        val types =
            mapOf(
                "d" to "date",
                "e" to "date",
                "ts" to "timestamp",
                "when" to "datetime",
                "zone" to "timestamptz",
                "s" to "string",
            )
        val none = Literal(LiteralValue.Null, at)
        val day = Cast(Literal(LiteralValue.Str("2026-01-01"), at), TtrpType.Date, at)

        fun c(name: String) = ColumnRef(null, name, at)

        fun coalesce(vararg values: Expression) = FunctionCall(CatalogId("fn.coalesce"), values.toList(), at)

        fun case(
            value: Expression,
            other: Expression?,
        ) = CaseWhen(listOf(coalesce(c("ok")) to value), other, at)

        fun max(value: Expression) = AggregateCall(CatalogId("agg.max"), listOf(value), false, at)

        fun written(e: Expression) = ExprText.render(StepDates.written(e) { types[it.column] })

        val cast = "cast(\"2026-01-01\" as date)"

        test("where all values are dates, a column is cast to a date") {
            written(coalesce(c("d"), day)) shouldBe "coalesce(cast(d as date), $cast)"
            written(coalesce(day, c("d"), none, c("e"))) shouldBe
                "coalesce($cast, cast(d as date), null, cast(e as date))"
            written(case(c("d"), day)) shouldBe "case when coalesce(ok) then cast(d as date) else $cast end"
            written(coalesce(max(c("d")), day)) shouldBe "coalesce(cast(max(d) as date), $cast)"
        }

        test("beside a timestamp the cast to a date becomes one, and the column stays as it is") {
            written(coalesce(c("ts"), day)) shouldBe "coalesce(ts, cast($cast as timestamp))"
            written(coalesce(c("when"), c("d"), day)) shouldBe "coalesce(when, d, cast($cast as timestamp))"
            written(case(day, c("ts"))) shouldBe "case when coalesce(ok) then cast($cast as timestamp) else ts end"
        }

        test("one inside the other") {
            written(coalesce(coalesce(c("d"), day), c("e"))) shouldBe
                "coalesce(coalesce(cast(d as date), $cast), cast(e as date))"
        }

        test("what has one type, or one that nobody says, stays") {
            for (e in listOf(
                coalesce(c("d"), c("ts")),
                coalesce(c("d"), none),
                coalesce(day, day),
                coalesce(day, none),
                coalesce(c("unknown"), day),
                coalesce(c("s"), day),
                coalesce(c("zone"), day),
                case(c("d"), null),
                case(day, null),
            )) {
                withClue(ExprText.render(e)) { StepDates.written(e) { types[it.column] } shouldBe e }
            }
        }

        test("the type of the whole is the timestamp where there is one beside dates") {
            StepDates.typeOf(listOf("date", "datetime")) shouldBe "datetime"
            StepDates.typeOf(listOf("date", "date")) shouldBe "date"
            StepDates.typeOf(listOf("timestamp", "date")) shouldBe "timestamp"
            StepDates.typeOf(listOf("int", "timestamp")) shouldBe "int"
            StepDates.typeOf(emptyList()) shouldBe null
        }
    })
