// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import org.apache.calcite.sql.SqlBasicFunction
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes

/**
 * A number that an engine holds as a double, as the decimal that a person reads in it: 1.005, and not the binary
 * number a little below. What is rounded after that goes away from zero at a half, as with every decimal.
 *
 * DuckDB has no decimal quotient and no decimal average, so a plan names the step ([AS_DECIMAL]) and
 * [org.tatrman.translator.dialects.DuckDbSqlDialect] writes it out. Written as casts in the plan it would be lost:
 * Calcite takes a number as text for a lossless cast and leaves it out, and it cuts a decimal to 19 digits.
 */
object RoundingOperators {
    /** The operation of a plan's function call; no text can name it. */
    const val AS_DECIMAL_CODE = "as_decimal"

    /** A double for Calcite, so that it leaves the cast or the `ROUND` around it alone. */
    val AS_DECIMAL: SqlFunction =
        SqlBasicFunction.create("AS_DECIMAL", ReturnTypes.DOUBLE_NULLABLE, OperandTypes.NUMERIC)

    internal const val BEFORE = "CAST(CAST("
    internal const val AFTER = " AS TEXT) AS DECIMAL(38,12))"

    /**
     * The number [sql] through its shortest text: cast directly, PostgreSQL keeps 15 digits and DuckDB all. The step at
     * twelve places is for DuckDB, which rounds a text like `6e-08` up to one unit of the last place whatever its size.
     */
    fun asDecimal(sql: String): String = "$BEFORE$sql$AFTER"
}
