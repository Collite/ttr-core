// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.movement

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * Which containers can hand rows to which. Three ways work: an SQL text on PostgreSQL and then Polars, a flow form on
 * PostgreSQL and then Polars, and an SQL text and then a flow form on the same PostgreSQL. For every other way nobody
 * writes the rows, so the plan refuses it, at the arrow.
 */
class HandOverSpec :
    FunSpec({
        /** The shared project with a second PostgreSQL, `dw_pg`, which has the tables of `erp` too where [twin]. */
        fun project(twin: Boolean): Path {
            val from = MetadataFixtures.erpModelsRoot()
            val to = Files.createTempDirectory("ttrp-hand-over").resolve("models")
            Files.walk(from).use { paths ->
                paths.forEach { p ->
                    val target = to.resolve(from.relativize(p).toString())
                    if (Files.isDirectory(p)) Files.createDirectories(target) else Files.copy(p, target)
                }
            }
            val world = to.resolve("acme/worlds/world.ttrm")
            val text = Files.readString(world)
            val polars = "    def engine polars "
            check(text.contains(polars)) { "the shared world has no engine `polars`" }
            val second =
                "    def engine dw_pg   { extends: pg_base, version: \"16.2\" }\n" +
                    if (twin) "    def storage dw_db   { type: postgres, via: dw_pg, hosts: [erp] }\n" else ""
            Files.writeString(world, text.replace(polars, second + polars))
            return to
        }

        val alone by lazy { project(twin = false) }
        val twins by lazy { project(twin = true) }

        /** The shared project with a table `stage` in the database of `erp_pg`. The world has a storage `stage` too. */
        val namedLikeAStorage by lazy {
            project(twin = false).also {
                val tables = it.resolve("erp/db.ttrm")
                val columns = "def column account_id { type: integer }, def column region { type: string }"
                Files.writeString(tables, Files.readString(tables) + "\ndef table stage { columns: [$columns] }\n")
            }
        }

        fun plan(
            program: String,
            models: Path = alone,
        ) = TtrpPipeline(TtrpManifest(world = "acme.worlds.dev", manifestDir = models.parent), models)
            .plan("uses world \"acme.worlds.dev\"\n\n$program\n", "hand-over.ttrp")

        fun errors(
            program: String,
            models: Path = alone,
        ) = plan(program, models).diagnostics.filter { it.severity == Severity.ERROR }

        /** The one error of [program]. */
        fun theError(program: String): TtrpDiagnostic {
            val found = errors(program)
            withClue(found.joinToString("\n") { it.render() }) { found.size shouldBe 1 }
            return found.single()
        }

        val q = "\"\"\""

        /** A container `first` that makes the rows. */
        fun first(
            form: String,
            engine: String,
        ) = when (form) {
            "sql" ->
                "container first(out part) target $engine ${q}sql\n" +
                    "    select account_id, branch_code, region from erp.accounts where status = 'ACTIVE'\n$q"
            else ->
                "container first(out part) target $engine {\n" +
                    "    raw  = load(files.sales_2026, schema: sales_csv)\n" +
                    "    part = filter(raw, amount > 0)\n}"
        }

        /** A container `second` that reads them. */
        fun second(
            form: String,
            engine: String,
        ) = when (form) {
            "sql" ->
                "container second(in accounts, out found) target $engine ${q}sql\n" +
                    "    select a.region from accounts a\n$q"
            else ->
                "container second(in accounts, out found) target $engine {\n" +
                    "    found = filter(accounts, region is not null)\n}"
        }

        fun program(
            from: Pair<String, String>,
            to: Pair<String, String>,
        ) = "${first(from.first, from.second)}\n\n${second(to.first, to.second)}\n\n" +
            "first.part -> second.accounts\nsecond.found -> display(found)"

        val works =
            listOf(
                ("sql" to "erp_pg") to ("flow" to "polars"),
                ("sql" to "erp_pg") to ("sql" to "polars"),
                ("flow" to "erp_pg") to ("flow" to "polars"),
                ("flow" to "erp_pg") to ("sql" to "polars"),
                ("sql" to "erp_pg") to ("flow" to "erp_pg"),
            )

        val nobody =
            listOf(
                ("flow" to "polars") to ("flow" to "polars"),
                ("flow" to "polars") to ("sql" to "polars"),
                ("flow" to "polars") to ("flow" to "erp_pg"),
                ("flow" to "polars") to ("sql" to "erp_pg"),
                ("flow" to "erp_pg") to ("flow" to "erp_pg"),
                ("flow" to "erp_pg") to ("sql" to "erp_pg"),
                ("sql" to "erp_pg") to ("sql" to "erp_pg"),
                ("sql" to "dw_pg") to ("flow" to "erp_pg"),
                ("flow" to "dw_pg") to ("flow" to "erp_pg"),
            )

        for ((from, to) in works) {
            test("${from.first} on ${from.second}, then ${to.first} on ${to.second}, is planned") {
                errors(program(from, to)).shouldBeEmpty()
            }
        }

        for ((from, to) in nobody) {
            test("${from.first} on ${from.second}, then ${to.first} on ${to.second}, is refused at the arrow") {
                val text = program(from, to)
                val error = theError(text)
                withClue(error.render()) {
                    error.id shouldBe TtrpDiagnosticId.MOV_005
                    // Two lines stand above the program.
                    error.location.line shouldBe text.lines().indexOf("first.part -> second.accounts") + 3
                    error.message shouldContain "`first`"
                    error.message shouldContain "`second.accounts`"
                }
            }
        }

        /** A load outside every container that feeds the input [input] of `second`. */
        fun loaded(
            load: String,
            input: String,
            form: String,
            engine: String,
        ) = "acc = $load\n\n${second(form, engine).replace("accounts", input)}\n\n" +
            "acc -> second.$input\nsecond.found -> display(found)"

        val table = "load(erp.accounts)"
        val file = "load(files.sales_2026, schema: sales_csv)"
        val byStorage = "load(erp_db.accounts, schema: { account_id: string, region: string })"
        val outside =
            listOf(
                loaded(table, "orders", "sql", "erp_pg"),
                loaded(file, "accounts", "sql", "erp_pg"),
                loaded(file, "accounts", "flow", "erp_pg"),
                // A file is no table of the database, also where the input has its name.
                loaded(file, "sales_2026", "sql", "erp_pg"),
                loaded("load(files.accounts)", "accounts", "sql", "erp_pg"),
                // The table is in the database of `erp_pg`.
                loaded(table, "accounts", "sql", "dw_pg"),
                loaded(table, "accounts", "flow", "dw_pg"),
                loaded(byStorage, "accounts", "sql", "dw_pg"),
            )

        for (text in outside) {
            val arrow = text.lines().single { it.startsWith("acc ->") }
            test("${text.lines().first()}, then ${text.lines()[2].substringAfter("target ")}, $arrow, is refused") {
                val error = theError(text)
                withClue(error.render()) {
                    error.id shouldBe TtrpDiagnosticId.MOV_005
                    error.location.line shouldBe text.lines().indexOf(arrow) + 3
                    error.message shouldContain "`${arrow.substringAfter("-> ")}`"
                }
            }
        }

        test("before a container on Polars a load passes, for the run says which file is missing") {
            errors(loaded(file, "accounts", "sql", "polars")).shouldBeEmpty()
            errors(loaded(table, "accounts", "flow", "polars")).shouldBeEmpty()
        }

        test("a step outside every container hands nothing to a container") {
            val steps = "acc = $file -> filter(amount > 0)\n\n${second("flow", "polars")}\n\n"
            val error = theError("${steps}acc -> second.accounts\nsecond.found -> display(found)")
            error.id shouldBe TtrpDiagnosticId.MOV_005
        }

        test("on a database an input that is called like the table is the table") {
            errors(loaded(table, "accounts", "sql", "erp_pg")).shouldBeEmpty()
            errors(loaded(table, "accounts", "flow", "erp_pg")).shouldBeEmpty()
            errors(loaded(byStorage, "accounts", "sql", "erp_pg")).shouldBeEmpty()
            // The entity `customer` is the table `customers`.
            val entity = loaded("load(customer)", "customers", "sql", "erp_pg")
            errors("import erp.er.*\n\n$entity").shouldBeEmpty()
        }

        test("a table that is called like a storage of the world is a table") {
            val text = "import erp.*\n\n" + loaded("load(stage)", "stage", "sql", "erp_pg")
            errors(text, namedLikeAStorage).shouldBeEmpty()
            // It has its own database, as every table.
            val other = errors("import erp.*\n\n" + loaded("load(stage)", "stage", "sql", "dw_pg"), namedLikeAStorage)
            withClue(other.joinToString("\n") { it.render() }) {
                other.map { it.id } shouldBe listOf(TtrpDiagnosticId.MOV_005)
                other.single().message shouldContain "the table is in the database of `erp_pg`"
            }
        }

        test("a bare text over a table that is called like a storage is planned") {
            val manifest =
                TtrpManifest(
                    world = "acme.worlds.dev",
                    bareTarget = "erp_pg",
                    defaultImports = listOf("erp.*"),
                    manifestDir = namedLikeAStorage.parent,
                )
            val found = TtrpPipeline(manifest, namedLikeAStorage).plan("SELECT region FROM stage\n", "bare.ttr.sql")
            withClue(found.diagnostics.joinToString("\n") { it.render() }) { found.ok shouldBe true }
        }

        test("a table that two databases have is read in either") {
            for (engine in listOf("erp_pg", "dw_pg")) {
                withClue(engine) { errors(loaded(table, "accounts", "sql", engine), twins).shouldBeEmpty() }
            }
        }

        test("every arrow that nobody serves is named") {
            val text =
                first("flow", "polars") +
                    "\n\ncontainer second(in t, in u, out found) target polars {\n    found = union(t, u)\n}\n\n" +
                    "first.part -> second.t\nfirst.part -> second.u\nsecond.found -> display(found)"
            errors(text).map { it.id }.toSet() shouldBe setOf(TtrpDiagnosticId.MOV_005)
            errors(text).map { it.location.line }.distinct().size shouldBe 2
        }

        test("an input that no arrow leads to is no way between two containers") {
            errors("${second("flow", "polars")}\n\nsecond.found -> display(found)").shouldBeEmpty()
        }

        /** What the plan warns of, as `line: message`; the check of a file says the same. */
        fun nobodyBrings(program: String): List<String> {
            val plan = plan(program)
            withClue(plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok shouldBe true }
            val told = plan.diagnostics.filter { it.id == TtrpDiagnosticId.MOV_007 }
            told.forEach { it.severity shouldBe Severity.WARNING }
            val report =
                TtrpPipeline(TtrpManifest(world = "acme.worlds.dev", manifestDir = alone.parent), alone)
                    .check("uses world \"acme.worlds.dev\"\n\n$program\n", "hand-over.ttrp")
            report.diagnostics.filter { it.id == TtrpDiagnosticId.MOV_007 } shouldBe told
            return told.map { "${it.location.line}:${it.location.column} ${it.message}" }
        }

        val shown = "second.found -> display(found)"

        test(
            "an input that no arrow leads to: on Polars the run ends with an error, and the plan says so at the input",
        ) {
            val told =
                "3:17 no arrow leads to `second.accounts`: nobody writes its rows, " +
                    "and the run on `polars` ends with an error"
            listOf("flow", "sql").forEach { nobodyBrings("${second(it, "polars")}\n\n$shown") shouldBe listOf(told) }
            // The script reads the input also where no step does.
            val unread =
                second("flow", "polars")
                    .replace("filter(accounts, region is not null)", "load(files.sales_2026, schema: sales_csv)")
            nobodyBrings("$unread\n\n$shown") shouldBe listOf(told)
        }

        test("an input that no arrow leads to: a database reads its own table, and the plan says so at the input") {
            val reads = "`erp_pg` reads its own table `accounts`"
            for ((form, then) in mapOf("flow" to reads, "sql" to "where the text reads it, $reads")) {
                nobodyBrings("${second(form, "erp_pg")}\n\n$shown") shouldBe
                    listOf("3:17 no arrow leads to `second.accounts`: $then")
            }
        }

        test("an input of a database that no arrow leads to and no step reads") {
            val text = first("flow", "erp_pg").replace("(out part)", "(in accounts, out part)")
            nobodyBrings("$text\n\nfirst.part -> display(part)").shouldBeEmpty()
        }

        test("a table that is loaded outside before Polars, and one that is loaded inside") {
            val nobody =
                "nobody writes the rows of `erp.accounts` into a file, and the run on `polars` ends with an error"
            nobodyBrings("${second("flow", "polars")}\n\nload(erp.accounts) -> second.accounts\n$shown") shouldBe
                listOf("7:22 `second.accounts`: $nobody")
            val inside =
                second("flow", "polars")
                    .replace("in accounts, ", "")
                    .replace("filter(accounts", "filter(load(erp.accounts)")
            nobodyBrings("$inside\n\n$shown") shouldBe listOf("4:19 $nobody")
            // A `schema:` makes no file of a table, also where a storage of files has one of that name.
            val typed = "load(erp.accounts, schema: sales_csv)"
            nobodyBrings("${second("flow", "polars")}\n\n$typed -> second.accounts\n$shown") shouldBe
                listOf("7:41 `second.accounts`: $nobody")
            nobodyBrings("${inside.replace("load(erp.accounts)", typed)}\n\n$shown") shouldBe listOf("4:19 $nobody")
        }

        test("a file whose columns stand in the program, and not in the world") {
            val columns = "{ customer: string, region: string, amount: float }"
            val told =
                "nobody reads the file `files.sales_2026`, for it has no `schema:` of the world, " +
                    "and the run on `polars` ends with an error"
            val own = first("flow", "polars").replace("sales_csv", "mine")
            nobodyBrings("def schema mine $columns\n$own\n\nfirst.part -> display(part)") shouldBe listOf("5:11 $told")
            val literal = first("flow", "polars").replace("sales_csv", columns)
            nobodyBrings("$literal\n\nfirst.part -> display(part)") shouldBe listOf("4:11 $told")
            // The advice under the warning is the one that helps a file.
            val advice =
                plan("$literal\n\nfirst.part -> display(part)").diagnostics.single { it.id == TtrpDiagnosticId.MOV_007 }
            advice.suggestedAlternative shouldBe
                "declare the columns of the file as a `def schema` of the storage `files` in the world, " +
                "and name it in `schema:`"
        }

        test("a file that is called like a schema of the world and does not name it") {
            val program =
                first("flow", "polars").replace("files.sales_2026, schema: sales_csv", "files.sales_csv") +
                    "\n\nfirst.part -> display(part)"
            nobodyBrings(program) shouldBe
                listOf(
                    "4:11 nobody reads the file `files.sales_csv`, for it has no `schema:` of the world, " +
                        "and the run on `polars` ends with an error",
                )
            val told = plan(program).diagnostics.single { it.id == TtrpDiagnosticId.MOV_007 }
            told.suggestedAlternative shouldBe "write `schema: sales_csv` behind the name of the file"
        }

        // The script makes no table of such a file, and the database would read its own of that name.
        test("a file that has no schema of its own storage is refused on a database, at its load") {
            val own = "def schema sales_csv { customer: string, region: string, amount: float }\n"
            val columns = "{ customer: string, region: string, amount: float }"
            val declare = { storage: String ->
                "declare the columns of the file as a `def schema` of the storage `$storage` in the world, " +
                    "and name it in `schema:`"
            }
            // The storage `files` has a `sales_csv`, and `stage` has no schema.
            val files =
                mapOf(
                    "stage.kept, schema: sales_csv" to declare("stage"),
                    "files.sales_2026, schema: $columns" to declare("files"),
                    "files.sales_csv" to "write `schema: sales_csv` behind the name of the file",
                )
            for ((file, advice) in files) {
                val filtered = "raw = load($file)\n    part = filter(raw, region is not null)"
                for (steps in listOf(filtered, "part = load($file)")) {
                    val text =
                        "${own}container first(out part) target erp_pg {\n    $steps\n}\nfirst.part -> display(part)"
                    withClue(text) {
                        val error = theError(text)
                        error.id shouldBe TtrpDiagnosticId.MOV_005
                        "${error.location.line}:${error.location.column}" shouldBe "5:${4 + steps.indexOf("load")}"
                        error.message shouldBe
                            "`erp_pg` cannot read the file `${file.substringBefore(',')}`: " +
                            "it has no `schema:` of the world"
                        error.suggestedAlternative shouldBe advice
                    }
                }
            }
            // Nobody reads it, so nothing is lost; and a table is no file.
            val unread = first("flow", "erp_pg").replace("{\n", "{\n    x = load(stage.kept, schema: sales_csv)\n")
            errors("$own$unread\n\nfirst.part -> display(part)").shouldBeEmpty()
            val table = "container first(out part) target erp_pg {\n    part = load(erp.accounts, schema: accounts)\n}"
            errors("$table\nfirst.part -> display(part)").shouldBeEmpty()
        }

        // The check would take the program's columns, and the run those of the storage.
        test("a schema of the program that differs from the one of the file's storage is refused at the load") {
            val file = "load(files.sales_2026, schema: sales_csv)"
            val outside = { engine: String -> "${second("flow", engine)}\n\n$file -> second.accounts\n$shown" }
            val inside = { engine: String -> "${first("flow", engine)}\n\nfirst.part -> display(part)" }
            val programs = mapOf(outside("polars") to "8:0", inside("polars") to "5:11", inside("erp_pg") to "5:11")
            val others =
                listOf(
                    "{ customer: int, region: string, amount: float }",
                    "{ region: string, customer: string, amount: float }",
                    "{ customer: string, region: string, amount: float, note: string }",
                )
            for (columns in others) {
                for ((program, place) in programs) {
                    withClue("$columns\n$program") {
                        val error = theError("def schema sales_csv $columns\n$program")
                        error.id shouldBe TtrpDiagnosticId.SCH_004
                        "${error.location.line}:${error.location.column}" shouldBe place
                        error.message shouldBe
                            "`sales_csv` is a schema of the program and, with other columns, one of the storage " +
                            "`files`: the run would read `files.sales_2026` by those of the storage"
                    }
                }
            }
        }

        test("a schema of the program that is equal to the one of the file's storage is nothing to say") {
            for (columns in listOf("{ customer: string, region: text, amount: float }")) {
                for (engine in listOf("polars", "erp_pg")) {
                    val program = "${first("flow", engine)}\n\nfirst.part -> display(part)"
                    nobodyBrings("def schema sales_csv $columns\n$program").shouldBeEmpty()
                }
            }
        }

        test("rows that somebody brings get no warning") {
            works.forEach { (from, to) -> nobodyBrings(program(from, to)).shouldBeEmpty() }
            // The script reads the file itself, inside and outside; the database has the table.
            val file = "load(files.sales_2026, schema: sales_csv)"
            nobodyBrings("${first("flow", "polars")}\n\nfirst.part -> display(part)").shouldBeEmpty()
            nobodyBrings("${second("flow", "polars")}\n\n$file -> second.accounts\n$shown").shouldBeEmpty()
            nobodyBrings("${second("flow", "erp_pg")}\n\nload(erp.accounts) -> second.accounts\n$shown").shouldBeEmpty()
        }

        test("two containers, and two inputs of one, whose names differ in case alone are one file on many computers") {
            val text = "${first("flow", "polars")}\n\n${first("flow", "polars").replace("first", "First")}"
            val error = theError("$text\n\nfirst.part -> display(part)")
            error.id shouldBe TtrpDiagnosticId.CTL_007
            error.location.line shouldBe 8
            error.message shouldBe
                "a container is called `First` and another `first`: on many computers the files of both are one"
            val inputs =
                theError("${second("flow", "polars").replace("in accounts", "in accounts, in Accounts")}\n\n$shown")
            inputs.id shouldBe TtrpDiagnosticId.CTL_007
            "${inputs.location.line}:${inputs.location.column}" shouldBe "3:30"
            inputs.message shouldBe
                "`second` has an input `Accounts` and an input `accounts`: on many computers the files of both are one"
        }

        /** The shared project whose `modeler.toml` says in which [schema] of the database the tables are. */
        fun withSchema(schema: String): Path =
            project(twin = false).also {
                val binding = "[schemas.dbo]\ndb-schema = \"$schema\"\ndialect = \"postgres\"\n"
                Files.writeString(it.resolveSibling("modeler.toml"), binding)
            }

        /** What the plan says of tables that are read by their name alone; the check of a file says the same. */
        fun nameAlone(
            program: String,
            models: Path = alone,
        ): List<String> {
            val plan = plan(program, models)
            withClue(plan.diagnostics.joinToString("\n") { it.render() }) { plan.ok shouldBe true }
            val told = plan.diagnostics.filter { it.id == TtrpDiagnosticId.MOV_008 }
            told.forEach { it.severity shouldBe Severity.WARNING }
            val report =
                TtrpPipeline(TtrpManifest(world = "acme.worlds.dev", manifestDir = models.parent), models)
                    .check("uses world \"acme.worlds.dev\"\n\n$program\n", "hand-over.ttrp")
            report.diagnostics.filter { it.id == TtrpDiagnosticId.MOV_008 } shouldBe told
            return told.map { "${it.location.line}:${it.location.column} ${it.message} | ${it.suggestedAlternative}" }
        }

        val before = "load(erp.accounts) -> second.accounts\nsecond.found -> display(found)"
        val handed =
            "container first(out part) target erp_pg {\n    part = load(erp.accounts)\n}\nfirst.part -> display(part)"

        test("a table without a schema is read by its name alone, and the plan says so once at its load") {
            val told =
                "`erp_pg` reads `erp.accounts` as `accounts`, the first table of this name on its search path | " +
                    "write `db-schema` under `[schemas.dbo]` in `modeler.toml`"
            nameAlone("${second("flow", "erp_pg")}\n\n$before") shouldBe listOf("7:0 $told")
            nameAlone(handed) shouldBe listOf("4:11 $told")
            val twice =
                "raw = load(erp.accounts)\n${second("flow", "erp_pg")}\n" +
                    second("flow", "erp_pg").replace("second", "third") +
                    "\nraw -> second.accounts\nraw -> third.accounts\n" +
                    "second.found -> display(a)\nthird.found -> display(b)"
            nameAlone(twice) shouldBe listOf("3:6 $told")
            // Inside, where a step reads it, and once if it is handed on too.
            val limited =
                "container first(out part) target erp_pg {\n    a = load(erp.accounts)\n    part = limit(a, 1)\n}"
            nameAlone("$limited\nfirst.part -> display(part)") shouldBe listOf("4:8 $told")
            val both = limited.replace("out part", "out part, out all").replace("\n}", "\n    all = a\n}")
            nameAlone("$both\nfirst.part -> display(part)\nfirst.all -> display(all)") shouldBe listOf("4:8 $told")
            // A container on Polars reads no table.
            nameAlone("${second("flow", "polars")}\n\n$before").shouldBeEmpty()
        }

        test("a table with a schema is read from there, and the plan says nothing") {
            val models = withSchema("sales")
            nameAlone("${second("flow", "erp_pg")}\n\n$before", models).shouldBeEmpty()
            nameAlone(handed, models).shouldBeEmpty()
            val limited = handed.replace("part = load(erp.accounts)", "a = load(erp.accounts)\n    part = limit(a, 1)")
            nameAlone(limited, models).shouldBeEmpty()
        }

        test("an SQL text that reads a loaded table without its schema is told so") {
            val text = "${second("sql", "erp_pg")}\n\n$before"
            val reads = "the text of `second` reads `accounts` by its name alone, and the model has it in the schema"
            // The check lets a text name a table by its package, so that is a way where the schema is called like it.
            nameAlone(text, withSchema("erp")).single() shouldContain "$reads `erp` | write `erp.accounts` in the text"
            nameAlone(text, withSchema("sales")).single() shouldContain "$reads `sales` | put the schema"
            nameAlone(text).shouldBeEmpty()
            val full = text.replace("from accounts", "from erp.accounts")
            full shouldContain "from erp.accounts"
            nameAlone(full, withSchema("erp")).shouldBeEmpty()
        }

        test("two containers of one name are refused at the second") {
            val twice = first("flow", "polars")
            val text = "$twice\n\n$twice\n\nfirst.part -> display(part)"
            val error = theError(text)
            withClue(error.render()) {
                error.id shouldBe TtrpDiagnosticId.CTL_007
                error.location.line shouldBe text.lines().lastIndexOf(twice.lines().first()) + 3
                error.message shouldContain "`first`"
            }
        }

        test("a container that writes its rows itself needs no transfer, and still runs first") {
            val exec = plan(program("flow" to "erp_pg", "flow" to "polars")).exec!!
            exec.transfers.shouldBeEmpty()
            val names = exec.islands.associate { it.id to it.name }
            exec.waves.map { wave -> wave.map { names[it] ?: it } } shouldBe listOf(listOf("first"), listOf("second"))
        }

        test("an SQL text is read by a transfer, one for each input that it feeds") {
            val text =
                "${first("sql", "erp_pg")}\n\n${second("flow", "polars")}\n\n" +
                    second("flow", "polars").replace("second", "third") +
                    "\n\nfirst.part -> second.accounts\nfirst.part -> third.accounts\n" +
                    "second.found -> display(a)\nthird.found -> display(b)"
            errors(text).shouldBeEmpty()
            plan(text).exec!!.transfers.size shouldBe 2
        }

        /** Each transfer of [text] as the plan has it: where it leads to, its script, and what that writes besides. */
        fun steps(text: String): List<String> {
            errors(text).shouldBeEmpty()
            val made = plan(text)
            val exec = made.exec!!
            val names = exec.islands.associate { it.id to it.name }
            val scripts = exec.transfers.map { it.with ?: it.id }.distinct()
            // A wave has a script once, and no step without one of its own.
            exec.waves.flatten().filter { it !in names } shouldBe scripts
            return exec.transfers.map { step ->
                val sinks = step.sinks.map { HandOver.called(made.graph!!.nodes.getValue(it)) }
                "${names[step.toIsland]} ${scripts.indexOf(step.with ?: step.id)} $sinks"
            }
        }

        test("the rows of an SQL text on a database are asked for once, however many take them") {
            val text = first("sql", "erp_pg")
            val next = "${second("flow", "polars")}\n\n${second("flow", "polars").replace("second", "third")}"
            val arrows = "first.part -> second.accounts\nfirst.part -> third.accounts"
            val shown = "second.found -> display(a)\nthird.found -> display(b)"
            val results = "first.part -> display(shown)\nfirst.part -> store(files.kept)"

            steps("$text\n\n$next\n\n$arrows\n$shown") shouldBe listOf("second 0 []", "third 0 []")
            steps("$text\n\n$next\n\n$arrows\n$shown\n$results") shouldBe
                listOf("second 0 [display(shown), store(files.kept)]", "third 0 []")
            steps("$text\n\n$results") shouldBe listOf("null 0 [display(shown), store(files.kept)]")
        }

        // The text runs a second time for its results, so it must not do more than read.
        for (changing in listOf(
            "with gone as (delete from erp.accounts returning region) select region from gone",
            "with more as (insert into erp.accounts (region) values ('x') returning region) select region from more",
            "with other as (update erp.accounts set region = 'x' returning region) select region from other",
            "call erp.close_all()",
        )) {
            test("an SQL text that changes the database is refused at its line: ${changing.substringBefore(" erp.")}") {
                val text = "container first(out part) target erp_pg ${q}sql\n    $changing\n$q"
                val found = errors("$text\n\nfirst.part -> display(shown)")
                withClue(found.joinToString("\n") { it.render() }) {
                    found.map { it.location.line }.distinct() shouldBe listOf(4)
                }
            }
        }

        test("a flow form on a database writes its results itself") {
            steps("${first("flow", "erp_pg")}\n\nfirst.part -> display(shown)\nfirst.part -> store(files.kept)")
                .shouldBeEmpty()
        }

        test("a display beside a container on the same database gets a step of its own") {
            steps(program("sql" to "erp_pg", "flow" to "erp_pg") + "\nfirst.part -> display(shown)") shouldBe
                listOf("null 0 [display(shown)]")
        }

        // A function that the text `close` calls can change the table that the rows of `first` are read from.
        test("what comes after an SQL text comes after everybody who asks for its rows again") {
            fun then(name: String) = "container $name(out n) target erp_pg ${q}sql\n    select 1 as n\n$q"

            /** Who runs in which wave after `first`; a script by the container whose rows it asks for. */
            fun waves(
                next: String,
                arrows: String,
            ): List<Set<String>> {
                val texts = listOf(first("sql", "erp_pg"), then("close"), then("last"), second("flow", next))
                val controls = "close after first\nlast after close\nsecond.found -> display(found)"
                val exec = plan((texts + "$controls\n$arrows").joinToString("\n\n")).exec!!
                val names =
                    exec.islands.associate { it.id to it.name } +
                        exec.transfers.associate { step ->
                            step.id to "rows of ${exec.islands.first { it.id == step.fromIsland }.name}"
                        }
                return exec.waves.map { wave -> wave.map { names.getValue(it) }.toSet() }.drop(1)
            }
            waves("polars", "first.part -> display(shown)\nfirst.part -> store(files.kept)") shouldBe
                listOf(setOf("rows of first"), setOf("close"), setOf("last"))
            waves("polars", "first.part -> second.accounts") shouldBe
                listOf(setOf("rows of first"), setOf("close", "second"), setOf("last"))
            waves("erp_pg", "first.part -> second.accounts") shouldBe
                listOf(setOf("second"), setOf("close"), setOf("last"))
            // What the program says itself stays.
            waves("erp_pg", "first.part -> second.accounts\nsecond after close") shouldBe
                listOf(setOf("close"), setOf("last", "second"))
            waves("erp_pg", "first.part -> second.accounts\nsecond with close") shouldBe
                listOf(setOf("close", "second"), setOf("last"))
        }

        fun explained(program: String): String {
            val manifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = alone.parent)
            val text = "uses world \"acme.worlds.dev\"\n\n$program\n"
            return TtrpPipeline(manifest, alone).explain(text, "hand-over.ttrp").text
        }

        test("the explanation names the display and the store that a script of their own writes") {
            val text = "${first("sql", "erp_pg")}\n\nfirst.part -> display(shown)\nfirst.part -> store(files.kept)"
            val said = explained(text)
            said shouldContain "first -> display(shown)"
            said shouldContain "first -> store(files.kept)"
            said shouldContain "transfer first→display(shown)+store(files.kept)"
        }

        test("the explanation names the hand-over, with and without a transfer") {
            fun movement(form: String) = explained(program(form to "erp_pg", "flow" to "polars"))
            movement("sql") shouldContain "first -> second  via=accounts"
            movement("flow") shouldContain "first -> second  via=accounts"
        }
    })
