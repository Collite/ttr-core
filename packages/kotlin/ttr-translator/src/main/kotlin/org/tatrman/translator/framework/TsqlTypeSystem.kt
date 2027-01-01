// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rel.type.RelDataTypeFactory
import org.apache.calcite.rel.type.RelDataTypeSystem
import org.apache.calcite.rel.type.RelDataTypeSystemImpl
import org.apache.calcite.sql.type.SqlTypeName

/**
 * TF-P3.S1 (G C9; contracts §3.6) — Calcite's default type system with T-SQL's fractional-second
 * ceiling. Calcite caps TIME/TIMESTAMP precision at 3 (`SqlTypeName.MAX_DATETIME_PRECISION`) and
 * clamps silently, so `datetime2` (= `datetime2(7)`) became TIMESTAMP(3) — the same Calcite type as
 * `datetime` — and was re-spelled `DATETIME` on unparse (range 1753+ and 3.33 ms rounding). T-SQL
 * `datetime2` and `time` go to 7.
 *
 * A decimal that somebody writes or declares has up to [MAX_DECIMAL_DIGITS] digits; Calcite clamps at 19, and
 * `DECIMAL(38, 2)` was cut without a word. The types that Calcite derives for `+`, `*`, `/` and `%` stay at 19
 * digits, and so does a `DECIMAL` without digits. Their type is written out where a quotient is multiplied by one,
 * for example, and with 38 digits for the whole part it would leave fewer decimals.
 */
object TsqlTypeSystem : RelDataTypeSystemImpl() {
    /** What PostgreSQL, SQL Server and DuckDB can hold alike; also the most that the results' Arrow decimals have. */
    const val MAX_DECIMAL_DIGITS: Int = 38

    /** T-SQL `datetime2(7)` / `time(7)`. */
    private const val MAX_FRACTIONAL_SECOND_PRECISION = 7

    /** Calcite's own limits, for the types of a computation. */
    private val computed: RelDataTypeSystem = RelDataTypeSystem.DEFAULT

    // D-231: CASE/UNION of differently sized literals is text, not CHAR(max) with padded values.
    override fun shouldConvertRaggedUnionTypesToVarying(): Boolean = true

    override fun getMaxPrecision(typeName: SqlTypeName): Int =
        when (typeName) {
            SqlTypeName.TIME, SqlTypeName.TIMESTAMP -> MAX_FRACTIONAL_SECOND_PRECISION
            SqlTypeName.DECIMAL -> MAX_DECIMAL_DIGITS
            else -> super.getMaxPrecision(typeName)
        }

    override fun getMaxScale(typeName: SqlTypeName): Int =
        if (typeName == SqlTypeName.DECIMAL) MAX_DECIMAL_DIGITS else super.getMaxScale(typeName)

    override fun getDefaultPrecision(typeName: SqlTypeName): Int =
        if (typeName == SqlTypeName.DECIMAL) {
            computed.getDefaultPrecision(typeName)
        } else {
            super.getDefaultPrecision(typeName)
        }

    // Calcite still reads these two for the common type of a CASE or a UNION.
    @Deprecated("Deprecated in Calcite")
    override fun getMaxNumericPrecision(): Int = MAX_DECIMAL_DIGITS

    @Deprecated("Deprecated in Calcite")
    override fun getMaxNumericScale(): Int = MAX_DECIMAL_DIGITS

    override fun deriveDecimalPlusType(
        typeFactory: RelDataTypeFactory,
        type1: RelDataType,
        type2: RelDataType,
    ): RelDataType? = computed.deriveDecimalPlusType(typeFactory, type1, type2)

    override fun deriveDecimalMultiplyType(
        typeFactory: RelDataTypeFactory,
        type1: RelDataType,
        type2: RelDataType,
    ): RelDataType? = computed.deriveDecimalMultiplyType(typeFactory, type1, type2)

    override fun deriveDecimalDivideType(
        typeFactory: RelDataTypeFactory,
        type1: RelDataType,
        type2: RelDataType,
    ): RelDataType? = computed.deriveDecimalDivideType(typeFactory, type1, type2)

    override fun deriveDecimalModType(
        typeFactory: RelDataTypeFactory,
        type1: RelDataType,
        type2: RelDataType,
    ): RelDataType? = computed.deriveDecimalModType(typeFactory, type1, type2)
}
