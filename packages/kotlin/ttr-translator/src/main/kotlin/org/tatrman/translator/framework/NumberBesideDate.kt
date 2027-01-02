// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.sql.SqlDynamicParam
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.`fun`.SqlCase
import org.apache.calcite.sql.parser.SqlParserPos
import org.apache.calcite.sql.parser.SqlParserUtil
import org.apache.calcite.sql.type.SqlTypeFactoryImpl
import org.apache.calcite.sql.type.SqlTypeName
import org.apache.calcite.sql.type.SqlTypeUtil
import org.apache.calcite.sql.util.SqlBasicVisitor
import org.apache.calcite.sql.util.SqlShuttle
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.sql.validate.SqlValidatorScope
import org.tatrman.translator.params.PreparedSql
import org.tatrman.translator.params.SurfaceTypeMapping

/**
 * Refuses a number beside a date in `CASE`, and so in `COALESCE`, which is one by then.
 *
 * Calcite takes the date for the type of both, as if the number were an interval, and then a whole number for the days
 * since 1970: `COALESCE(sold, 0)` was 1970-01-01 for an empty date. PostgreSQL refuses each of these, and so does
 * Calcite in a comparison.
 */
internal object NumberBesideDate {
    /** Looks at the values of [case] once their types are found. */
    fun refuse(
        case: SqlCase,
        validator: SqlValidator,
        scope: SqlValidatorScope,
    ) {
        val values = (case.thenOperands + case.elseOperand).filterNotNull()
        refuse(case, values.map { typeOf(it, validator, scope) })
    }

    /** [types] are those of the values of [case], as far as they are known. */
    fun refuse(
        case: SqlCase,
        types: List<RelDataType>,
    ) {
        val date = types.firstOrNull { SqlTypeUtil.isDatetime(it) } ?: return
        val number = types.firstOrNull { SqlTypeUtil.isNumeric(it) } ?: return
        throw NumberBesideDateException(case, SqlTypeUtil.isIntType(number), date.sqlTypeName in TIMES)
    }

    /** A parameter has its declared type, and an inner query a row for its type, here with one column in it. */
    private fun typeOf(
        value: SqlNode,
        validator: SqlValidator,
        scope: SqlValidatorScope,
    ): RelDataType {
        if (value is Declared) return value.type
        val type = validator.deriveType(scope, value)
        return if (type.isStruct && type.fieldCount == 1) type.fieldList.single().type else type
    }

    /** A `?` of the first try that is declared a number or a date: Calcite gives it the type of the other values. */
    private class Declared(
        val type: RelDataType,
        index: Int,
        position: SqlParserPos,
    ) : SqlDynamicParam(index, position) {
        override fun clone(pos: SqlParserPos): SqlNode = Declared(type, index, pos)
    }

    /** Marks the parameters of [statement] that are declared a number or a date. */
    class Marker(
        private val statement: PreparedSql,
    ) : SqlShuttle() {
        override fun visit(param: SqlDynamicParam): SqlNode {
            val declared = statement.values[statement.parameterOrder.getOrNull(param.index)]?.type
            val type = declared?.let(SurfaceTypeMapping::sqlTypeNameOrNull)?.let(TYPES::createSqlType) ?: return param
            val isMeant = SqlTypeUtil.isNumeric(type) || SqlTypeUtil.isDatetime(type)
            return if (isMeant) Declared(type, param.index, param.parserPosition) else param
        }
    }

    private val TYPES = SqlTypeFactoryImpl(TsqlTypeSystem)
    private val TIMES = setOf(SqlTypeName.TIME, SqlTypeName.TIME_WITH_LOCAL_TIME_ZONE, SqlTypeName.TIME_TZ)
}

/** A `CASE` or a `COALESCE` with a number beside a date. Who reads this may not know the statement. */
internal class NumberBesideDateException(
    private val case: SqlCase,
    private val isWhole: Boolean,
    private val isTime: Boolean,
) : IllegalArgumentException("A number stands beside a date or a time.") {
    /** What to tell the author of [sqlText], whose `?` are [parameters]; [inCasts] where each has the bridge's cast. */
    fun messageFor(
        sqlText: String,
        parameters: List<String>,
        inCasts: Boolean,
    ): String {
        val piece = pieceOf(sqlText, parameters, inCasts)
        val form = piece.takeWhile { it.isLetter() }.uppercase()
        val (date, example) = if (isTime) "time" to "TIME '08:00:00'" else "date" to "DATE '2026-01-01'"
        val number = if (isWhole) "A whole number" else "A number"
        return "$number stands beside a $date in $form: `$piece`. A number is not a $date. " +
            "Write a $date there, as in `$example`, or leave it out, and an empty $date stays empty."
    }

    private fun pieceOf(
        sqlText: String,
        parameters: List<String>,
        inCasts: Boolean,
    ): String {
        val at = case.parserPosition
        val start = SqlParserUtil.lineColToIndex(sqlText, at.lineNum, at.columnNum)
        val end = SqlParserUtil.lineColToIndex(sqlText, at.endLineNum, at.endColumnNum)
        val piece = StringBuilder(sqlText.substring(start, end + 1))
        // From the last one, so that the places before it stay.
        for ((place, name) in namesIn(sqlText, parameters).entries.sortedByDescending { it.key }) {
            val mark = place - start
            val cast = if (inCasts) BRIDGE_CAST.matchAt(piece, mark - CAST.length) else null
            val written = cast?.range ?: mark..mark
            piece.replace(written.first, written.last + 1, "{$name}")
        }
        val line = piece.replace(Regex("\\s+"), " ")
        return if (line.length > LONGEST) line.take(LONGEST) + " …" else line
    }

    /** Where each `?` of the piece stands in the text, and the name of its parameter. */
    private fun namesIn(
        sqlText: String,
        parameters: List<String>,
    ): Map<Int, String> {
        val found = mutableMapOf<Int, String>()
        case.accept(
            object : SqlBasicVisitor<Unit>() {
                override fun visit(param: SqlDynamicParam) {
                    val name = parameters.getOrNull(param.index) ?: return
                    val at = param.parserPosition
                    found[SqlParserUtil.lineColToIndex(sqlText, at.lineNum, at.columnNum)] = name
                }
            },
        )
        return found
    }

    private companion object {
        const val LONGEST = 200
        const val CAST = "CAST("

        /** As the typed retry writes a parameter. */
        val BRIDGE_CAST = Regex("""CAST\(\? AS \w+(\(\d+, ?\d+\))?\)""")
    }
}
