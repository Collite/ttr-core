// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.dialect.bare.BareFixtures
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * A database gets a program's SQL text as it is written. Where it has a word of its own and the check reads a name, or
 * the other way round, the text is refused at its place. A Polars script and a recipe's statement are made from our
 * reading, so there the same text goes on.
 */
class DatabaseReadingSpec :
    StringSpec({
        val q = "\"\"\""
        val displayRoot =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .flatMap { sequenceOf(it.resolve(DISPLAY), it.resolve("packages/kotlin/ttrp-frontend/$DISPLAY")) }
                .first { Files.isDirectory(it) }

        fun program(
            sql: String,
            target: String,
            head: String = "",
            ports: String = "",
        ) = "${head}container own$ports target $target ${q}sql\n$sql\n$q\nown -> display(shown)\n"

        /** Each error of [source] as its id and the text at its place. */
        fun refused(
            source: String,
            checker: TtrpChecker = ResolutionFixtures.checker(),
        ): List<Pair<String, String>> =
            checker.check(source, "words.ttrp").errors.map {
                it.id.id to source.substring(it.location.offsetStart, it.location.offsetEnd)
            }

        fun onPostgres(sql: String) = refused(program(sql, "erp_pg"))

        fun onPolars(sql: String) = refused(program(sql, "polars"))

        fun onSqlServer(sql: String) =
            refused(
                program(sql, "erp"),
                TtrpChecker(
                    TtrpManifest(world = "shop.worlds.host", manifestDir = displayRoot),
                ),
                // That world has other tables.
            ).filter { it.first.startsWith("TTRP-SQL") }

        val values =
            listOf(
                "current_catalog",
                "current_date",
                "current_role",
                "current_schema",
                "current_time",
                "current_timestamp",
                "current_user",
                "localtime",
                "localtimestamp",
                "session_user",
                "system_user",
                "user",
            )
        for (word in values) {
            "a value of PostgreSQL: $word" {
                onPostgres("SELECT account_id, $word AS x FROM erp.accounts") shouldContainExactly
                    listOf("TTRP-SQL-028" to word)
                onPostgres("SELECT account_id FROM erp.accounts WHERE region = lower(${word.uppercase()})") shouldBe
                    listOf("TTRP-SQL-028" to word.uppercase())
            }

            "a table of one row with this value: $word" {
                for (sql in listOf(
                    "SELECT count(*) AS n FROM $word",
                    "SELECT count(*) AS n FROM $word x",
                    "SELECT count(*) AS n FROM erp.accounts a JOIN $word ON 1 = 1",
                    "WITH \"$word\" AS (SELECT region FROM erp.accounts) SELECT count(*) AS n FROM $word",
                )) {
                    onPostgres(sql) shouldContainExactly listOf("TTRP-SQL-028" to word)
                    onPolars(sql).filter { it.first == "TTRP-SQL-028" }.shouldBeEmpty()
                }
                onPostgres(
                    "WITH \"$word\" AS (SELECT region FROM erp.accounts) SELECT count(*) AS n FROM \"$word\"",
                ).shouldBeEmpty()
            }

            "a name that PostgreSQL reads as one: $word" {
                for (sql in listOf(
                    "SELECT \"$word\" FROM erp.accounts",
                    "SELECT a.$word FROM erp.accounts a",
                    "SELECT region AS $word FROM erp.accounts",
                    "SELECT region, '$word' AS x FROM erp.accounts -- $word",
                )) {
                    onPostgres(sql).shouldBeEmpty()
                }
            }

            "elsewhere a column: $word" {
                val sql = "SELECT $word FROM erp.accounts"
                onPolars(sql).shouldBeEmpty()
                onSqlServer(sql).shouldBeEmpty()
            }
        }

        "a sort by such a word is refused too, also where the SELECT gives this name" {
            onPostgres("SELECT region AS user FROM erp.accounts ORDER BY user") shouldContainExactly
                listOf("TTRP-SQL-028" to "user")
        }

        "a call keeps its name" {
            onPostgres("SELECT current_schema() AS s, CAST(now() AS date) AS d FROM erp.accounts").shouldBeEmpty()
        }

        "`only` before a table" {
            onPostgres("SELECT account_id FROM only accounts") shouldContainExactly listOf("TTRP-SQL-029" to "only")
            onPostgres(
                "SELECT a.account_id FROM erp.accounts a JOIN ONLY customers ON customers.id = a.account_id",
            ) shouldContainExactly listOf("TTRP-SQL-029" to "ONLY")
        }

        "`only` as a name" {
            onPostgres("SELECT account_id FROM \"only\" a").shouldBeEmpty()
            onPostgres("SELECT a.only, region AS only FROM erp.accounts a").shouldBeEmpty()
            onPostgres("SELECT account_id FROM only_these o").shouldBeEmpty()
        }

        for (word in listOf("isnull", "NOTNULL")) {
            "a condition of PostgreSQL behind a value: $word" {
                onPostgres("SELECT account_id, region $word FROM erp.accounts") shouldContainExactly
                    listOf("TTRP-SQL-030" to word)
                for (name in listOf("AS $word", "\"$word\"", "IS NULL")) {
                    onPostgres("SELECT account_id, region $name FROM erp.accounts").shouldBeEmpty()
                }
                onPolars("SELECT region $word FROM erp.accounts").shouldBeEmpty()
                onSqlServer("SELECT region $word FROM erp.accounts").shouldBeEmpty()
            }
        }

        val rows =
            listOf(
                "SELECT a FROM erp.accounts a" to "a",
                "SELECT accounts FROM erp.accounts" to "accounts",
                "SELECT A FROM erp.accounts a" to "A",
                "SELECT \"a\" FROM erp.accounts A" to "\"a\"",
                "SELECT a.region FROM erp.accounts a WHERE a = 'x'" to "a",
                "SELECT CAST(a AS text) AS t FROM erp.accounts a" to "a",
                "SELECT a.region FROM erp.accounts a LEFT JOIN erp.customers b ON b.id = a.account_id WHERE b IS NULL"
                    to "b",
                "SELECT a.region FROM erp.accounts a JOIN erp.customers b ON a = b.id" to "a",
                "WITH c AS (SELECT region FROM erp.accounts) SELECT c FROM c" to "c",
                "WITH c AS (SELECT * FROM erp.accounts) SELECT c FROM c" to "c",
                "WITH c AS (SELECT x.* FROM erp.accounts x), d AS (SELECT * FROM c) SELECT d FROM d" to "d",
                "SELECT region FROM erp.accounts UNION SELECT b FROM erp.customers b" to "b",
                "SELECT region FROM erp.accounts WHERE region IN (SELECT b FROM erp.customers b)" to "b",
                "SELECT region FROM erp.accounts a WHERE region IN (SELECT id FROM erp.customers WHERE id = a)" to "a",
                // These give back or write out what they get.
                "SELECT max(a) AS m FROM erp.accounts a" to "a",
                "SELECT lower(coalesce(a.region, 'x')), concat(a, 'x') AS m FROM erp.accounts a" to "a",
                "SELECT format('%s', a) AS m FROM erp.accounts a" to "a",
                "SELECT quote_literal(a) AS m FROM erp.accounts a" to "a",
                "SELECT quote_nullable(a) AS m FROM erp.accounts a" to "a",
                "SELECT array_agg(a) AS m FROM erp.accounts a" to "a",
                // A name in quotes keeps its capitals, so these are two names.
                "WITH \"A\" AS (SELECT region AS a FROM erp.accounts) SELECT \"A\" FROM \"A\"" to "\"A\"",
                "WITH region AS (SELECT region AS \"Region\" FROM erp.accounts) SELECT region FROM region" to "region",
                "SELECT region AS \"A\" FROM erp.accounts a ORDER BY a" to "a",
            )
        for ((sql, name) in rows) {
            "a whole row: $sql" {
                onPostgres(sql) shouldContainExactly listOf("TTRP-SQL-031" to name)
            }
        }

        // A column without AS has the name that PostgreSQL gives it, and no other word of its expression.
        fun named(
            name: String,
            expr: String,
        ) = "WITH $name AS (SELECT $expr FROM erp.accounts) SELECT $name FROM $name"

        for ((name, expr) in listOf(
            "region" to "lower(region)",
            "account_id" to "sum(account_id)",
            "account_id" to "account_id * 2",
            "account_id" to "-account_id",
            "region" to "region IS NULL",
            "region" to "coalesce(region, 'none')",
            "region" to "nullif(region, 'none')",
            "status" to "CASE WHEN status = 'A' THEN 'x' ELSE 'y' END",
            "status" to "CASE WHEN region = 'x' THEN status END",
            "region" to "CAST(lower(region) AS text)",
            "account_id" to "CAST(account_id * 2 AS integer)",
            "integer" to "CAST(account_id * 2 AS integer)",
            "text" to "CAST(region AS text)",
            "trim" to "trim(region)",
        )) {
            "a whole row, for no column has this name: $name of $expr" {
                onPostgres(named(name, expr)) shouldContainExactly listOf("TTRP-SQL-031" to name)
            }
        }

        for ((name, expr) in listOf(
            "region" to "((region))",
            "region" to "CAST(region AS text)",
            "region" to "CAST(CAST(region AS text) AS varchar(3))",
            "status" to "CASE WHEN region = 'x' THEN region ELSE status END",
            "status" to "CAST(CASE WHEN region = 'x' THEN 'y' ELSE (status) END AS text)",
            "lower" to "CASE WHEN region = 'x' THEN 'y' ELSE lower(status) END",
            "lower" to "CAST(lower(region) AS text)",
            "coalesce" to "coalesce(region, 'none')",
            "count" to "count(*)",
            "btrim" to "trim(region)",
            "int4" to "CAST(account_id * 2 AS integer)",
            "numeric" to "CAST(account_id * 2 AS decimal(10, 2))",
            "float4" to "CAST(account_id * 2 AS float(24))",
            "float8" to "CAST(account_id * 2 AS float)",
            "text" to "CAST(CASE WHEN region = 'x' THEN 1 ELSE 2 END AS text)",
        )) {
            "no whole row, for a column without AS has this name: $name of $expr" {
                onPostgres(named(name, expr)).shouldBeEmpty()
            }
        }

        val columns =
            listOf(
                "SELECT region FROM erp.accounts region",
                "SELECT region AS a FROM erp.accounts a ORDER BY (a)",
                "SELECT region AS a, count(*) AS n FROM erp.accounts a GROUP BY ((a))",
                "WITH \"A\" AS (SELECT region AS \"A\" FROM erp.accounts) SELECT \"A\" FROM \"A\"",
                "SELECT count(a) AS n FROM erp.accounts a",
                "SELECT row_to_json(a) AS j FROM erp.accounts a",
                "SELECT md5(CAST(a AS text)) AS j FROM erp.accounts a",
                "SELECT count(coalesce(a, a)) AS n FROM erp.accounts a",
                "SELECT a.* FROM erp.accounts a",
                "SELECT region AS a FROM erp.accounts a ORDER BY a",
                "SELECT region AS a, count(*) AS n FROM erp.accounts a GROUP BY a",
                "WITH region AS (SELECT region FROM erp.accounts) SELECT region FROM region",
                "WITH region AS (SELECT * FROM erp.accounts) SELECT region FROM region",
                "WITH c AS (SELECT region AS c FROM erp.accounts) SELECT c FROM c",
                "WITH c AS (SELECT region AS c FROM erp.accounts UNION SELECT status FROM erp.accounts) SELECT c FROM c",
                "SELECT a.region FROM erp.accounts a JOIN erp.customers region ON region = region.id",
                "SELECT x.region FROM erp.accounts x WHERE x.region IN (SELECT status FROM erp.customers status)",
                // PostgreSQL names the column of a call after the function.
                "WITH lower AS (SELECT lower(region) FROM erp.accounts) SELECT lower FROM lower",
                // Nobody here knows the columns of these.
                "SELECT a FROM erp.nowhere a",
                "SELECT a FROM erp.accounts x JOIN erp.nowhere a ON a.id = x.account_id",
            )
        for (sql in columns) {
            "no whole row: $sql" {
                onPostgres(sql).filter { it.first == "TTRP-SQL-031" }.shouldBeEmpty()
            }
        }

        "a whole row of an input is refused where the program says its columns" {
            val head = "all = load(erp.accounts)\n"
            val wired = "all -> own.o\n"

            fun said(sql: String) =
                refused(program(sql, "erp_pg", head, "(in o)") + wired).filter { it.first == "TTRP-SQL-031" }
            said("SELECT a FROM o a") shouldContainExactly listOf("TTRP-SQL-031" to "a")
            said("SELECT region FROM o region").shouldBeEmpty()
            val renamed = "all = load(erp.accounts) -> select(account_id, o = region)\n"
            refused(program("SELECT o FROM o", "erp_pg", renamed, "(in o)") + wired).shouldBeEmpty()
            refused(program("SELECT a FROM o a", "erp_pg", ports = "(in o)")).shouldBeEmpty()
        }

        "an input has the columns that an SQL text before it names" {
            val head = "container first(out rows) target erp_pg ${q}sql\nSELECT region AS o FROM erp.accounts\n$q\n"
            val wired = "first.rows -> own.o\n"
            refused(program("SELECT o FROM o", "erp_pg", head, "(in o)") + wired).shouldBeEmpty()
        }

        "elsewhere a column: the name of a table" {
            val sql = "SELECT a FROM erp.accounts a"
            onPolars(sql).shouldBeEmpty()
            onSqlServer(sql).shouldBeEmpty()
        }

        "a parameter that the program does not declare" {
            val sql = "SELECT account_id FROM erp.accounts WHERE region = :wanted"
            onPostgres(sql) shouldContainExactly listOf("TTRP-SQL-032" to ":wanted")
            onSqlServer(sql) shouldContainExactly listOf("TTRP-SQL-032" to ":wanted")
            refused(program(sql, "erp_pg", "param wanted: string = \"north\"\n")).shouldBeEmpty()
            refused(program(sql, "erp_pg", "param other: string = \"north\"\n")) shouldContainExactly
                listOf("TTRP-SQL-032" to ":wanted")
            onPostgres("SELECT account_id FROM erp.accounts WHERE region = ':wanted' -- :wanted").shouldBeEmpty()
        }

        "a minus right behind `!=`" {
            val sql = "SELECT account_id FROM erp.accounts WHERE account_id !=-1"
            onPostgres(sql) shouldContainExactly listOf("TTRP-SQL-033" to "!=-")
            onPostgres(sql.replace("!=-1", "!=-account_id")) shouldContainExactly listOf("TTRP-SQL-033" to "!=-")
            for (free in listOf("!= -1", "<>-1", "!=--\n1", "!=/**/-1", "=-1")) {
                onPostgres(sql.replace("!=-1", free)).shouldBeEmpty()
            }
            onPolars(sql).shouldBeEmpty()
            onSqlServer(sql).shouldBeEmpty()
        }

        for (word in listOf("rollup", "CUBE")) {
            "subtotals of a grouping: $word" {
                val sql = "SELECT region, count(*) AS n FROM erp.accounts GROUP BY $word(region, status)"
                onPostgres(sql) shouldContainExactly listOf("TTRP-SQL-034" to "$word(region, status)")
                onSqlServer(sql) shouldContainExactly listOf("TTRP-SQL-034" to "$word(region, status)")
                onPolars(sql).map { it.first } shouldContainExactly listOf("TTRP-SQL-016", "TTRP-SQL-023")
                onPostgres("SELECT $word(account_id) AS c FROM erp.accounts").shouldBeEmpty()
                // In brackets PostgreSQL looks for a function of this name.
                onPostgres("SELECT count(*) AS n FROM erp.accounts GROUP BY ($word(region))").shouldBeEmpty()
                onPostgres("SELECT count(*) AS n FROM erp.accounts GROUP BY a.$word".replace("a.", "accounts."))
                    .shouldBeEmpty()
            }
        }

        "each place of a text is said" {
            onPostgres("SELECT user, region isnull FROM erp.accounts WHERE region = :x") shouldContainExactly
                listOf("TTRP-SQL-028" to "user", "TTRP-SQL-030" to "isnull", "TTRP-SQL-032" to ":x")
        }

        "in a bare file the place is the file's" {
            val source = "SELECT account_id,\n  user AS who\nFROM accounts a WHERE a = 'x'\n"
            val found =
                TtrpChecker(BareFixtures.manifest(), ResolutionFixtures.modelsRoot())
                    .check(source, "who.ttr.sql")
                    .errors
            found.map { it.id.id } shouldContainExactly listOf("TTRP-SQL-028", "TTRP-SQL-031")
            found.map { it.location.line to it.location.column } shouldContainExactly listOf(2 to 2, 3 to 22)
            found.map { source.substring(it.location.offsetStart, it.location.offsetEnd) } shouldContainExactly
                listOf("user", "a")
        }
    }) {
    private companion object {
        const val DISPLAY = "src/test/resources/display"
    }
}
