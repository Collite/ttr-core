// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.sql

import org.tatrman.ttrp.emit.core.PythonText
import org.tatrman.ttrp.emit.polars.PolarsCsv
import org.tatrman.ttrp.emit.polars.PolarsHead

/**
 * Emits the runtime script for a **decomposed Postgres island** as a Python
 * `adbc_driver_postgresql` program (S3.5 T3.5.4). A PG island that must both ingest a CSV and
 * export Arrow can't be a plain `psql -f` — Arrow export needs the query and its session-local
 * temp tables on a **single ADBC connection** (`fetch_arrow_table`). So the invocation binding for
 * such an island is `python3` (run.sh already dispatches python3 islands), and the compute still
 * runs server-side in Postgres — a genuine second engine for A4.
 *
 * Structure:
 *  1. one connection from `TTR_CONN_<ENGINE>`;
 *  2. [SqlTemp]s — `CREATE TEMP TABLE <t> AS <sql>` (e.g. the same-engine `accounts` handoff:
 *     acc_prep's fragment SQL inlined, no cross-session staging);
 *  3. [CsvTemp]s — the file read by the line of a script in Polars ([PolarsCsv]) + `adbc_ingest` (COPY into a temporary
 *     table), so a CSV means the same on both engines. Only a script with one of them needs Polars;
 *  4. [Output]s — one `execute` + `fetch_arrow_table` + Arrow-IPC write per container OUT port
 *     (`out/…` display, `staging/…` store — the same sinks the Polars variant writes).
 *
 * SQL stands in the script as a string over several lines that Python reads back as it was ([PythonText.sql]).
 */
class PgAdbcIslandEmitter {
    /** A temp table materialized from a SQL query (`CREATE TEMP TABLE <table> AS <sql>`). */
    data class SqlTemp(
        val table: String,
        val sql: String,
    )

    /**
     * A temp table populated from a CSV via typed read + `adbc_ingest` (COPY, `temporary=True`). Each of the [columns] is
     * a name and its type as the world spells it; PostgreSQL gets its types from what is read.
     */
    data class CsvTemp(
        val table: String,
        val csvPath: String,
        val columns: List<Pair<String, String>>,
    )

    /**
     * One island output: the terminal SQL and the Arrow sink path (`out/…` / `staging/…`). An action display's
     * output carries its [arrowSchema] (`name → pyarrow type`, [org.tatrman.ttrp.emit.core.DisplayTypes.arrow]):
     * the fetched table is cast to it before it is written, so its file has the schema every other source of the
     * display writes (ADBC returns `NUMERIC` as an opaque extension type and text as `string`). Without one the
     * numbers get the types of [NUMBERS]. The same rows go into each file of [also], and the database is asked once.
     */
    data class Output(
        val sql: String,
        val sinkPath: String,
        val arrowSchema: List<Pair<String, String>>? = null,
        val also: List<String> = emptyList(),
    )

