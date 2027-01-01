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
    /** The helper that reads a file with a decimal, a date or a time in it. */
    const val CHECKED = "_csv"

    /**
     * What Polars takes in and says nothing, so these columns are read as texts first. No message tells a value.
     *
     * **A date with a slash or a hyphen that does not begin with its year**, `01/02/2026`, which one reader takes for
     * February and another for January. It ends the run whatever the day is, or a file would run by the days in it.
     * With points the day comes first everywhere. It is looked for before the types are read, for the message's sake.
     *
     * **A number with more digits after the point than its column**, which Polars rounds. Zeros at the end do not count,
     * and the pattern finds all others; what it finds by an `e` alone is compared as a number.
     */
    val HELPER: List<String> =
        """
        def $CHECKED(path, schema):
            import decimal
            names = [name for name, kind in schema.items() if kind in (pl.Decimal, pl.Date, pl.Datetime)]
            texts = pl.read_csv(path, schema={name: pl.String for name in schema}, columns=names)
            for name in [name for name in names if schema[name] != pl.Decimal]:
                found = texts[name].str.contains(r"^\D*\d{1,3}[-/]").arg_true()
                if len(found):
                    raise ValueError(f"{path}: the column {name} has a date that can be read in two ways, in row "
                                     f"{found[0] + 1} below the header. Write the year first, as in 2026-09-18")
            table = pl.read_csv(path, schema=schema)
            for name in [name for name in names if schema[name] == pl.Decimal]:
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
        schema.any { (_, type) -> CHECKED_TYPES.any { typeOf(type).startsWith(it) } }

    private val CHECKED_TYPES = listOf("pl.Decimal", "pl.Date")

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
