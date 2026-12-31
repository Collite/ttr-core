// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform.rules

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.conform.DuckDbRecipeEngine
import org.tatrman.ttrp.conform.JdbcStatements
import org.tatrman.ttrp.conform.RecipeEngine
import org.tatrman.ttrp.conform.RecipePlanted
import org.tatrman.ttrp.emit.recipe.RecipeStatements
import org.tatrman.ttrp.emit.rules.RuleCandidates
import org.tatrman.ttrp.emit.rules.RuleInputBinding
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.emit.sql.SqlTier
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleSetChecker
import java.nio.file.Files
import java.nio.file.Path

/**
 * One lowering, two engines. On embedded DuckDB always, on Postgres where there is one (`TTRP_CONFORM_PG=1`, as for
 * [org.tatrman.ttrp.conform.RecipeLivePgSpec]): a rule set decides a recipe's own candidates from the recipe's own
 * contexts, and on Postgres every golden case of the fixtures gives what it gives on DuckDB.
 */
class RuleSetEnginesSpec :
    FunSpec({
        val fixtures =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .map { it.resolve("packages/kotlin/ttrp-graph/src/test/resources/fixtures") }
                .first { Files.isDirectory(it) }

        fun ruleSet(
            text: String,
            name: String,
        ): CheckedRuleSet {
            val parsed = TtrpParser.parseString(text, "$name.ttrp")
            val library = RuleSetChecker().check(listOf(parsed.document))
            return withClue((parsed.diagnostics + library.diagnostics).joinToString("\n") { it.render() }) {
                library.ruleSets.getValue(name)
            }
        }

        fun rows(
            engine: RecipeEngine,
            sql: String,
            bound: Map<String, Any?> = emptyMap(),
        ): List<List<String?>> =
            JdbcStatements.query(engine.connection, sql, bound).rows.map { row -> row.map { it?.toString() } }

        fun decidesARecipesCandidates(engine: RecipeEngine) {
            val statements =
                RecipeStatements
                    .plan(RecipePlanted.plan("release_order.ttrp"), SqlTier.DB, engine.dialect)
                    .associateBy { "${it.island}.${it.port}" }

            fun context(name: String) = "(${statements.getValue(name).sql.trim().trimEnd(';')})"
            val text = Files.readString(fixtures.resolve("recipes/hero/hartland/rules/overdue_invoice.ttrp"))
            val sql =
                RuleSetSql.lower(
                    ruleSet(text, "overdue_invoice"),
                    RuleCandidates(context("placed_orders.orders"), listOf("order_number")),
                    mapOf(
                        "overdue" to
                            RuleInputBinding.Rows(
                                context("overdue.rows"),
                                listOf("order_number"),
                                mapOf("open_amount" to "open_amount"),
                            ),
                        "tolerance" to RuleInputBinding.Value(":tolerance"),
                    ),
                )
            val asOf = java.sql.Timestamp.valueOf(RecipePlanted.AS_OF)
            val decided = rows(engine, sql, mapOf("as_of" to asOf, "tolerance" to java.math.BigDecimal("0.01")))
            // the recipe itself holds order 5 alone for an overdue invoice
            decided.filter { it[1] == "keep" }.map { it[0] } shouldContainExactly listOf("5")
            decided.filter { it[1] == "release" }.map { it[0] } shouldContainExactly
                listOf("1", "2", "3", "4", "7", "8")
            decided.map { it[4] }.toSet() shouldBe setOf(null)

            val unset = rows(engine, sql, mapOf("as_of" to asOf, "tolerance" to null))
            unset.map { it.drop(1).take(5) }.toSet() shouldBe
                setOf(listOf(null, null, null, "missing_input", "tolerance"))
        }

        test("a recipe's contexts and a parameter decide its candidates, on DuckDB") {
            DuckDbRecipeEngine(RecipePlanted.scripts).use { decidesARecipesCandidates(it) }
        }

        test("the same on Postgres").config(enabled = RecipePlanted.pgEnabled) {
            RecipePlanted.pgEngine("ttrp_rule_contexts").use { decidesARecipesCandidates(it) }
        }

        for ((directory, cases) in listOf("recipes/hero/hartland/rules" to 21, "rules/meaning" to 69)) {
            test("the golden cases of $directory pass on Postgres").config(enabled = RecipePlanted.pgEnabled) {
                val lines = mutableListOf<String>()
                RecipePlanted.pgEngine("ttrp_rule_golden", emptyList()).use { engine ->
                    val code = RuleGoldenTests({ engine.connection }) { lines += it }.run(fixtures.resolve(directory))
                    withClue(lines.joinToString("\n")) { code shouldBe 0 }
                }
                lines.last() shouldBe "$cases cases: $cases passed, 0 failed"
            }
        }

        test("a key of two columns, a column name with a quote, and names longer than an engine keeps") {
            val long = "a".repeat(70)
            val set =
                ruleSet(
                    "def schema item { amount: int }\n" +
                        "rules pair($long: set of item) {\n  ${long}b := sum($long.amount)\n" +
                        "  ${long}c := count($long)\n  if ${long}b > 3 then more because \"{${long}c}: it's\" else less\n}",
                    "pair",
                )
            val script =
                "CREATE TABLE cand (\"a\"\"b\" INTEGER, k2 TEXT);\n" +
                    "CREATE TABLE items (x INTEGER, y TEXT, n INTEGER);\n" +
                    "INSERT INTO cand VALUES (1, 'p'), (1, 'q'), (2, 'p');\n" +
                    "INSERT INTO items VALUES (1, 'p', 2), (1, 'p', 2), (1, 'q', 3);\n"
            val sql =
                RuleSetSql.lower(
                    set,
                    RuleCandidates("cand", listOf("a\"b", "k2")),
                    mapOf(long to RuleInputBinding.Rows("items", listOf("x", "y"), mapOf("amount" to "n"))),
                )
            val expected =
                listOf(
                    listOf("1", "p", "more", "2: it's"),
                    listOf("1", "q", "less", null),
                    listOf("2", "p", "less", null),
                )
            DuckDbRecipeEngine(listOf(script)).use { e -> rows(e, sql).map { it.take(4) } shouldBe expected }
            if (RecipePlanted.pgEnabled) {
                RecipePlanted.pgEngine("ttrp_rule_names", listOf(script)).use { e ->
                    rows(e, sql).map { it.take(4) } shouldBe
                        expected
                }
            }
        }

        test("a chain of named values, each used twice, keeps its plan small on Postgres")
            .config(enabled = RecipePlanted.pgEnabled) {
                fun plan(links: Int): Int {
                    val chain = (1..links).joinToString("\n") { "  v$it := v${it - 1} + v${it - 1} - x" }
                    val text = "rules chain(x: int) {\n  v0 := x + 1\n$chain\n  if v$links > 0 then p else n\n}"
                    val sql =
                        RuleSetSql.lower(
                            ruleSet(text, "chain"),
                            RuleCandidates("cand", listOf("id")),
                            mapOf("x" to RuleInputBinding.Rows("given", listOf("id"), mapOf("x" to "x"))),
                        )
                    val script = "CREATE TABLE cand (id INTEGER);\nCREATE TABLE given (id INTEGER, x INTEGER);\n"
                    return RecipePlanted.pgEngine("ttrp_rule_chain", listOf(script)).use { e ->
                        rows(e, "EXPLAIN (VERBOSE) $sql").sumOf { it.single().orEmpty().length }
                    }
                }
                // Copied into each use, eight links would make the plan 64 times that of two.
                plan(8) shouldBeLessThan plan(2) * 8
            }

        test("the explanation is the same text on both engines, whatever the values are") {
            val text =
                """
                rules size(a: int, low: int, high: int) {
                    twice := a * 2
                    switch a {
                        case < low  : small
                        case > high : large
                    }
                }
                rules kinds(
                    a: int, price: decimal(12,2), f: float, big: float,
                    day: date, seen: datetime, t: text, b: bool
                ) {
                    total  := price * a
                    half   := f / 2
                    far    := big * 10
                    on     := day
                    when_  := seen
                    words  := t
                    off    := not b
                    part   := a / 3
                    inner  := size(a: a, low: 3, high: 9)
                    switch t; total {
                        mode: all
                        case "a\b"; -   : quoted
                        case -; [1..9.5) : near
                        else             : other
                    }
                }
                """.trimIndent()
            val given =
                listOf("a", "price", "f", "big", "day", "seen", "t", "b").associateWith { column ->
                    RuleInputBinding.Rows("given", listOf("id"), mapOf(column to column))
                }
            val script =
                "CREATE TABLE given (id INTEGER, a INTEGER, price DECIMAL(12,2), f DOUBLE PRECISION, " +
                    "big DOUBLE PRECISION, day DATE, seen TIMESTAMP, t TEXT, b BOOLEAN);\n" +
                    "INSERT INTO given VALUES (1, 2, 1.50, 0.5, 1e30, DATE '2026-01-31', " +
                    "TIMESTAMP '2026-01-31 08:00:00', 'q\"\\'" +
                    " || chr(10) || chr(9) || chr(13) || chr(1) || chr(31) || 'ž/', true);\n" +
                    "INSERT INTO given VALUES (2, 5, NULL, NULL, 1, NULL, NULL, NULL, NULL);\n"

            fun sql(engine: RecipeEngine) =
                RuleSetSql.lower(ruleSet(text, "kinds"), RuleCandidates("given", listOf("id")), given, engine.dialect)

            val expected =
                listOf(
                    """
                    {"bindings":[{"name":"total","value":3.00},
                    {"name":"half","value":0.2500},
                    {"name":"far","value":"out of range"},
                    {"name":"on","value":"2026-01-31"},
                    {"name":"when_","value":"2026-01-31 08:00:00"},
                    {"name":"words","value":"q\"\\\n\t\r  ž/"},
                    {"name":"off","value":false},
                    {"name":"part","value":0.666667},
                    {"name":"inner.twice","value":4},
                    {"name":"inner","value":"small"}],
                    "tables":[{"table":"inner","mode":"exclusive","rows":[{"row":1,"fired":true},
                    {"row":2,"fired":false,"failed":{"column":"a","test":"> high","actual":2}}]},
                    {"table":"kinds","mode":"all","rows":[{"row":1,"fired":false,"failed":{"column":"t","test":"\"a\\\\b\"","actual":"q\"\\\n\t\r  ž/"}},
                    {"row":2,"fired":true}]}]}
                    """,
                    """
                    {"bindings":[{"name":"total","value":null},
                    {"name":"half","value":null},
                    {"name":"far","value":10.0000},
                    {"name":"on","value":null},
                    {"name":"when_","value":null},
                    {"name":"words","value":null},
                    {"name":"off","value":null},
                    {"name":"part","value":1.666667},
                    {"name":"inner.twice","value":10},
                    {"name":"inner","value":null}],
                    "tables":[{"table":"inner","mode":"exclusive","rows":[{"row":1,"fired":false,"failed":{"column":"a","test":"< low","actual":5}},
                    {"row":2,"fired":false,"failed":{"column":"a","test":"> high","actual":5}}]},
                    {"table":"kinds","mode":"all","rows":[{"row":1,"fired":false,"failed":{"column":"t","test":"\"a\\\\b\"","actual":null}},
                    {"row":2,"fired":false,"failed":{"column":"total","test":"[1..9.5)","actual":null}}]}]}
                    """,
                ).map { json -> json.lines().joinToString("") { it.trim() } }
            DuckDbRecipeEngine(listOf(script)).use { e -> rows(e, sql(e)).map { it.last() } shouldBe expected }
            if (RecipePlanted.pgEnabled) {
                RecipePlanted.pgEngine("ttrp_rule_explained", listOf(script)).use { e ->
                    rows(e, sql(e)).map { it.last() } shouldBe expected
                }
            }
        }

        test("a whole number of more than 32 bits, a key of two widths and four digits after the point") {
            val set =
                ruleSet(
                    "def schema item { amount: int, price: decimal(19,4) }\n" +
                        "rules large(items: set of item) {\n" +
                        "  n     := count(items)\n  total := sum(items.amount)\n  paid  := sum(items.price)\n" +
                        "  switch total {\n    mode: first\n" +
                        "    case > 2147483647 : big   because \"{total}\" set whole := total, money := paid\n" +
                        "    else              : small because \"{n}\"     set whole := total, money := paid\n  }\n}",
                    "large",
                )
            val script =
                "CREATE TABLE cand (id BIGINT);\n" +
                    "CREATE TABLE items (id INTEGER, amount BIGINT, price DECIMAL(19,4));\n" +
                    "INSERT INTO cand VALUES (5), (6), (3000000005);\n" +
                    "INSERT INTO items VALUES (5, 3000000000, 0.0001), (5, 1, 0.0002), (6, 7, 1.5000);\n"
            val sql =
                RuleSetSql.lower(
                    set,
                    RuleCandidates("cand", listOf("id")),
                    mapOf(
                        "items" to
                            RuleInputBinding.Rows(
                                "items",
                                listOf("id"),
                                mapOf("amount" to "amount", "price" to "price"),
                            ),
                    ),
                )
            // 3000000005 has no row: cut to 32 bits it would be another number, and no candidate takes another's rows.
            val expected =
                listOf(
                    listOf("5", "big", "3000000001", "3000000001", "0.0003"),
                    listOf("6", "small", "1", "7", "1.5000"),
                    listOf("3000000005", "small", "0", "0", "0.0000"),
                )
            DuckDbRecipeEngine(listOf(script)).use { e ->
                rows(e, sql).map { it.take(5) } shouldContainExactlyInAnyOrder expected
            }
            if (RecipePlanted.pgEnabled) {
                RecipePlanted.pgEngine("ttrp_rule_wide", listOf(script)).use { e ->
                    rows(e, sql).map { it.take(5) } shouldContainExactlyInAnyOrder expected
                }
            }
        }

        test("several rows for an input declared as one value refuse the candidate") {
            val set = ruleSet("rules one(state: text) { if state = \"a\" then yes else no }", "one")
            val sql =
                RuleSetSql.lower(
                    set,
                    RuleCandidates("(SELECT * FROM (VALUES (1), (2)) AS c(id))", listOf("id")),
                    mapOf(
                        "state" to
                            RuleInputBinding.Rows(
                                "(SELECT * FROM (VALUES (1, 'a'), (1, 'b'), (2, 'a')) AS v(id, s))",
                                listOf("id"),
                                mapOf("state" to "s"),
                            ),
                    ),
                )
            val expected =
                listOf(listOf("1", null, null, "two_rows", "state"), listOf("2", "yes", null, null, null))
            DuckDbRecipeEngine(emptyList()).use { e -> rows(e, sql).map { it.take(5) } shouldBe expected }
            if (RecipePlanted.pgEnabled) {
                RecipePlanted.pgEngine("ttrp_rule_rows", emptyList()).use { e ->
                    rows(e, sql).map { it.take(5) } shouldBe expected
                }
            }
        }
    })
