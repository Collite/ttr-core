// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.tatrman.ttrp.emit.polars.PolarsCsv
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * A CSV means the same in Polars and on PostgreSQL: the same rows, or an end at the same value. Each file here is read
 * by one program, once with its container in Polars and once with it on PostgreSQL.
 *
 * Needs `python3` with `polars` and `pyarrow`, and for PostgreSQL `TTRP_CONFORM_PG=1` and `TTR_CONN_ERP_PG`. Without them
 * a case prints a SKIP line and passes, but not where the run asks for Polars (`TTRP_CONFORM_POLARS=1`, as CI does).
 */
class CsvOnTwoEnginesSpec :
    FunSpec({
        val engines = listOf("polars", "postgres")

        fun run(
            csv: Csv,
            engine: String,
            env: Map<String, String> = emptyMap(),
        ): Pair<Path, IslandRun.Result>? {
            IslandRun.polarsMissing()?.let { why ->
                check(System.getenv("TTRP_CONFORM_POLARS") != "1") { why }
                System.err.println("SKIP: $why")
                return null
            }
            val conn =
                if (engine == "postgres") {
                    if (System.getenv("TTRP_CONFORM_PG") != "1") {
                        System.err.println("SKIP: TTRP_CONFORM_PG != 1, the CSV was not read on PostgreSQL.")
                        return null
                    }
                    checkNotNull(System.getenv("TTR_CONN_ERP_PG")) { "TTRP_CONFORM_PG=1 without TTR_CONN_ERP_PG" }
                } else {
                    ""
                }
            val built = CsvPrograms.build(csv, engine)
            return built.dir to IslandRun.run(built.dir, CsvPrograms.island(built), env + ("TTR_CONN_PG" to conn))
        }

        for (csv in CsvPrograms.files) {
            for (engine in engines) {
                test("$engine: ${csv.name}") {
                    val (dir, run) = run(csv, engine) ?: return@test
                    withClue("${csv.text}\n---\n${run.output}") {
                        if (csv.ends == null) {
                            run.exitCode shouldBe 0
                            CsvPrograms.rows(dir) shouldBe csv.rows
                        } else {
                            run.exitCode shouldNotBe 0
                            run.output shouldContain csv.ends
                            Files.exists(dir.resolve(CsvPrograms.OUT)) shouldBe false
                        }
                    }
                }
            }
        }

        test("the script on PostgreSQL reads the file by the line that the one in Polars has") {
            val lines =
                engines.map { engine ->
                    val script = CsvPrograms.script(CsvPrograms.build(CsvPrograms.files.first(), engine))
                    val read = script.lines().filter { "files/items.csv" in it }
                    read shouldHaveSize 1
                    script shouldContain PolarsCsv.HELPER.joinToString("\n")
                    read.single().substringAfter(" = ")
                }
            lines[1] shouldBe lines[0]
        }

        test("the columns get the types in PostgreSQL that the schema declares") {
            val (dir, run) = run(CsvPrograms.files.first(), "postgres") ?: return@test
            withClue(run.output) { run.exitCode shouldBe 0 }
            CsvPrograms.types(dir).map { it.replace(Regex("[(\\[].*"), "") } shouldBe
                listOf("int64", "string", "int64", "double", "decimal128", "date32", "timestamp", "bool")
        }

        test("the message about a number with too many digits, or about a date, does not tell the value") {
            val values = mapOf("a decimal with more digits" to "7.555", "01/02/2026" to "01/02", "09/18" to "09/18")
            for ((name, value) in values) {
                val csv = CsvPrograms.files.first { it.name.startsWith(name) }
                for (engine in engines) {
                    val (_, run) = run(csv, engine) ?: return@test
                    run.exitCode shouldBe 1
                    run.output shouldNotContain value
                }
            }
        }

        // A `polars` with nothing but its version, and a database that does not exist: the version is asked first.
        test("an older Polars ends the run on PostgreSQL before the script connects or reads") {
            val built = CsvPrograms.build(CsvPrograms.files.first(), "postgres")
            val old = Files.createDirectories(built.dir.resolve("old"))
            Files.writeString(old.resolve("polars.py"), "__version__ = '1.42.1'\n")
            val env = mapOf("PYTHONPATH" to "$old", "TTR_CONN_PG" to "postgresql://nobody@127.0.0.1:1/none")
            val run =
                runCatching { IslandRun.run(built.dir, CsvPrograms.island(built), env) }.getOrElse {
                    System.err.println("SKIP: python3 not runnable: ${it.message}")
                    return@test
                }
            run.exitCode shouldBe 1
            run.output.trim() shouldBe
                "this script needs Polars 2.0.0 or newer, and this Python has 1.42.1: pip install 'polars>=2.0.0'"
        }

        test("a program on PostgreSQL that reads no file needs no Polars") {
            val scripts = HandOverPrograms.Staged(HandOverPrograms.build(HandOverPrograms.tableAlone).dir).scripts
            scripts.keys shouldBe setOf("active.sql", "a.py")
            for (script in scripts.values) script shouldNotContain "polars"
        }
    })

