// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform.rules

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.emit.rules.RuleCandidates
import org.tatrman.ttrp.emit.rules.RuleInputBinding
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.rules.CheckedBinding
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleSetChecker
import java.sql.Connection
import java.sql.DriverManager

/** An expression alone, as a workflow has it, answers what it answers as a named value of a rule set. */
class ScalarExpressionSpec :
    FunSpec({
        val expressions =
            listOf(
                "count(items)",
                "exists(items)",
                "exists(items, n > 1)",
                "every(items, n > 1)",
                "sum(items.n)",
                "min(items.n)",
                "max(items.n)",
                "v",
                "v + count(items)",
                "sum(items.n) / v",
                "v in (1, 2)",
                "v = sum(items.n) or exists(items, t = \"b\")",
                "coalesce(max(items.n), v, 0)",
                "case when v > 1 then \"more\" when sum(items.n) is null then null else \"less\" end",
                "concat(\"it's \", w, case when exists(items) then \"!\" else null end)",
                "round(sum(items.n) * 0.125, 2)",
            )

        fun ruleSet(expression: String): CheckedRuleSet {
            val text =
                """
                def schema item { n: int, t: text }
                rules one(items: set of item, v: int, w: text) {
                    x := $expression
                    if true then done set answer := x else no set answer := x
                }
                """.trimIndent()
            val parsed = TtrpParser.parseString(text, "one.ttrp")
            val library = RuleSetChecker().check(listOf(parsed.document))
            val errors = (parsed.diagnostics + library.diagnostics).filter { it.severity.name == "ERROR" }
            withClue("$expression\n" + errors.joinToString("\n") { it.render() }) { errors.shouldBeEmpty() }
            return library.ruleSets.getValue("one")
        }

        fun Connection.one(sql: String): List<String?> =
            createStatement().use { s ->
                s.executeQuery(sql).use { r ->
                    r.next()
                    (1..r.metaData.columnCount).map { r.getObject(it)?.toString() }
                }
            }

        val members = listOf(null to null, 1 to "a", 2 to "b", 2 to null)
        val sets =
            listOf(emptyList<Pair<Int?, String?>>()) + members.map { listOf(it) } +
                members.indices.flatMap { i -> (i..members.lastIndex).map { listOf(members[i], members[it]) } }

        fun literal(s: String?) = s?.let { "'${it.replace("'", "''")}'" } ?: "NULL"

        for (expression in expressions) {
            test(expression) {
                val set = ruleSet(expression)
                val value = (set.bindings.single() as CheckedBinding.Value).expr
                val alone = RuleSetSql.scalar(value, set.inputs)
                val island =
                    RuleSetSql.lower(
                        set,
                        RuleCandidates("cand", listOf("k")),
                        mapOf(
                            "items" to RuleInputBinding.Rows("member", listOf("k"), mapOf("n" to "n", "t" to "t")),
                            "v" to RuleInputBinding.Value(":v"),
                            "w" to RuleInputBinding.Value(":w"),
                        ),
                    )
                DriverManager.getConnection("jdbc:duckdb:").use { db ->
                    for (rows in sets) {
                        db.createStatement().use { s ->
                            s.execute("CREATE OR REPLACE TABLE cand AS SELECT 1 AS k")
                            s.execute("CREATE OR REPLACE TABLE items (n BIGINT, t TEXT)")
                            rows.forEach { (n, t) -> s.execute("INSERT INTO items VALUES ($n, ${literal(t)})") }
                            s.execute("CREATE OR REPLACE TABLE member AS SELECT 1 AS k, * FROM items")
                        }
                        for (v in listOf(1, 2, 3)) {
                            fun bound(sql: String) = sql.replace(":v", "$v").replace(":w", "'o''clock'")
                            withClue("$rows, v = $v\n$alone") {
                                val decided = db.one(bound(island))
                                // the columns are k, route, because, answer, ttr_refused, …
                                withClue(decided) {
                                    decided[4] shouldBe null
                                    db.one(bound("SELECT $alone")).single() shouldBe decided[3]
                                }
                            }
                        }
                    }
                }
            }
        }

        test("the one value of a set is never read by the expression: its reader fails when there are several") {
            val set = ruleSet("coalesce(the(items.n), 0)")
            shouldThrow<IllegalArgumentException> {
                RuleSetSql.scalar((set.bindings.single() as CheckedBinding.Value).expr, set.inputs)
            }
        }

        test("a value that is missing is null, where a rule set would refuse the candidate") {
            DriverManager.getConnection("jdbc:duckdb:").use { db ->
                db.createStatement().use { it.execute("CREATE TABLE items (n BIGINT, t TEXT)") }
                val answers =
                    listOf("v", "coalesce(v, 7)", "v is null", "v = 1", "v in (1, 2)", "not v = 1 or true").map { e ->
                        val set = ruleSet(e)
                        val sql = RuleSetSql.scalar((set.bindings.single() as CheckedBinding.Value).expr, set.inputs)
                        db.one("SELECT " + sql.replace(":v", "NULL")).single()
                    }
                answers shouldBe listOf(null, "7", "true", null, null, "true")
            }
        }
    })