    /** With [steps] the rows come from steps, else from an SQL text: the error for a number without room goes by it. */
    fun emit(
        connEnv: String,
        sqlTemps: List<SqlTemp>,
        csvTemps: List<CsvTemp>,
        outputs: List<Output>,
        counts: List<SiteCountQueries> = emptyList(),
        steps: Boolean = false,
    ): String {
        val texts =
            sqlTemps.map { it.sql } + outputs.map { it.sql } +
                counts.flatMap { listOf(it.inCount, it.processed, it.rejects) }
        val readsNumbers = outputs.any { it.arrowSchema == null }
        return buildString {
            // Before everything else, so that a run without it has read and written nothing.
            if (csvTemps.isNotEmpty()) append(PolarsHead.TEXT)
            appendLine("import os")
            appendLine("import adbc_driver_postgresql.dbapi as _dbapi")
            appendLine("import pyarrow as _pa")
            if (readsNumbers) appendLine("import pyarrow.compute as _pc")
            // Nothing uses it. It stays so that a script without a CSV is the one that it was.
            if (csvTemps.isEmpty()) appendLine("import pyarrow.csv as _pacsv")
            appendLine("import pyarrow.ipc as _paipc")
            appendLine()
            appendLine("def _write_ipc(_table, _path):")
            appendLine("    with _pa.OSFile(_path, \"wb\") as _f:")
            appendLine("        with _paipc.new_file(_f, _table.schema) as _w:")
            appendLine("            _w.write_table(_table)")
            appendLine()
            if (readsNumbers) {
                (if (steps) NUMBERS_OF_STEPS else NUMBERS).forEach(::appendLine)
                appendLine()
            }
            if (csvTemps.any { PolarsCsv.checks(it.columns) }) {
                PolarsCsv.HELPER.forEach(::appendLine)
                appendLine()
            }
            appendLine("_conn = _dbapi.connect(os.environ[${PythonText.line(connEnv)}])")
            appendLine("try:")
            appendLine("    _cur = _conn.cursor()")
            if (texts.any { '\\' in it }) appendLine("    _cur.execute(${PythonText.line(PLAIN_BACKSLASH)})")
            sqlTemps.forEach { t ->
                appendLine("    # temp table: ${t.table} (from SQL)")
                appendLine("    _cur.execute(${PythonText.sql("CREATE TEMP TABLE \"${t.table}\" AS\n${t.sql}")})")
            }
            csvTemps.forEach { t ->
                val variable = "_t_${PythonText.name(t.table)}"
                appendLine("    # temp table: ${t.table} (typed CSV → adbc_ingest COPY, temporary)")
                appendLine("    $variable = ${PolarsCsv.read(t.csvPath, t.columns)}")
                appendLine(
                    "    _cur.adbc_ingest(${PythonText.line(
                        t.table,
                    )}, $variable.to_arrow(), mode=\"create\", temporary=True)",
                )
            }
            outputs.forEachIndexed { i, o ->
                appendLine("    # output → ${(listOf(o.sinkPath) + o.also).joinToString(", ")}")
                appendLine("    _cur.execute(${PythonText.sql(o.sql)})")
                val table =
                    o.arrowSchema?.let { fields ->
                        val schema = fields.joinToString(", ") { (name, type) -> "(${PythonText.line(name)}, $type)" }
                        "_cur.fetch_arrow_table().cast(_pa.schema([$schema]))"
                    } ?: "_numbers(_cur.fetch_arrow_table())"
                if (o.also.isNotEmpty()) appendLine("    _rows = $table")
                val rows = if (o.also.isEmpty()) table else "_rows"
                for (path in listOf(o.sinkPath) + o.also) {
                    appendLine("    _write_ipc($rows, ${PythonText.line(path)})")
                }
            }
            if (counts.isNotEmpty()) appendCounts(counts)
            appendLine("    _conn.commit()")
            appendLine("finally:")
            appendLine("    _conn.close()")
        }
    }

    /**
     * A run-time `counts.json` writer (RJ-P5 eighth conform point): per reject site, run the three
     * independent `count(*)` queries on the same session (temp tables in scope) and write the
     * `(in, processed, rejects)` triple. Balances the same three numbers Polars writes, so the
     * cross-engine partition check has both engines' honest counts.
     */
    private fun StringBuilder.appendCounts(counts: List<SiteCountQueries>) {
        appendLine("    # --- ttrp partition counts (RJ-P5 eighth conform point) ---")
        appendLine("    import json as _json")
        appendLine("    _ttrp_sites = []")
        counts.forEach { c ->
            appendLine("    _cur.execute(${PythonText.sql(c.inCount)})")
            appendLine("    _ttrp_in = _cur.fetchone()[0]")
            appendLine("    _cur.execute(${PythonText.sql(c.processed)})")
            appendLine("    _ttrp_proc = _cur.fetchone()[0]")
            appendLine("    _cur.execute(${PythonText.sql(c.rejects)})")
            appendLine("    _ttrp_rej = _cur.fetchone()[0]")
            appendLine(
                "    _ttrp_sites.append({\"site\": ${PythonText.line(c.site)}, \"in\": _ttrp_in, " +
                    "\"processed\": _ttrp_proc, \"rejects\": _ttrp_rej})",
            )
        }
        appendLine("    with open(\"counts.json\", \"w\") as _ttrp_f:")
        appendLine("        _json.dump({\"sites\": _ttrp_sites}, _ttrp_f, indent=2)")
    }

    companion object {
        /**
         * A whole number of the database gets 64 bits, for Polars adds up 32 of them without room for the sum. A
         * `numeric` comes as a text and becomes a decimal with the digits of its column, which PostgreSQL tells in the
         * type modifier. A computed one has none, and gets 20: an average or a quotient has 16 to 20 of them. The cast
         * of `pyarrow` ends with an error where a value would be rounded. Where one is too long it does so only from 256
         * bits to 128: from a text it multiplies by ten for each digit after the point, and does not always see that the
         * number has left its 128 bits. 256 bits have room for 76 digits, and behind them it does not see that either.
         */
        private fun numbers(
            advice: String,
            rest: String,
        ) = """
            def _numbers(_table):
                for _i, _field in enumerate(_table.schema):
                    _told = _field.metadata or {}
                    if _pa.types.is_integer(_field.type):
                        _to = _pa.int64()
                    elif _told.get(b"ADBC:postgresql:typname") == b"numeric":
                        if b"POSTGRESQL:typmod" not in _told:
                            raise RuntimeError("the digits of the column " + _field.name + " are not known: "
                                               "install adbc-driver-postgresql 1.13.0 or newer")
                        _mod = int(_told[b"POSTGRESQL:typmod"]) - 4
                        _to = _pa.decimal128(38, 20 if _mod < 0 else min(38, max(0, ((_mod & 2047) ^ 1024) - 1024)))
                    else:
                        continue
                    _column = _table.column(_i)
                    if isinstance(_column.type, _pa.BaseExtensionType):
                        _column = _pa.chunked_array([_c.storage for _c in _column.chunks], _column.type.storage_type)
                    try:
                        if _pa.types.is_decimal(_to):
                            if (_pc.max(_pc.utf8_length(_column)).as_py() or 0) > 76:
                                raise _pa.ArrowInvalid("too long")
                            _column = _column.cast(_pa.decimal256(76, _to.scale))
                        _column = _column.cast(_to)
                    except _pa.ArrowInvalid:
                        raise ValueError("a value of the column " + _field.name + " does not fit into " + str(_to)
                                         + ": it has more digits, or it is no number. $advice
                                         $rest) from None
                    _table = _table.set_column(_i, _pa.field(_field.name, _to, _field.nullable), _column)
                return _table
            """.trimIndent().lines()

        private val NUMBERS =
            numbers("Cast it in the SQL text, to a \"", "\"decimal with fewer digits or to a float\"")

        /** A decimal helps with too many digits on either side of the point, a `round` only after it, a float with a NaN. */
        private val NUMBERS_OF_STEPS =
            numbers(
                "Cast it in a step, cast(\"",
                "+ _field.name + \" as decimal(38, 6)), which rounds it, or to a float\"",
            )

        /**
         * PostgreSQL reads a backslash in a plain literal as a plain sign, as the check does, unless a database or a
         * role has turned that off. So a script whose text has a backslash says it for its own connection.
         */
        const val PLAIN_BACKSLASH = "SET standard_conforming_strings = on"
    }
}
