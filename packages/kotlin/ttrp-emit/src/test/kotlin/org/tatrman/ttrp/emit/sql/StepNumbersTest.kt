// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType

/** A parameter has the type that the program declares; the other types are in `QuotientTypesTest` of `ttrp-cli`. */
class StepNumbersTest :
    FunSpec({
        val at = SourceLocation.UNKNOWN
        val quantity = ColumnRef(null, "quantity", at)

        fun divided(
            type: String,
            divisor: Expression = ParamRef("divisor", at),
        ): FunctionCall {
            val quotient = FunctionCall(CatalogId.DIV, listOf(quantity, divisor), at)
            val types = mapOf("quantity" to "int")
            return StepNumbers(mapOf("divisor" to type)).written(quotient) { types[it.column] } as FunctionCall
        }

        fun sumOf(type: String) =
            StepNumbers(emptyMap()).kindOf(AggregateCall(CatalogId("agg.sum"), listOf(quantity), false, at)) { type }

        test("a whole number is divided by a whole parameter as a float") {
            divided("int").args.first() shouldBe Cast(quantity, TtrpType.Double, at)
            divided("int", ColumnRef(null, "divisor", at)).args.first() shouldBe Cast(quantity, TtrpType.Double, at)
        }

        test("a parameter with a point leaves the division as it is") {
            divided("decimal").args.first() shouldBe quantity
            divided("float").args.first() shouldBe quantity
        }

        test("a sum of whole numbers is as wide as PostgreSQL makes it") {
            for ((type, expected) in mapOf(
                "smallint" to "bigint",
                "int" to "bigint",
                "{ type: int }" to "bigint",
                "bigint" to "decimal",
                "number" to "number",
                "number(19, 4)" to "decimal",
                "{ type: decimal, length: 19, precision: 4 }" to "decimal",
                // More digits than any engine holds, and still a decimal.
                "decimal(50, 2)" to "decimal",
                "double precision" to "float",
            )) {
                withClue(type) { sumOf(type)?.spelling shouldBe expected }
            }
        }
    })
