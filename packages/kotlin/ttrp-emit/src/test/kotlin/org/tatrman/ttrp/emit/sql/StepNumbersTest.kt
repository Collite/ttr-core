// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType

/** A parameter has the type that the program declares; the other types are in `QuotientTypesTest` of `ttrp-cli`. */
class StepNumbersTest :
    FunSpec({
        val at = SourceLocation.UNKNOWN
        val quantity = ColumnRef(null, "quantity", at)

        fun divided(type: String): FunctionCall {
            val quotient = FunctionCall(CatalogId.DIV, listOf(quantity, ParamRef("divisor", at)), at)
            return StepNumbers(mapOf("divisor" to type)).written(quotient) { "int" } as FunctionCall
        }

        test("a whole number is divided by a whole parameter as a float") {
            divided("int").args.first() shouldBe Cast(quantity, TtrpType.Double, at)
        }

        test("a parameter with a point leaves the division as it is") {
            divided("decimal").args.first() shouldBe quantity
            divided("float").args.first() shouldBe quantity
        }
    })
