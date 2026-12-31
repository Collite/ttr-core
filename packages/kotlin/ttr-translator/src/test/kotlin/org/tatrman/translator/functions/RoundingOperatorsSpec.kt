// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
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

        "a plan and a rule set write the same step" {
            duckDb(RoundingOperators.AS_DECIMAL.createCall(at, price)) shouldBe
                RoundingOperators.asDecimal("\"price\"")
            RoundingOperators.asDecimal("x") shouldBe "CAST(CAST(x AS TEXT) AS DECIMAL(38,12))"
        }

        "what is computed stays one value inside the step, and the step one value outside" {
            val half =
                SqlStdOperatorTable.DIVIDE.createCall(at, price, SqlLiteral.createExactNumeric("2", at))
            val rounded =
                SqlStdOperatorTable.ROUND.createCall(
                    at,
                    RoundingOperators.AS_DECIMAL.createCall(at, half),
                    SqlLiteral.createExactNumeric("1", at),
                )
            duckDb(rounded) shouldBe "ROUND(CAST(CAST(\"price\" / 2 AS TEXT) AS DECIMAL(38,12)), 1)"
        }

        "no text can name it" {
            val named = CalciteOperatorTables.permissiveUnion.operatorList.map { it.name }
            (RoundingOperators.AS_DECIMAL.name in named) shouldBe false
        }
    })
