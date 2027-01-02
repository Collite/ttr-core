// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import org.tatrman.ttr.metadata.fixtures.MetadataFixtures
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/** Programs whose containers hand rows to each other, over the accounts of `hero_seed.sql` and `sales_2026.csv`. */
object HandOverPrograms {
    private const val Q = "\"\"\""

    /** An SQL text on PostgreSQL: the accounts 1, 2 and 3 are active, 4 is closed. */
    fun accounts(
        name: String,
        status: String,
    ) = """
        container $name target erp_pg ${Q}sql
            select account_id, branch_code, region from erp.accounts where status = '$status'
        $Q
        """.trimIndent()

    fun onDatabase(
        name: String,
        sql: String,
    ) = "container $name target erp_pg ${Q}sql\n    $sql\n$Q"

    /** A flow form on PostgreSQL: six of the seven sales have an amount above zero. */
    fun sales(name: String) =
        """
        container $name(out part) target erp_pg {
            raw  = load(files.sales_2026, schema: sales_csv)
            part = filter(raw, amount > 0)
        }
        """.trimIndent()

    /** A container on Polars that shows [select] of its input `t`. */
    fun shows(
        name: String,
        select: String = "t.account_id FROM t",
    ) = """
        container $name(in t, out found) target polars ${Q}sql
            SELECT $select
        $Q
        """.trimIndent()

    /** Two containers whose inputs have one name and other rows. */
    val twoSources =
        listOf(
            accounts("active", "ACTIVE"),
            accounts("closed", "CLOSED"),
            shows("a"),
            shows("b"),
            "active -> a.t\nclosed -> b.t\na.found -> display(a)\nb.found -> display(b)",
        ).joinToString("\n\n")

    /** The rows of a container in the flow form are counted. */
    val flowForm =
        listOf(
            sales("first"),
            shows("second", "COUNT(*) AS n FROM t a"),
            "first.part -> second.t\nsecond.found -> display(second)",
        ).joinToString("\n\n")

    /** An SQL text and a flow form feed one container, and the flow form another one as well. */
    val bothForms =
        listOf(
            accounts("active", "ACTIVE"),
            sales("sold"),
            """
            container both(in t, in u, out found) target polars {
                j     = join(left: t, right: u, on: left.account_id = right.customer, type: inner)
                found = j -> select(account_id, amount)
            }
            """.trimIndent(),
            shows("numbered", "COUNT(*) AS n FROM t a"),
            "active -> both.t\nsold.part -> both.u\nsold.part -> numbered.t\n" +
                "both.found -> display(both)\nnumbered.found -> display(numbered)",
        ).joinToString("\n\n")

    /** One output feeds two inputs. */
    val oneSource =
        listOf(
            accounts("active", "ACTIVE"),
            shows("a"),
            shows("b"),
            "active -> a.t\nactive -> b.t\na.found -> display(a)\nb.found -> display(b)",
        ).joinToString("\n\n")

    /** A container hands its input on twice as it came, and filters it once. */
    val goesThrough =
        listOf(
            "container active target erp_pg ${Q}sql\n" +
                "    select account_id from erp.accounts where status = 'ACTIVE'\n$Q",
            "container few(in t, out all, out again, out one) target polars {\n" +
                "    all = t\n    t -> again\n    one = filter(t, account_id = \"1\")\n}",
            "active -> few.t\nfew.all -> display(all)\nfew.again -> display(again)\nfew.one -> display(one)",
        ).joinToString("\n\n")

    /** Whole numbers of 32 and of 16 bits: each fits into them, the sum, the fourfold and the square do not. */
    val wholeNumbers =
        listOf(
            onDatabase(
                "numbers",
                "select cast(account_id as int) as k, cast(account_id as int) * 500000000 as i, " +
                    "cast(20000 + cast(account_id as int) as smallint) as j from erp.accounts where status = 'ACTIVE'",
            ),
            shows("total", "SUM(t.i) AS s, MAX(t.i) AS m, COUNT(t.i) AS n FROM t"),
            shows("fourfold", "t.k, t.i * 4 AS f, t.j * t.j AS g FROM t"),
            "numbers -> total.t\nnumbers -> fourfold.t\n" +
                "total.found -> display(total)\nfourfold.found -> display(fourfold)",
        ).joinToString("\n\n")

    /** The fourfold, computed by the database. */
    val fourfoldOnDatabase =
        listOf(
            onDatabase("fourfold", "select cast(account_id as int) * 500000000 * 4 as f from erp.accounts"),
            "fourfold -> display(fourfold)",
        ).joinToString("\n\n")

