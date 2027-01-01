// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.dialects

import org.apache.calcite.rel.type.DelegatingTypeSystem
import org.apache.calcite.rel.type.RelDataTypeSystem
import org.apache.calcite.sql.SqlDialect
import org.apache.calcite.sql.type.SqlTypeName
import org.tatrman.translator.framework.TsqlTypeSystem.MAX_DECIMAL_DIGITS

/**
 * A dialect's own type system, but for the digits of a decimal. Calcite's dialects cut a type to 19 digits when they
 * write it, so `CAST(x AS DECIMAL(38, 2))` reached the database as `DECIMAL(19, 2)`, and a large number ended with an
 * overflow.
 */
private class WideDecimals(
    own: RelDataTypeSystem,
) : DelegatingTypeSystem(own) {
    override fun getMaxPrecision(typeName: SqlTypeName): Int =
        if (typeName == SqlTypeName.DECIMAL) MAX_DECIMAL_DIGITS else super.getMaxPrecision(typeName)

    override fun getMaxScale(typeName: SqlTypeName): Int =
        if (typeName == SqlTypeName.DECIMAL) MAX_DECIMAL_DIGITS else super.getMaxScale(typeName)
}

/** This context for a dialect that writes a decimal with all its digits. */
internal fun SqlDialect.Context.withWideDecimals(): SqlDialect.Context =
    withDataTypeSystem(WideDecimals(dataTypeSystem()))
