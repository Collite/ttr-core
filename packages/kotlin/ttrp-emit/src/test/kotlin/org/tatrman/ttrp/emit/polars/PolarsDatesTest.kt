// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.sql.EmitFixtures.col
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.TtrpType

/** Polars casts no text to a date and compares none with one, so a script reads the text itself. */
class PolarsDatesTest :
    FunSpec({
        val at = SourceLocation.UNKNOWN
        val inFrame = PolarsExprRenderer(frame = "t")

        fun text(value: String) = Literal(LiteralValue.Str(value), at)

        fun call(
            name: String,
            vararg args: Expression,
        ) = FunctionCall(CatalogId(name), args.toList(), at)

        fun cast(
            e: Expression,
            to: TtrpType,
        ) = inFrame.render(Cast(e, to, at))

        test("a text of the program becomes a date when the script is written") {
            cast(text(" 2026-1-2 "), TtrpType.Date) shouldBe "pl.lit(\"2026-01-02\").str.to_date(\"%Y-%m-%d\")"
            cast(text("2026-01-02T10:30Z"), TtrpType.Timestamp) shouldBe
                "pl.lit(\"2026-01-02 10:30:00.000000\").str.to_datetime(\"%Y-%m-%d %H:%M:%S%.f\", " +
                "time_unit=\"us\", time_zone=\"UTC\")"
        }

        test("a column is read when the script runs, and an empty value is cast as before") {
            cast(col("s"), TtrpType.Date) shouldBe
                "pl.col(\"s\").map_batches(lambda s: _to_date(s, pl.Date), return_dtype=pl.Date, is_elementwise=True)"
            cast(Literal(LiteralValue.Null, at), TtrpType.Date) shouldBe "pl.lit(None).cast(pl.Date)"
        }

        test("a text that is no date ends the build") {
            val refused = shouldThrow<TtrpEmitException> { cast(text("1.2.2026"), TtrpType.Date) }
            refused.detail.orEmpty() shouldContain "\"1.2.2026\" is no date that Polars reads"
        }

        test("a text that writes a date asks for the type of the other side, on either side") {
            val day = text("2026-01-02")
            for (operator in mapOf(
                "eq" to "==",
                "neq" to "!=",
                "lt" to "<",
                "lte" to "<=",
                "gt" to ">",
                "gte" to ">=",
            )) {
                withClue(operator.key) {
                    inFrame.render(call("op.${operator.key}", col("d"), day)) shouldBe
                        "(pl.col(\"d\") ${operator.value} _beside(t, pl.col(\"d\"), \"2026-01-02\"))"
                }
            }
            inFrame.render(call("op.lt", day, col("d"))) shouldBe
                "(_beside(t, pl.col(\"d\"), \"2026-01-02\") < pl.col(\"d\"))"
        }

        test("a list of texts asks once, and one with something else beside each of its values") {
            val day = text("2026-01-02")
            inFrame.render(InList(col("d"), listOf(day, text("abc")), false, at)) shouldBe
                "_one_of(t, pl.col(\"d\"), [\"2026-01-02\", \"abc\"])"
            inFrame.render(InList(col("d"), listOf(day), true, at)) shouldBe
                "(~_one_of(t, pl.col(\"d\"), [\"2026-01-02\"]))"
            inFrame.render(InList(col("d"), listOf(day, col("e")), false, at)) shouldBe
                "((pl.col(\"d\") == _beside(t, pl.col(\"d\"), \"2026-01-02\")) | (pl.col(\"d\") == pl.col(\"e\")))"
            inFrame.render(InList(text("abc"), listOf(day), false, at)) shouldBe
                "pl.lit(\"abc\").is_in([\"2026-01-02\"])"
        }

        test("every other text stays") {
            inFrame.render(call("op.eq", col("s"), text("abc"))) shouldBe "(pl.col(\"s\") == pl.lit(\"abc\"))"
            inFrame.render(call("op.eq", text("2026-01-02"), text("2026-01-02"))) shouldBe
                "(pl.lit(\"2026-01-02\") == pl.lit(\"2026-01-02\"))"
            inFrame.render(InList(col("s"), listOf(text("abc")), false, at)) shouldBe "pl.col(\"s\").is_in([\"abc\"])"
        }

        test("a script gets the helpers that it calls") {
            fun helpers(line: String) =
                PreludeGenerator()
                    .forCalls(
                        listOf(line),
                    ).filter { it.startsWith("def ") }
                    .map { it.substringBefore('(') }
            helpers("a = b.select([${cast(col("s"), TtrpType.Date)}])") shouldBe listOf("def _to_date")
            helpers("a = b.filter(${inFrame.render(call("op.eq", col("d"), text("2026-01-02")))})") shouldBe
                listOf("def _to_date", "def _beside")
            helpers(
                "a = b.filter(${inFrame.render(InList(col("d"), listOf(text("2026-01-02")), false, at))})",
            ) shouldBe listOf("def _to_date", "def _one_of")
            helpers("a = b.select([${cast(text("2026-01-02"), TtrpType.Date)}])") shouldBe emptyList()
        }
    })