    /** Decimals that PostgreSQL computes, so nobody knows their digits: a product, an average and [value]. */
    fun computed(value: String) =
        listOf(
            onDatabase(
                "money",
                "select 12.34 * 0.1234 as p, avg(1 / 3.0) as a, $value as v from erp.accounts where status = 'ACTIVE'",
            ),
            shows("found", "t.p, t.a, t.v FROM t"),
            "money -> found.t\nfound.found -> display(found)",
        ).joinToString("\n\n")

    /** Steps on PostgreSQL that make the number [made] of each `amount` and show `x`, which the step [last] can change. */
    fun computedInSteps(
        made: String,
        last: String = "x",
    ) = "container few(out found) target erp_pg {\n    s = load(files.sales_2026, schema: sales_csv)\n" +
        "    n = s -> calc { x = $made }\n    found = n -> calc { x = $last } -> select(x)\n}\n" +
        "few.found -> display(found)"

    /** One row with each of [values], as PostgreSQL gives it, handed to Polars. */
    fun handedOver(vararg values: String) =
        listOf(
            onDatabase("money", "select " + values.withIndex().joinToString(", ") { (i, v) -> "$v as v$i" }),
            shows("found", values.indices.joinToString(", ") { "t.v$it" } + " FROM t"),
            "money -> found.t\nfound.found -> display(found)",
        ).joinToString("\n\n")

    /** Decimals of a database: as texts, 9.00 is the greatest of these and 120.50 the smallest. */
    val decimals =
        listOf(
            onDatabase(
                "money",
                "select account_id, cast(case when account_id = '1' then 120.50 when account_id = '2' then 9.00 " +
                    "else 1500.25 end as decimal(12, 2)) as amount from erp.accounts where status = 'ACTIVE'",
            ),
            shows("ends", "MAX(t.amount) AS a, MIN(t.amount) AS b, SUM(t.amount) AS c FROM t"),
            shows("large", "t.account_id FROM t WHERE t.amount > 100"),
            "money -> ends.t\nmoney -> large.t\nends.found -> display(ends)\nlarge.found -> display(large)",
        ).joinToString("\n\n")

    /** The text finds its row only where the database reads the backslash as a plain sign. */
    val backslash =
        listOf(
            onDatabase(
                "own",
                "select account_id, 'C:\\new' as folder from erp.accounts where account_id = '1' and length('C:\\new') = 6",
            ),
            shows("next", "t.account_id, t.folder FROM t"),
            "own -> next.t\nnext.found -> display(next)",
        ).joinToString("\n\n")

    /** Steps whose casts reject, whose filter never does, and two readers of these rejected rows. */
    private fun steps(
        from: String,
        text: String,
    ) = "    k = $from -> calc { n = cast($text as int) }\n    j = filter(k, n > 0)\n" +
        "    odd = k.rejects -> filter(region <> \"x\")\n    none = j.rejects -> filter(region <> \"x\")\n"

    /** A container on Polars hands on an input called [input], beside steps that the script gives names to. */
    fun inputBesideSteps(input: String) =
        listOf(
            accounts("active", "ACTIVE"),
            accounts("closed", "CLOSED"),
            "container few(in t, in $input, out odd, out none, out mine) target polars {\n" +
                steps("t", "account_id") + "    mine = $input\n}",
            "active -> few.t\nclosed -> few.$input\n" +
                "few.odd -> display(odd)\nfew.none -> display(none)\nfew.mine -> display(mine)",
        ).joinToString("\n\n")

    /** A container on PostgreSQL reads the file [file] again, beside steps that the statement gives names to. */
    fun fileBesideSteps(file: String) =
        "container few(out odd, out none, out mine) target erp_pg {\n" +
            "    raw = load(files.$file, schema: sales_csv)\n" + steps("raw", "customer") +
            "    both = join(left: odd, right: none, on: left.customer = right.customer, type: left)\n" +
            "    good = join(left: raw, right: j, on: left.customer = right.customer, type: left)\n" +
            "    mine = join(left: good, right: both, on: left.customer = right.customer, type: left)\n}\n" +
            "few.odd -> display(odd)\nfew.none -> display(none)\nfew.mine -> display(mine)"

    /** Two containers store an output of one name; the second has an input that is called like it. */
    val twoStores =
        listOf(
            accounts("active", "ACTIVE"),
            """
            container left_part(out kept) target polars {
                raw  = load(files.sales_2026, schema: sales_csv)
                kept = filter(raw, region = "north")
            }
            """.trimIndent(),
            """
            container right_part(in t, out kept) target polars {
                kept = filter(t, region = "south")
            }
            """.trimIndent(),
            "active -> right_part.t\nleft_part.kept -> store(files.north)\nright_part.kept -> store(files.south)",
        ).joinToString("\n\n")

