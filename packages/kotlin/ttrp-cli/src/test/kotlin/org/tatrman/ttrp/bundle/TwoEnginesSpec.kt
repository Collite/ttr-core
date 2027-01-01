// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.project.TtrpManifestReader
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

/**
 * A program says the same on a database and in Polars. A database runs its text as it is written, a Polars script is
 * made from the steps that the text is read as. So each text here runs word for word on DuckDB and as a script in
 * Polars, and the columns and rows are compared, or the build refuses it and says why.
 *
 * The two tables have the same columns with other values, and some are empty: whoever takes a column from the wrong
 * table, or an empty value for one like any other, gives other rows.
 *
 * Needs `python3` with `polars` and `pyarrow`. Without them the cases print a SKIP line and pass, but not where the run
 * asks for Polars (`TTRP_CONFORM_POLARS=1`, as CI does).
 */
class TwoEnginesSpec :
    FunSpec({
        val texts = TwoEnginesTexts.all
        val run by lazy { TwoEnginesRun(texts) }

        test("each text has a name of its own") {
            texts.groupBy { it.name }.filterValues { it.size > 1 }.keys shouldBe emptySet()
        }

        for (text in texts) {
            test("${text.language}: ${text.name}") {
                val refusal = run.refusal(text)
                withClue(text.text) {
                    if (text.refused == null) refusal shouldBe "" else refusal shouldContain text.refused
                }
                val found = run.polars?.get(text)
                if (found != null) {
                    withClue(run.script(text)) {
                        if (text.fails) {
                            found.error shouldNotBe null
                            found.error.orEmpty() shouldContain text.says
                            shouldThrow<SQLException> { run.database(text) }
                        } else {
                            found shouldBe run.database(text)
                        }
                    }
                }
            }
        }
    })

/** What a text gives: its columns and rows, or the error of the engine. */
private data class Rows(
    val columns: List<String>,
    val rows: List<List<String?>>,
    val error: String? = null,
)

