// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.ttrp.emit.core.PythonText
import org.tatrman.ttrp.resolve.ColumnType

/**
 * How a script reads a CSV, in Polars and on PostgreSQL: both have the line of [read], so a file means the same on each.
 * Only a field with nothing in it is empty. Every word stays what it is, and ends the run in a column that is no text.
 * A reader of another library has words of its own that it takes for an empty value, and other spellings of a date.
 */
object PolarsCsv {
    /** The helper that reads a file with a decimal in it. */
    const val CHECKED = "_csv"

    /**
     * Polars rounds a number that has more digits after the point than its column, and says nothing. A decimal keeps its
     * digits or the run ends, so the decimals are read once more as texts. Zeros at the end do not count, and the
     * pattern finds all others; what it finds by an `e` alone is compared as a number. The message tells no value.
     */
    val DIGITS: List<String> =
        """
        def $CHECKED(path, schema):
            import decimal
            table = pl.read_csv(path, schema=schema)
            names = [name for name, kind in schema.items() if kind == pl.Decimal]
            texts = pl.read_csv(path, schema={name: pl.String for name in schema}, columns=names)
            for name in names:
                digits = schema[name].scale
                for row in texts[name].str.contains(r"\.\d{%d}\d*[1-9]|[eE]" % digits).arg_true():
                    if decimal.Decimal(texts[name][row].strip()) != table[name][row]:
                        raise ValueError(f"{path}: the column {name} has a number with more than {digits} digits after "
                                         f"the point, in row {row + 1} below the header. Give its type the digits that "
                                         "the file has, or declare the column as a float")
            return table
        """.trimIndent().lines()

    /** Whether the line of [read] for these fields calls [CHECKED]. */
    fun checks(schema: List<Pair<String, String>>): Boolean =
        schema.any { ColumnType.parse(it.second)?.kind == ColumnType.Kind.DECIMAL }

    /** The expression that reads the file [path] with the fields of [schema], name and type as the world spells them. */
    fun read(
        path: String,
        schema: List<Pair<String, String>>,
    ): String {
        val fields = schema.joinToString(", ") { (name, type) -> "${PythonText.line(name)}: ${typeOf(type)}" }
        return if (checks(schema)) {
            "$CHECKED(${PythonText.line(path)}, {$fields})"
        } else {
            "pl.read_csv(${PythonText.line(path)}, schema={$fields})"
        }
    }

    /**
     * The Polars type of a field. A decimal carries its declared precision and scale
     * (`{ type: decimal, length: 19, precision: 2 }` → `pl.Decimal(19, 2)`), else the toolchain default
     * ([ColumnType.DEFAULT_DECIMAL_PRECISION], [ColumnType.DEFAULT_DECIMAL_SCALE]): Polars rejects a bare `pl.Decimal`.
     */
    fun typeOf(spelling: String): String {
        ColumnType.parse(spelling)?.takeIf { it.kind == ColumnType.Kind.DECIMAL }?.let {
            return "pl.Decimal(${it.precision}, ${it.scale})"
        }
        return when (spelling.substringBefore('(').trim().lowercase()) {
            "int", "integer", "bigint", "smallint", "tinyint", "long" -> "pl.Int64"
            "float", "double", "real" -> "pl.Float64"
            "bool", "boolean" -> "pl.Boolean"
            "date" -> "pl.Date"
            "timestamp", "datetime" -> "pl.Datetime(\"us\", \"UTC\")"
            else -> "pl.String"
        }
    }
}