/** A file, and what a program makes of it: its [rows], or the run [ends] with these words. The program [casts] the word. */
class Csv(
    val name: String,
    val text: String,
    val rows: List<String> = emptyList(),
    val ends: String? = null,
    val schema: String = "items_csv",
    val casts: Boolean = false,
)

object CsvPrograms {
    const val OUT = "out/found.arrow"

    private const val HEADER = "id,word,n,f,m,d,t,b"
    private const val GOOD = "1,x,7,7.5,7.50,2026-09-18,2026-09-18T10:00:00Z,true"

    /** What `GOOD` is on both engines. */
    private const val READ = "1/'x'/7/7.5/7.5/2026-09-18/2026-09-18 10:00:00+00:00/True"

    /** As long as PostgreSQL hands a `numeric` without digits of its own over: 18 digits before the point. */
    private const val LONG = "787786701005512201.77,787786701005512201.7127241572,7.8778670100551220177"

    private val WORLD =
        """
        package csv.worlds
        model world

        def world both {
            def engine polars { type: polars }
            def engine pg { type: postgres, version: "16" }
            def executor sh { type: bash }
            def storage files {
                type: local_dir, path: "/data/files",
                def schema items_csv {
                    id: int, word: string, n: int, f: float, m: decimal, d: date, t: timestamp, b: bool
                }
                def schema word_csv { word: string }
                def schema date_csv { d: date }
                def schema long_csv {
                    a: { type: decimal, length: 38, precision: 2 },
                    b: { type: decimal, length: 38, precision: 10 },
                    c: { type: decimal, length: 20, precision: 19 }
                }
                def schema digits_csv { a: number, b: { type: decimal, length: 19, precision: 4 }, c: float }
            }
            def storage stage { type: local_dir, path: "/data/stage", staging: true }
        }
        """.trimIndent() + "\n"

    /** The words that stand for an empty value elsewhere, and a few like them. */
    private val words =
        (
            "NA|N/A|n/a|#N/A|#NA|#N/A N/A|NULL|null|NaN|nan|-NaN|-nan|" +
                "1.#IND|-1.#IND|1.#QNAN|-1.#QNAN|None|na"
        ).split("|")

    private fun file(vararg rows: String) = (listOf(HEADER) + rows).joinToString("\n", postfix = "\n")

    /** The good row with [value] in the column [name]. */
    private fun with(
        name: String,
        value: String,
    ): String {
        val at = HEADER.split(',').indexOf(name)
        return GOOD.split(',').mapIndexed { i, good -> if (i == at) value else good }.joinToString(",")
    }

    private fun tooMany(
        name: String,
        digits: Int,
        row: Int,
    ) = "the column $name has a number with more than $digits digits after the point, in row $row below the header"

    private fun inTwoWays(
        name: String,
        row: Int,
    ) = "the column $name has a date that can be read in two ways, in row $row below the header"

    /** A file for each of the [values], with a slash or a hyphen where the year does not come first. */
    private fun twoWays(
        name: String,
        values: String,
    ): Array<Csv> =
        values
            .split('|')
            .map { Csv("$it in the column $name", file(with(name, it)), ends = inTwoWays(name, 1)) }
            .toTypedArray()

    private fun read(
        name: String,
        value: String,
    ): String {
        val at = HEADER.split(',').indexOf(name)
        return READ.split('/').mapIndexed { i, good -> if (i == at) value else good }.joinToString("/")
    }

