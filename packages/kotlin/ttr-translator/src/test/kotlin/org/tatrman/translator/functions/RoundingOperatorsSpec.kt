// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.calcite.sql.SqlIdentifier
import org.apache.calcite.sql.SqlLiteral
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.`fun`.SqlStdOperatorTable
import org.apache.calcite.sql.parser.SqlParserPos
import org.tatrman.translator.dialects.DuckDbSqlDialect

/** The step from a double to a decimal: one text for a rule set and for a plan, and nothing that a person can write. */
class RoundingOperatorsSpec :
    StringSpec({

        val at = SqlParserPos.ZERO
        val price = SqlIdentifier("price", at)

        fun duckDb(node: SqlNode) = node.toSqlString(DuckDbSqlDialect.DEFAULT).sql

        fun number(raw: String) = SqlLiteral.createExactNumeric(raw, at)

        "a plan and a rule set write the same step" {
            for (digits in listOf(0, 2)) {
                duckDb(RoundingOperators.AS_DECIMAL.createCall(at, price, number("$digits"))) shouldBe
                    RoundingOperators.asDecimal("\"price\"", digits)
            }
            RoundingOperators.asDecimal("x", 2) shouldBe
                "CAST(list_extract(list_transform(list_value(x), lambda v: " +
                "CASE WHEN typeof(v) <> 'DOUBLE' THEN CAST(v AS TEXT) " +
                "WHEN ABS(CAST(v AS DOUBLE)) < 1000000000000000 THEN printf('%.15g', CAST(v AS DOUBLE)) " +
                "ELSE printf('%.6f', CAST(v AS DOUBLE)) END), 1) AS DECIMAL(38,12))"
        }

        "a whole number is made of fewer digits, so that a cent has room in them" {
            RoundingOperators.asDecimal("x", 0) shouldContain "< 9999999999999 THEN"
        }

        "what is computed stays one value inside the step, and the step one value outside" {
            val half = SqlStdOperatorTable.DIVIDE.createCall(at, price, number("2"))
            val rounded =
                SqlStdOperatorTable.ROUND.createCall(
                    at,
                    RoundingOperators.AS_DECIMAL.createCall(at, half, number("1")),
                    number("1"),
                )
            duckDb(rounded) shouldBe "ROUND(${RoundingOperators.asDecimal("\"price\" / 2", 1)}, 1)"
        }

        "no text can name it" {
            val named = CalciteOperatorTables.permissiveUnion.operatorList.map { it.name }
            (RoundingOperators.AS_DECIMAL.name in named) shouldBe false
        }
    })