    /** A container on Polars loads a table of the database, which nobody hands over. Another one's input has its name. */
    val ownTable =
        listOf(
            accounts("active", "ACTIVE"),
            "container a(in accounts, out found) target polars {\n    found = filter(accounts, region = \"south\")\n}",
            "container b(in t, out found, out all) target polars {\n" +
                "    found = filter(t, region = \"south\")\n    all = load(erp.accounts)\n}",
            "active -> a.accounts\nactive -> b.t\na.found -> display(a)\nb.found -> display(b)\nb.all -> display(all)",
        ).joinToString("\n\n")

    /** A container in the flow form on PostgreSQL that reads a table, and no file. */
    val tableAlone =
        listOf(
            accounts("active", "ACTIVE"),
            "container a(in accounts, out found) target erp_pg {\n" +
                "    found = filter(accounts, region = \"south\")\n}",
            "active -> a.accounts\na.found -> display(a)",
        ).joinToString("\n\n")

    /** The project of the fixtures, each model of `erp` with the [change] to its text, by its name. */
    fun project(change: (String, String) -> String): Path {
        val from = MetadataFixtures.erpProjectRoot()
        val to = Files.createTempDirectory("ttrp-project")
        Files.walk(from).use { all ->
            all.sorted().filter { it != from }.forEach { Files.copy(it, to.resolve(from.relativize(it).toString())) }
        }
        for (name in listOf("db", "er", "binding")) {
            val model = to.resolve("models/erp/$name.ttrm")
            Files.writeString(model, change(name, Files.readString(model)))
        }
        return to
    }

    /** That project with its tables in the schema where `hero_seed.sql` makes `accounts`. */
    val seeded: Path by lazy {
        project { _, text -> text.replace("schema dbo", "schema erp").replace("db.dbo.", "db.erp.") }
    }

    /**
     * That project with the table `regions`. Its models call the schema `dbo`; in the database it is [schema], as
     * `modeler.toml` says; written as it stands there.
     */
    fun bound(schema: String): Path {
        val regions =
            "\ndef table regions {\n    columns: [\n        def column region { type: string },\n" +
                "        def column manager { type: string }\n    ]\n}\n"
        val to = project { name, text -> if (name == "db") text + regions else text }
        val manifest = to.resolve("modeler.toml")
        val binding = "\n[schemas.dbo]\ndatabase = \"ttrp\"\ndb-schema = \"$schema\"\ndialect = \"postgres\"\n"
        Files.writeString(manifest, Files.readString(manifest) + binding)
        return to
    }

    val inPublic: Path by lazy { bound("public") }

    /** The schema where `hero_seed.sql` makes `accounts`. */
    val inErp: Path by lazy { bound("erp") }

    /** A bare file with the SQL text [sql], for PostgreSQL. */
    fun bare(sql: String): BundleAssembler.BundleResult =
        BundleAssembler("1.0.0").build(
            source = "$sql\n",
            fileName = "bare.ttr.sql",
            pipelineManifest =
                TtrpManifest(
                    world = "acme.worlds.dev",
                    bareTarget = "erp_pg",
                    defaultImports = listOf("erp.*"),
                    manifestDir = seeded,
                ),
            modelsRoot = seeded.resolve("models"),
            outDir = Files.createTempDirectory("ttrp-bare"),
        )

    fun build(
        program: String,
        project: Path = MetadataFixtures.erpProjectRoot(),
    ): BundleAssembler.BundleResult {
        val built =
            BundleAssembler("1.0.0").build(
                source = "uses world \"acme.worlds.dev\"\n\n$program\n",
                fileName = "hand-over.ttrp",
                pipelineManifest = TtrpManifest(world = "acme.worlds.dev", manifestDir = project),
                modelsRoot = project.resolve("models"),
                outDir = Files.createTempDirectory("ttrp-hand-over"),
            )
        val files = Files.createDirectories(built.dir.resolve("files"))
        for (name in Regex("files\\.(\\w+), schema").findAll(program).map { it.groupValues[1] } + "sales_2026") {
            Files.copy(
                Paths.get("src/test/resources/fixtures/sales_2026.csv"),
                files.resolve("$name.csv"),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        return built
    }

    /** The files of `staging/` that the scripts of the bundle [dir] write and read, each with its script. */
    class Staged(
        dir: Path,
    ) {
        val scripts: Map<String, String> =
            listOf("islands", "transfers")
                .flatMap { folder ->
                    Files.list(dir.resolve(folder)).use { files -> files.sorted().toList() }
                }.associate { "${it.fileName}" to Files.readString(it) }

        private fun named(pattern: Regex): List<Pair<String, String>> =
            scripts.flatMap { (script, text) -> pattern.findAll(text).map { script to it.groupValues[1] } }

        /** `write_ipc("staging/…")` of Polars, `_write_ipc(…, "staging/…")` of a script on PostgreSQL. */
        val written = named(Regex("write_ipc\\((?:[^\\n]*, )?\"(staging/[^\"]+)\""))
        val read = named(Regex("read_ipc\\(\"(staging/[^\"]+)\""))
    }
}