    val files: List<Csv> =
        listOf(
            Csv("a row with a value in every column", file(GOOD), listOf(READ)),
            Csv(
                "a word is that word in a column of texts",
                file(*words.map { with("word", it) }.toTypedArray()),
                words.map { "1/'$it'/" + READ.substringAfter("'/") },
            ),
            Csv(
                "a word in quotes is that word",
                file(*words.map { with("word", "\"$it\"") }.toTypedArray()),
                words.map { "1/'$it'/" + READ.substringAfter("'/") },
            ),
            Csv("nothing is empty in a column of every type", file(",,,,,,,"), listOf("-/-/-/-/-/-/-/-")),
            Csv(
                "two quotes are a text without a sign, and empty in every other column",
                file("1,\"\",\"\",\"\",\"\",\"\",\"\",\"\""),
                listOf("1/''/-/-/-/-/-/-"),
            ),
            Csv(
                "a space stays in a text and is empty in a number",
                file("1, , , , ,2026-09-18,,"),
                listOf("1/' '/-/-/-/2026-09-18/-/-"),
            ),
            Csv(
                "an empty line is an empty row, between two rows and at the end",
                file(GOOD, "", GOOD, ""),
                listOf(READ, "-/-/-/-/-/-/-/-", READ, "-/-/-/-/-/-/-/-"),
            ),
            Csv("an empty line of one column", "word\nx\n\ny\n", listOf("'x'", "-", "'y'"), schema = "word_csv"),
            Csv("two quotes in one column", "word\nx\n\"\"\ny\n", listOf("'x'", "''", "'y'"), schema = "word_csv"),
            Csv("no rows", file(), emptyList()),
            Csv("nan in a float is not a number", file(with("f", "nan")), listOf(read("f", "nan"))),
            Csv("NA in a whole number", file(GOOD, with("n", "NA")), ends = "NA"),
            Csv("NULL in a float", file(GOOD, with("f", "NULL")), ends = "NULL"),
            Csv("nan in a decimal", file(GOOD, with("m", "nan")), ends = "nan"),
            Csv("N/A in a date", file(GOOD, with("d", "N/A")), ends = "N/A"),
            Csv("null in a time", file(GOOD, with("t", "null")), ends = "null"),
            Csv("NA in a bool", file(GOOD, with("b", "NA")), ends = "NA"),
            Csv("1 in a bool", file(with("b", "1")), ends = "`1`"),
            Csv("a number with a space behind it", file(with("n", "7 ")), ends = "`7 `"),
            Csv("a single quote in a text", file(with("word", "5\" pipe")), ends = "CSV"),
            Csv("another name in the header", file(GOOD).replaceFirst("word", "wort"), ends = "column"),
            Csv("a column that the file does not have", "id,word\n1,x\n", ends = "column"),
            Csv("a column more in the file", "$HEADER,z\n$GOOD,1\n", ends = "column"),
            Csv(
                "the columns in another order",
                "word,id,n,f,m,d,t,b\nx,1," + GOOD.substringAfter("x,") + "\n",
                listOf(READ),
            ),
            Csv(
                "a number that is read as a text and cast: NA is a rejected row, nothing is an empty number",
                "word\n7\nNA\n\n",
                listOf("7", "-"),
                schema = "word_csv",
                casts = true,
            ),
            Csv(
                "a date begins with its year",
                file(with("d", "2026/09/18"), with("d", "2026-9-18"), with("d", "\" 2026-09-18\"")),
                List(3) { READ },
            ),
            Csv(
                "a date with points begins with its day",
                file(with("d", "18.09.2026"), with("d", "18.9.2026"), with("d", " 18. 9. 2026")),
                List(3) { READ },
            ),
            Csv("a time begins with its year", file(with("t", "2026/09/18 10:00:00")), listOf(READ)),
            Csv(
                "a time with points begins with its day",
                file(with("t", "18.09.2026 10:00:00"), with("t", "18.9.2026 10:00:00")),
                List(2) { READ },
            ),
            *twoWays("d", "01/02/2026|01-02-2026|18/09/2026|09/18/2026|1/2/2026|26-09-18| 18-09-2026"),
            *twoWays("t", "01/02/2026 10:00:00|18-09-2026 10:00|09/18/2026 10:00:00|01/02/2026"),
            Csv(
                "a date that can be read in two ways, below others and where no column is a decimal",
                "d\n2026-09-18\n\n26-09-18\n",
                ends = inTwoWays("d", 3),
                schema = "date_csv",
            ),
            Csv("a time without a zone", file(with("t", "2026-09-18 10:00:00")), listOf(READ)),
            Csv(
                "a decimal with more digits than its type ends the run",
                file(GOOD, with("m", "7.555")),
                ends = tooMany("m", 2, 2),
            ),
            Csv(
                "a digit far behind the point",
                file(with("m", "7.5" + "0".repeat(40) + "1")),
                ends = tooMany("m", 2, 1),
            ),
            Csv("more digits by an exponent", file(GOOD, "", with("m", "75E-3")), ends = tooMany("m", 2, 3)),
            Csv(
                "zeros behind the last digit do not count, nor does an exponent that gives none",
                file(with("m", "7.5000"), with("m", "\" +7.50\""), with("m", "0.75e1"), with("m", "7500e-3")),
                List(4) { READ },
            ),
            Csv(
                "a decimal with all its digits",
                file(with("m", "12345678901234567.89")),
                listOf(read("m", "12345678901234567.89")),
            ),
            Csv(
                "a decimal with too many digits before the point",
                file(with("m", "123456789012345678")),
                ends = "column 'm'",
            ),
            Csv(
                "a long decimal keeps its digits",
                "a,b,c\n$LONG\n-${LONG.replace(",", ",-")}\n",
                listOf(LONG.replace(',', '/'), "-" + LONG.replace(",", "/-")),
                schema = "long_csv",
            ),
            *listOf(
                "a" to "7877867010055122017712724157278778670,1,1",
                "b" to "1,78778670100551220177127241572,1",
                "c" to "1,1,78",
            ).map { (name, row) ->
                val ends = "column '$name'"
                Csv("a digit too many before the point, $name", "a,b,c\n$row\n", ends = ends, schema = "long_csv")
            }.toTypedArray(),
            Csv(
                "a number has two digits after the point, a decimal as many as it declares, a float all",
                "a,b,c\n7.55,7.5555,7.555555\n",
                listOf("7.55/7.5555/7.555555"),
                schema = "digits_csv",
            ),
            Csv(
                "a number with three digits",
                "c,b,a\n1,1,1\n1,1,7.555\n",
                ends = tooMany("a", 2, 2),
                schema = "digits_csv",
            ),
            Csv("a row with a field less", "word,id,n,f,m,d,t,b\n" + "x,1\n", listOf("1/'x'/-/-/-/-/-/-")),
        )

