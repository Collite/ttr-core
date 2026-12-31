// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/**
 * The digits after the point of what a rule set is given: a column's as the model says them, a computed value's by the
 * rule that the expressions of a rule set follow. One with more than the input has would be rounded, so it is refused.
 */
class DecimalDigitsSpec :
    StringSpec({
        /** The columns of the entity and of the table, and of one given set each. */
        val columns =
            mapOf(
                "two" to "{ type: decimal, length: 12, precision: 2 }",
                "four" to "{ type: decimal, length: 14, precision: 4 }",
                "bare" to "decimal",
                "numeric_two" to "{ type: numeric, length: 12, precision: 2 }",
                "numeric_four" to "{ type: numeric, length: 14, precision: 4 }",
                "numeric_bare" to "numeric",
                // four digits, whatever the model says
                "coins" to "money",
                "whole" to "int",
            )

        fun model(): Map<String, String> {
            fun all(what: String) =
                columns.entries.joinToString(",\n  ") { (name, type) -> "def $what $name { type: $type }" }

            val read =
                columns.keys.joinToString(", ") { "invoice.${if (it == "whole") "customer" else "amount"} AS $it" }
            return mapOf(
                "measured_er.ttrm" to
                    "package hartland.shared\nmodel er\n\n" +
                    "def query measures { description: \"Digits of every kind.\", sourceText: \"\"\"sql\n" +
                    "SELECT invoice.order_number, $read FROM invoice\n\"\"\" }\n" +
                    "def entity measured {\n  binding: { target: { query: er.query.measures } },\n" +
                    "  attributes: [ def attribute order_number { type: int, isKey: true },\n" +
                    "  ${all("attribute")} ]\n}\n",
                "measured_db.ttrm" to
                    "package hartland.shared\nmodel db schema dbo\n\n" +
                    "def table measured_table {\n  primaryKey: [order_number]\n" +
                    "  columns: [ def column order_number { type: int, isKey: true },\n  ${all("column")} ]\n}\n",
                "measured_sets.ttrm" to
                    "package hartland.shared\nmodel automation\n\n" +
                    columns.entries.joinToString("\n") { (name, type) ->
                        "def schema given_$name { columns: [def column order_number { type: int }, " +
                            "def column amount { type: $type }] }"
                    } + "\n",
            )
        }
        val rules =
            """
            def schema amount_two { amount: decimal(12,2) }
            def schema amount_four { amount: decimal(14,4) }
            rules set_two(rows: set of amount_two) {
                total := sum(rows.amount)
                if total > 100 then keep else release
            }
            rules set_four(rows: set of amount_four) {
                total := sum(rows.amount)
                if total > 100 then keep else release
            }
            rules value_two(amount: decimal(12,2)) { if amount > 100 then keep else release }
            """.trimIndent()

        val pipeline by lazy {
            val dir = Files.createTempDirectory("recipes-with-digits")
            RecipeFixtures.root
                .resolve("model")
                .toFile()
                .copyRecursively(dir.resolve("model").toFile())
            val shared = Files.createDirectories(dir.resolve("model/hartland/shared"))
            model().forEach { (file, text) -> Files.writeString(shared.resolve(file), text) }
            Files.writeString(dir.resolve("digits.ttrp"), "$rules\n")
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }

        /** What the build says of a recipe whose rule set `set_[input]` is given the rows of [context]. */
        fun said(
            context: String,
            input: String = "two",
        ) = RecipeFixtures.findings(
            pipeline.plan(
                """
                uses world "hartland.worlds.demo"
                import hartland.*
                import hartland.automation.*
                import hartland.shared.*
                recipe {
                    key: order.order_number
                    candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                    $context
                    decision verdict(in orders, in measures) { rules set_$input(rows: measures) }
                }
                """.trimIndent(),
                "digits.ttrp",
            ),
        )

        fun sql(
            value: String,
            tail: String = "",
        ) = "context measures(in orders, out rows) target erp \"\"\"sql\n" +
            "SELECT o.order_number, $value AS amount\n" +
            "FROM orders o JOIN er.entity.measured m ON m.order_number = o.order_number $tail\n\"\"\""

        fun table(column: String) =
            "context measures(in orders, out rows) target erp {\n" +
                "orders -> join(right: load(hartland.shared.db.measured_table), kind: inner, " +
                "on: left.order_number = right.order_number) -> calc(amount = $column) -> rows\n}"

        /** The same column of an entity, of a table and of a set that is handed to the recipe. */
        fun everywhere(column: String) =
            mapOf(
                "an entity" to sql("m.$column"),
                "a table" to table(column),
                "a given set" to "context measures given schema given_$column",
            )

        "a column with as many digits as the input or fewer, or with none that the model says" {
            for ((input, names) in mapOf(
                "two" to listOf("two", "numeric_two", "whole", "bare", "numeric_bare"),
                "four" to columns.keys,
            )) {
                for (column in names) {
                    for ((where, context) in everywhere(column)) {
                        withClue("$column of $where into $input") {
                            said(context, input).map { it.message }.shouldBeEmpty()
                        }
                    }
                }
            }
        }

        "a column with more digits is refused, with both types and the way to round it" {
            val more = mapOf("four" to "decimal(14,4)", "numeric_four" to "decimal(14,4)", "coins" to "money")
            for ((column, type) in more) {
                for ((where, context) in everywhere(column)) {
                    withClue("$column of $where") {
                        val refused = said(context).single()
                        refused.id shouldBe TtrpDiagnosticId.REC_103
                        refused.message shouldContain "`amount` of the set `rows` is decimal(12,2)"
                        refused.message shouldContain "it is given $type, "
                        refused.message shouldContain "`round(…, 2)`"
                    }
                }
            }
        }

        "a value input takes a column by the same rule" {
            fun one(column: String) =
                RecipeFixtures.findings(
                    pipeline.plan(
                        """
                        uses world "hartland.worlds.demo"
                        import hartland.*
                        import hartland.shared.*
                        recipe {
                            key: measured.order_number
                            candidates placed(out orders) target erp { load(er.entity.measured) -> orders }
                            decision verdict(in orders) { rules value_two(amount: orders.$column) }
                        }
                        """.trimIndent(),
                        "digits.ttrp",
                    ),
                )
            for (column in listOf("two", "numeric_two", "bare", "numeric_bare", "whole")) {
                withClue(column) { one(column).map { it.message }.shouldBeEmpty() }
            }
            for (column in listOf("four", "numeric_four", "coins")) {
                withClue(column) { one(column).map { it.id } shouldBe listOf(TtrpDiagnosticId.REC_103) }
            }
        }

        // The digits of a computed value, null where nobody can know them.
        val computed =
            listOf(
                "m.two - m.two" to 2,
                "m.two + m.whole" to 2,
                "m.two + m.four" to 4,
                "m.four - m.two" to 4,
                "m.two * m.whole" to 2,
                "m.two * m.two" to 4,
                "m.two * 0.005" to 5,
                "m.two + 0.5" to 2,
                "-m.four" to 4,
                "abs(m.four)" to 4,
                "ceil(m.four)" to 0,
                "round(m.four)" to 0,
                "round(m.four, 2)" to 2,
                "round(m.four, 3)" to 3,
                "round(m.two * m.two, 2)" to 2,
                "coalesce(m.two, 0)" to 2,
                "coalesce(m.two, m.four)" to 4,
                "coalesce(m.four, 0)" to 4,
                "CASE WHEN m.two > 0 THEN m.two ELSE 0 END" to 2,
                "CASE WHEN m.two > 0 THEN m.two ELSE m.four END" to 4,
                "CASE WHEN m.two > 0 THEN NULL ELSE m.four END" to 4,
                "CAST(m.four AS decimal(12,2))" to 2,
                "CAST(m.four AS numeric(12,2))" to 2,
                "CAST(m.two AS decimal(14,4))" to 4,
                "CAST(m.two AS numeric(14,4))" to 4,
                "m.four / 3" to null,
                "m.two / m.two" to null,
                "m.bare" to null,
                "m.bare + m.two" to null,
                "m.bare * m.two" to null,
                "coalesce(m.two, m.bare)" to null,
            )

        "a computed value has the digits that the rule of the rule sets gives" {
            for ((value, digits) in computed) {
                withClue("$value has $digits") {
                    said(sql(value), "two").isEmpty() shouldBe (digits == null || digits <= 2)
                    said(sql(value), "four").isEmpty() shouldBe (digits == null || digits <= 4)
                }
            }
        }

        "a sum, a least and a greatest value have the digits of their column, an average has none" {
            val group = "GROUP BY o.order_number"
            for (function in listOf("sum", "min", "max")) {
                withClue(function) {
                    said(sql("$function(m.two)", group)).map { it.message }.shouldBeEmpty()
                    said(sql("$function(m.four)", group)).map { it.id } shouldBe listOf(TtrpDiagnosticId.REC_103)
                    said(sql("round($function(m.four), 2)", group)).map { it.message }.shouldBeEmpty()
                }
            }
            said(sql("avg(m.four)", group)).map { it.message }.shouldBeEmpty()
        }

        "what refuses a computed value says how many digits it has" {
            said(sql("m.two * m.two")).single().message shouldContain "4 digits after the point"
        }

        "a reason prints a decimal with the digits that it has, and with four where nobody can know them" {
            fun printed(column: String): List<TtrpType> {
                val r =
                    pipeline.plan(
                        """
                        uses world "hartland.worlds.demo"
                        import hartland.*
                        import hartland.shared.*
                        recipe {
                            key: measured.order_number
                            candidates placed(out orders) target erp { load(er.entity.measured) -> orders }
                            decision v(in orders) { orders -> switch { go: whole > 0  because: "it is {$column}" } }
                        }
                        """.trimIndent(),
                        "digits.ttrp",
                    )
                r.ok shouldBe true
                return r.graph!!
                    .nodes.values
                    .flatMap { NodeExpressions.of(it) }
                    .flatMap { NodeExpressions.walk(it) }
                    .filterIsInstance<Cast>()
                    .map { it.target }
            }
            printed("two") shouldContain TtrpType.Decimal(38, 2)
            printed("four") shouldContain TtrpType.Decimal(38, 4)
            printed("numeric_two") shouldContain TtrpType.Decimal(38, 2)
            printed("bare") shouldContain TtrpType.Decimal(38, 4)
        }
    })
