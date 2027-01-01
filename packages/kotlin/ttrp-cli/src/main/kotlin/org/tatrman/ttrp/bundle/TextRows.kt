// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttrp.emit.core.DisplayTypes
import org.tatrman.ttrp.emit.core.PythonText
import org.tatrman.ttrp.emit.polars.PolarsHead
import org.tatrman.ttrp.emit.sql.PgAdbcIslandEmitter
import org.tatrman.ttrp.graph.collapse.TransferStep
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.movement.HandOver

/**
 * The script that asks a database for the rows of an SQL text and writes them for all who take them: a container on
 * Polars, a display and a store. `psql` has run the text before and has printed its rows, which nobody can take.
 *
 * It asks once, so everybody here has the same rows, also from a text with `random()` or `now()` in it.
 */
internal object TextRows {
    /** The table of the script's own connection that keeps the rows where they are read in more than one way. */
    private const val KEPT = "_ttrp_rows"

    /** The file of each display and store that [step] writes, and the display, whose schema says what is in it. */
    fun results(
        graph: TtrpGraph,
        step: TransferStep,
    ): List<Pair<String, Display?>> =
        step.sinks.mapNotNull { id ->
            val from = graph.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to.nodeId == id }?.from
            val container = from?.let { graph.containers[it.nodeId] } ?: return@mapNotNull null
            val sink = graph.nodes.getValue(id)
            HandOver.result(graph, sink, container.label, from.port) to sink as? Display
        }

    /** The script for the [files] with the rows of the text [sql], on a database of the type [engineType]. */
    fun script(
        files: List<Pair<String, Display?>>,
        connEnv: String,
        sql: String,
        engineType: String?,
    ): String {
        val (shaped, plain) = files.distinctBy { it.first }.partition { it.second?.schema != null }
        if (engineType != "postgres") return byPolars(plain.map { it.first }, connEnv, sql)

        fun outputs(rows: String) =
            listOfNotNull(
                plain.firstOrNull()?.let { (file, _) ->
                    PgAdbcIslandEmitter.Output(rows, file, also = plain.drop(1).map { it.first })
                },
            ) + shaped.map { (file, display) -> shapedOutput(rows, file, display!!) }
        if (shaped.isEmpty() || files.size == 1) {
            return PgAdbcIslandEmitter().emit(connEnv, emptyList(), emptyList(), outputs(closed(sql)))
        }
        val kept = PgAdbcIslandEmitter.SqlTemp(KEPT, sql)
        return PgAdbcIslandEmitter().emit(connEnv, listOf(kept), emptyList(), outputs("SELECT * FROM \"$KEPT\""))
    }

    /** Nobody knows the columns of a text here, so the database says it where one of the schema is missing. */
    private fun shapedOutput(
        rows: String,
        file: String,
        display: Display,
    ): PgAdbcIslandEmitter.Output {
        val schema = display.schema!!
        val names = schema.columns.map { it.name }.toSet()
        val sql = PgIslandScript.displayProjection(rows, schema, names, display.name, "", display.location)
        val types = schema.columns.map { it.name to DisplayTypes.arrow(DisplayTypes.of(it)) }
        return PgAdbcIslandEmitter.Output(sql, file, types)
    }

    /** The driver writes a bracket behind the text, which a remark in the last line would take in. */
    private fun closed(sql: String): String = if ("--" in sql.lines().last()) "$sql\n" else sql

    private fun byPolars(
        files: List<String>,
        connEnv: String,
        sql: String,
    ): String {
        val query = "SELECT * FROM (\n${sql.trimEnd()}\n) AS _ttrp_src"
        return buildString {
            appendLine("import os")
            append(PolarsHead.TEXT)
            appendLine("uri = os.environ[\"$connEnv\"]")
            appendLine("df = pl.read_database_uri(${PythonText.line(query)}, uri, engine=\"adbc\")")
            files.forEach { appendLine("df.write_ipc(\"$it\")") }
        }
    }
}
