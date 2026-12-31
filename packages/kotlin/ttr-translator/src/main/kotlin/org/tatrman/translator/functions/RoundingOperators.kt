// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.functions

import org.apache.calcite.sql.SqlBasicFunction
import org.apache.calcite.sql.SqlFunction
import org.apache.calcite.sql.type.OperandTypes
import org.apache.calcite.sql.type.ReturnTypes

/**
 * A number that an engine holds as a double, as the decimal that a person reads in it: its first 15 digits, so
 * 2358.305 and not 2358.3049999999994. What is rounded after that goes away from zero at a half, as with every decimal.
 *
 * DuckDB has no decimal quotient and no decimal average, so a plan names the step ([AS_DECIMAL]) and
 * [org.tatrman.translator.dialects.DuckDbSqlDialect] writes it out. Written as casts in the plan it would be lost:
 * Calcite takes a number as text for a lossless cast and leaves it out, and it cuts a decimal to 19 digits.
 */
object RoundingOperators {
    /** The operation of a plan's function call; no text can name it. */
    const val AS_DECIMAL_CODE = "as_decimal"

    /**
     * The number, and the digits after the point that it is rounded to next. A double for Calcite, so that it leaves
     * the cast or the `ROUND` around it alone.
     */
    val AS_DECIMAL: SqlFunction =
        SqlBasicFunction.create("AS_DECIMAL", ReturnTypes.DOUBLE_NULLABLE, OperandTypes.NUMERIC_INTEGER)

    /**
     * The size from which a double keeps all its digits, where it is rounded to [digits] after the point next. From
     * 10^15 on a number would lose its last whole digits by 15. Where a whole number is made of it, they have to hold a
     * cent as well: 12345678901234.46 would be 12345678901234.5, and that rounds up. That size is 10^13 less one, for
     * a query server reads 10^13 as 1.0E13, which Calcite takes for no exact number.
     */
    fun exactFrom(digits: Int): String = if (digits > 0) "1000000000000000" else "9999999999999"

    internal const val BEFORE = "CAST(list_extract(list_transform(list_value("

    /**
     * DuckDB's plain cast reads every digit of a double, and `printf` the first 15. A number that is no double, as a
     * column can be that the model calls a number only, keeps its digits by its text. The function of a list has the
     * number stand once in the statement, however long it is. Its text has no brackets, for they hold a name in a
     * statement on its way to a query server. At twelve places small doubles end.
     */
    internal fun after(digits: Int) =
        "), lambda v: CASE WHEN typeof(v) <> 'DOUBLE' THEN CAST(v AS TEXT) " +
            "WHEN ABS(CAST(v AS DOUBLE)) < ${exactFrom(digits)} THEN printf('%.15g', CAST(v AS DOUBLE)) " +
            "ELSE printf('%.6f', CAST(v AS DOUBLE)) END), 1) AS DECIMAL(38,12))"

    /** The step for DuckDB around the number [sql], which is rounded to [digits] after the point next. */
    fun asDecimal(
        sql: String,
        digits: Int,
    ): String = "$BEFORE$sql${after(digits)}"
}
