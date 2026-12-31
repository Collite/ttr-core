// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/**
 * 7 / 2 is 3 on PostgreSQL and SQL Server and 3.5 on DuckDB, and the text of a recipe may run on either. So a recipe
 * that divides two whole numbers is refused, wherever it does it and in whichever language it is written.
 */
class WholeDivisionSpec :
    StringSpec({
        val quotes = "\"\"\""

        /** The model of the recipes with a parameter that is a whole number. */
        val pipeline by lazy {
            val dir = Files.createTempDirectory("recipes-that-divide")
            RecipeFixtures.root
                .resolve("model")
                .toFile()
                .copyRecursively(dir.resolve("model").toFile())
            val shared = Files.createDirectories(dir.resolve("model/hartland/shared"))
            Files.writeString(
                shared.resolve("packs.ttrm"),
                "package hartland.shared\nmodel automation\n\ndef parameter packs { type: int, value: 6 }\n",
            )
            Files.writeString(
                dir.resolve("halves.ttrp"),
                "rules halves(n: int) {\n    half := n / 2\n    if half > 1 then keep else release\n}\n",
            )
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }

        fun findings(
            context: String,
            decision: String = "decision verdict(in orders) { orders -> switch { go: true  because: \"x\" } }",
            model: String = "import hartland.*",
        ): List<TtrpDiagnostic> =
            RecipeFixtures.findings(
                pipeline.plan(
                    """
                    uses world "hartland.worlds.demo"
                    $model
                    import hartland.automation.*
                    import hartland.shared.*
                    recipe {
                        key: order.order_number
                        ${if (":packs" in context) "parameters: [packs]" else ""}
                        candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                        $context
                        $decision
                    }
                    """.trimIndent(),
                    "halves_of.ttrp",
                ),
            )

        fun List<TtrpDiagnostic>.divided() = filter { it.id == TtrpDiagnosticId.EXP_008 }

        fun sql(text: String) = "context lines(out rows) target erp ${quotes}sql\n$text\n$quotes"

        fun select(value: String) = sql("SELECT s.order_number, s.line_no, $value AS v FROM er.entity.sales_line s")

        fun canonical(steps: String) =
            "context lines(out rows) target erp {\nload(er.entity.sales_line) -> $steps -> rows\n}"

        fun once(
            what: String,
            context: String,
        ) = withClue(what) { findings(context).divided() shouldHaveSize 1 }

        "two whole numbers of a SQL text, whatever they are made of" {
            val values =
                listOf(
                    "7 / 2",
                    "s.quantity / 2",
                    "s.quantity / s.item",
                    "s.quantity / :packs",
                    "-s.quantity / 2",
                    "(s.quantity + 1) / (s.item - 1)",
                    "s.quantity * 2 / 3",
                    "abs(s.quantity) / 2",
                    "length(s.channel) / 2",
                    "coalesce(s.quantity, 0) / nullif(s.item, 0)",
                    "CASE WHEN s.quantity > 1 THEN 1 ELSE 0 END / 2",
                    "CAST(s.unit_price AS int) / 2",
                    "CAST(s.quantity AS bigint) / 2",
                )
            for (value in values) once(value, select(value))
        }

        "what stands around the quotient comes too late" {
            val values =
                listOf(
                    "round(s.quantity / 2)",
                    "round(s.quantity / 2, 0)",
                    "ceil(s.quantity / 2)",
                    "CAST(s.quantity / 2 AS decimal(19, 2))",
                    "s.quantity / 2 * 1.0",
                    "1.0 + s.quantity / 2",
                    "coalesce(s.quantity / 2, 0.5)",
                )
            for (value in values) once(value, select(value))
        }

        "a quotient that is divided again is said once" {
            once("two divisions", select("s.quantity / 2 / 3"))
        }

        "one side that is a decimal or a float is enough" {
            val values =
                listOf(
                    "CAST(s.quantity AS decimal(19, 2)) / 2",
                    "CAST(s.quantity AS decimal(19, 0)) / 2",
                    "s.quantity / CAST(s.item AS decimal(19, 2))",
                    "CAST(s.quantity AS float) / 2",
                    "round(CAST(s.quantity AS decimal(19, 2)) / 2)",
                    "CAST(round(CAST(s.quantity AS decimal(19, 2)) / 2, 0) AS int)",
                    "s.quantity * 1.0 / :packs",
                    "s.quantity / 2.0",
                    "s.unit_price / 2",
                    "s.quantity / s.unit_price",
                )
            for (value in values) withClue(value) { findings(select(value)).map { it.message }.shouldBeEmpty() }
        }

        "a side whose type nobody knows is passed over" {
            for (value in listOf("power(s.quantity, 2) / 2", "s.quantity / power(s.item, 2)")) {
                withClue(value) { findings(select(value)).divided().shouldBeEmpty() }
            }
        }

        "a count and a sum of whole numbers are whole, an average and a sum of money are not" {
            fun grouped(value: String) =
                sql("SELECT s.order_number, $value AS v FROM er.entity.sales_line s GROUP BY s.order_number")
            val whole =
                listOf(
                    "SUM(s.quantity) / COUNT(*)",
                    "SUM(CASE WHEN s.channel = 'web' THEN 1 ELSE 0 END) / COUNT(*)",
                    "MAX(s.quantity) / 2",
                    "SUM(s.quantity / 2)",
                )
            for (value in whole) once(value, grouped(value))
            for (value in listOf("SUM(s.unit_price) / COUNT(*)", "AVG(s.quantity) / 2")) {
                withClue(value) { findings(grouped(value)).map { it.message }.shouldBeEmpty() }
            }
        }

        "a condition in SQL" {
            val from = "FROM er.entity.sales_line s"
            once("where", sql("SELECT s.order_number $from WHERE s.quantity / 2 > 1"))
            once("between", sql("SELECT s.order_number $from WHERE s.quantity / 2 BETWEEN 1 AND 3"))
            once("in", sql("SELECT s.order_number $from WHERE s.quantity / 2 IN (1, 2)"))
            once("is null", sql("SELECT s.order_number $from WHERE s.quantity / s.item IS NULL"))
            once(
                "on",
                sql("SELECT s.order_number $from JOIN er.entity.order o ON o.order_number = s.order_number / 2"),
            )
            once(
                "having",
                sql("SELECT s.order_number, COUNT(*) AS n $from GROUP BY s.order_number HAVING n / 2 > 1"),
            )
            once(
                "a subquery",
                sql(
                    "WITH v AS (SELECT o.order_number FROM er.entity.order o) SELECT v.order_number FROM v " +
                        "WHERE v.order_number IN (SELECT s.order_number / 2 $from)",
                ),
            )
        }

        "every step of TTR-P" {
            once("calc", canonical("calc(half = quantity / 2)"))
            once("filter", canonical("filter(quantity / 2 > 1)"))
            once("select", canonical("select(order_number, half = quantity / 2)"))
            once("a key", canonical("calc(half = quantity / 2) -> sort(half)"))
            once("a computed column", canonical("calc(all_of = quantity * item) -> calc(half = all_of / 2)"))
            once(
                "aggregate",
                canonical("aggregate { group_by: order_number  n = sum(quantity) / count() }"),
            )
            once("days", canonical("calc(weeks = age(since: sold_date) / 7)"))
            once(
                "a join",
                canonical("join(right: load(er.entity.order), kind: inner, on: right.order_number = left.item / 2)"),
            )
        }

        "a condition of the decision" {
            val switch = "decision verdict(in orders) { orders -> switch { go: customer / 2 > 1  because: \"x\" } }"
            findings("", switch).divided() shouldHaveSize 1
        }

        "TTR-pandas and TTR-B" {
            findings(
                "context lines(out rows) target erp ${quotes}pandas\n" +
                    "load(sales_line).calc(half: quantity / 2)\n$quotes",
                // An entity is loaded by its bare name there, so the tables are left out of the scope.
                model = "import hartland.er.*",
            ).divided() shouldHaveSize 1
            once(
                "TTR-B",
                "context lines(out rows) target erp ${quotes}ttrb\n" +
                    "Load er.entity.sales_line.\nCompute quantity / 2 as half.\nSend that to output rows.\n$quotes",
            )
        }

        "the error names the division, both types and what to write" {
            val said = findings(select("CAST(s.quantity AS bigint) / 2")).divided().single()
            said.severity shouldBe Severity.ERROR
            said.message shouldContain "`cast(quantity as bigint) / 2`"
            said.message shouldContain "bigint and integer"
            said.suggestedAlternative!! shouldContain
                "cast(a as decimal(19, 2)) / b, or in TTR-B, which has no cast, a * 1.0 / b"
        }

        "a rule set divides as before, and a program on a database runs as it is written" {
            findings(
                "",
                "decision verdict(in orders) { rules halves(n: orders.customer) }",
            ).map { it.message }.shouldBeEmpty()
            val program =
                pipeline.plan(
                    """
                    uses world "hartland.worlds.demo"
                    import hartland.*
                    container halved(out result) target erp ${quotes}sql
                        SELECT s.order_number, s.quantity / 2 AS half FROM er.entity.sales_line s
                    $quotes
                    halved.result -> display(halves)
                    """.trimIndent(),
                    "halved.ttrp",
                )
            program.diagnostics.divided().shouldBeEmpty()
        }
    })