private class TwoEnginesRun(
    texts: List<TwoEnginesText>,
) {
    private val project = ActionDisplayBundleTest.locate("packages/kotlin/ttrp-frontend/src/test/resources/display")
    private val manifest = TtrpManifestReader.resolve(project).manifest
    private val root = Files.createTempDirectory("ttrp-two-engines")

    private val built =
        texts.associateWith { text ->
            runCatching {
                BundleAssembler("1.0.0").build(
                    source = program(text),
                    fileName = "two.ttrp",
                    pipelineManifest = manifest,
                    modelsRoot = manifest.modelsRoot(),
                    outDir = Files.createTempDirectory(root, "text"),
                )
            }
        }

    /** What each text gives in Polars, or null where there is no Polars. */
    val polars: Map<TwoEnginesText, Rows>? =
        IslandRun.polarsMissing().let { why ->
            if (why == null) {
                inPolars()
            } else {
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                null
            }
        }

    /** The errors of the build of [text] in one line, empty where it builds. */
    fun refusal(text: TwoEnginesText): String =
        when (val e = built.getValue(text).exceptionOrNull()) {
            null -> ""
            is BundleAssembler.BundleRefused -> e.diagnostics.joinToString("; ") { "${it.id.id}: ${it.message}" }
            is TtrpEmitException -> listOfNotNull(e.id.code, e.detail, e.suggestedAlternative).joinToString(": ")
            else -> throw e
        }

    fun script(text: TwoEnginesText): String = Files.readString(island(text).let { (dir, file) -> dir.resolve(file) })

    fun database(text: TwoEnginesText): Rows =
        DriverManager.getConnection("jdbc:duckdb:").use { db ->
            db.createStatement().use { s ->
                for ((table, rows) in tables) {
                    s.execute("CREATE TABLE $table ($COLUMNS)")
                    s.execute("INSERT INTO $table VALUES " + rows.joinToString(", ") { "($it)" })
                }
                s.executeQuery(text.onDatabase ?: text.text).use { rs ->
                    val columns = (1..rs.metaData.columnCount).map { rs.metaData.getColumnLabel(it) }
                    val rows = mutableListOf<List<String?>>()
                    while (rs.next()) rows += columns.indices.map { i -> rs.getObject(i + 1)?.let(::told) }
                    inOrder(text, Rows(columns, rows))
                }
            }
        }

    private fun island(text: TwoEnginesText): Pair<Path, String> {
        val bundle = built.getValue(text).getOrThrow()
        val island = bundle.manifest.islands.single { it.name == "review" }
        return bundle.dir to island.file
    }

    /** All scripts in one process: it is Polars that takes long to start. */
    private fun inPolars(): Map<TwoEnginesText, Rows> {
        val scripts = built.filterValues { it.isSuccess }.keys.toList()
        val runner = root.resolve("run.py")
        Files.writeString(runner, RUNNER)
        val python = ProcessBuilder("python3", runner.toString())
        val process = python.redirectError(ProcessBuilder.Redirect.INHERIT).start()
        process.outputStream.bufferedWriter().use { out ->
            for ((table, rows) in tables) {
                val literal = rows.joinToString(", ", "[", "]") { "[${it.replace("NULL", "None")}]" }
                out.write("$table\t$literal\n")
            }
            scripts.forEach { text -> island(text).let { (dir, file) -> out.write("$dir\t$file\n") } }
        }
        val answers = process.inputStream.bufferedReader().readLines()
        check(process.waitFor() == 0) { "the scripts did not run to their end" }
        check(answers.size == scripts.size) { "${scripts.size} scripts gave ${answers.size} answers" }
        return scripts.zip(answers.map { Json.parseToJsonElement(it).jsonObject }).associate { (text, answer) ->
            val rows = (answer["rows"] as? JsonArray).orEmpty().map { row -> row.jsonArray.map(::value) }
            val columns = (answer["columns"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
            text to inOrder(text, Rows(columns, rows, answer["error"]?.jsonPrimitive?.content))
        }
    }

    private fun value(e: JsonElement): String? = if (e is JsonNull) null else told(e.jsonPrimitive.content)

    /** A number the same way whatever its type; six digits, for a quotient has no end. */
    private fun told(value: Any): String =
        "$value".toBigDecimalOrNull()?.setScale(6, RoundingMode.HALF_UP)?.let { number ->
            if (number.signum() == 0) "0" else number.stripTrailingZeros().toPlainString()
        } ?: "$value"

    /** Where the text has no order the rows have none; the columns are told by their names in every case. */
    private fun inOrder(
        text: TwoEnginesText,
        found: Rows,
    ): Rows {
        val order = found.columns.indices.sortedBy { found.columns[it] }
        val rows = found.rows.map { row -> order.map { row[it] } }
        return Rows(order.map { found.columns[it] }, if (text.sorted) rows else rows.sortedBy { "$it" }, found.error)
    }

    private fun program(text: TwoEnginesText): String {
        val quotes = "\"\"\""
        val body =
            if (text.language == "flow") "{\n${text.text}\n}" else "$quotes${text.language}\n${text.text}\n$quotes"
        return """
            uses world "shop.worlds.local"

            raw = load(files.orders, schema: orders_csv)
            more = load(files.lines, schema: orders_csv)

            container review(in o, in l, out found) target pl BODY

            raw -> review.o
            more -> review.l
            review.found -> display(found)
            """.trimIndent().replace("BODY", body)
    }

    private companion object {
        const val COLUMNS = "order_id BIGINT, email VARCHAR, amount DECIMAL(19, 2), status BIGINT"

        val tables =
            mapOf(
                "o" to
                    listOf(
                        "1, 'ann', 120.50, 1",
                        "2, 'bob', 2500.00, 2",
                        "3, 'cid', 1500.25, 1",
                        "4, 'dee', NULL, 3",
                        "5, 'ann', 10.00, NULL",
                    ),
                "l" to
                    listOf(
                        "1, 'x1', 5.00, 2",
                        "2, 'x2', NULL, 2",
                        "3, 'x3', 7.50, NULL",
                        "4, 'x4', 1.00, 9",
                        "5, 'x2', 2.00, 1",
                    ),
            )

        /** Reads the tables and the scripts, runs each in its folder and writes a line of JSON for it. */
        val RUNNER =
            """
            import ast, contextlib, io, json, os, pathlib, runpy, sys
            from decimal import Decimal
            import polars as pl

            types = {"order_id": pl.Int64, "email": pl.String, "amount": pl.Decimal(19, 2), "status": pl.Int64}
            lines = [line.split("\t") for line in sys.stdin.read().splitlines()]
            frames = {}
            for table, rows in lines[:2]:
                rows = [[a, b, None if c is None else Decimal(str(c)), d] for a, b, c, d in ast.literal_eval(rows)]
                frames[table] = pl.DataFrame(rows, schema=types, orient="row")
            for folder, script in lines[2:]:
                os.chdir(folder)
                for d in ("staging", "out"):
                    os.makedirs(d, exist_ok=True)
                for table, frame in frames.items():
                    frame.write_ipc(f"staging/review.in.{table}.arrow", compat_level=pl.CompatLevel.oldest())
                try:
                    with contextlib.redirect_stdout(io.StringIO()):
                        runpy.run_path(script)
                except BaseException as e:
                    print(json.dumps({"error": f"{type(e).__name__}: {e}"}))
                    continue
                # Not under the `try`: an error here is this runner's, not the script's.
                found = pl.read_ipc(pathlib.Path("out/found.arrow").read_bytes())
                rows = [[None if v is None else str(v) for v in row] for row in found.rows()]
                print(json.dumps({"columns": found.columns, "rows": rows}))
            """.trimIndent()
    }
}