    /** The program that selects every column of [csv], with its container on [engine], and the file beside it. */
    fun build(
        csv: Csv,
        engine: String,
    ): BundleAssembler.BundleResult {
        val project = Files.createTempDirectory("ttrp-csv")
        val world = Files.createDirectories(project.resolve("models/csv/worlds")).resolve("both.ttrm")
        Files.writeString(world, WORLD)
        val columns =
            when (csv.schema) {
                "word_csv" -> "word"
                "date_csv" -> "d"
                "digits_csv", "long_csv" -> "a, b, c"
                else -> HEADER.replace(",", ", ")
            }
        val target = if (engine == "postgres") "pg" else "polars"
        val selected =
            """
            uses world "csv.worlds.both"

            container review(out found) target $target {
                r = load(files.items, schema: ${csv.schema})
                found = r -> select($columns)
            }
            review.found -> display(found)
            """.trimIndent()
        val cast =
            """
            uses world "csv.worlds.both"

            container review(out found, err rejects) target $target {
                r = load(files.items, schema: ${csv.schema})
                checked = r -> calc { n = cast(word as int) }
                found = checked -> select(n)
                rejects = checked.rejects
            }
            review.found -> display(found)
            review.rejects -> store(files.bad_rows)
            """.trimIndent()
        val built =
            BundleAssembler("1.0.0").build(
                source = (if (csv.casts) cast else selected) + "\n",
                fileName = "csv.ttrp",
                pipelineManifest = TtrpManifest(world = "csv.worlds.both", manifestDir = project),
                modelsRoot = project.resolve("models"),
                outDir = project.resolve("bundle"),
            )
        Files.writeString(Files.createDirectories(built.dir.resolve("files")).resolve("items.csv"), csv.text)
        return built
    }

    fun island(built: BundleAssembler.BundleResult): String =
        built.manifest.islands
            .single()
            .file

    fun script(built: BundleAssembler.BundleResult): String = Files.readString(built.dir.resolve(island(built)))

    /** The types of the columns that the run in [dir] wrote. */
    fun types(dir: Path): List<String> =
        IslandRun
            .read(dir, listOf(OUT))
            .getValue(OUT)
            .fields
            .map { it.second }

    /** The rows that the run in [dir] wrote: a text in single quotes, `-` for an empty value, no zeros behind a point. */
    fun rows(dir: Path): List<String> {
        val file = IslandRun.read(dir, listOf(OUT)).getValue(OUT)
        val types = file.fields.toMap()
        return file.rows.map { row ->
            row.entries.joinToString("/") { (name, value) ->
                when {
                    value == null -> "-"
                    "string" in types.getValue(name) -> "'$value'"
                    "decimal" in types.getValue(name) -> value.toBigDecimal().stripTrailingZeros().toPlainString()
                    else -> value
                }
            }
        }
    }
}
