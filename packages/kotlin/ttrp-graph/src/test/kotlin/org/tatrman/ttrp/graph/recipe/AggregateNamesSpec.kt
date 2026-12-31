// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

/** The rows of a grouping hold a name once, so an aggregate is called neither like a key nor like another aggregate. */
class AggregateNamesSpec :
    StringSpec({
        fun findings(body: String): List<TtrpDiagnostic> =
            RecipeFixtures.findings(
                RecipeFixtures.inline(
                    """
                    key: order.order_number
                    candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                    context c(out rows) target erp BODY
                    decision v(in orders) { orders -> switch { go: true  because: "x" } }
                    """.trimIndent().replace("BODY", body),
                ),
            )

        fun flow(aggregate: String) = findings("{ load(er.entity.order) -> aggregate { $aggregate } -> rows }")

        fun sql(text: String) = findings("\"\"\"sql\n$text\n\"\"\"")

        fun refused(
            found: List<TtrpDiagnostic>,
            vararg says: String,
        ) {
            found.map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.EXP_006)
            says.forEach { found.single().message shouldContain it }
        }

        "an aggregate with the name of a grouped column is refused" {
            refused(flow("group_by: customer  customer = count(order_number)"), "`customer`", "a grouped column")
            for (text in listOf(
                "SELECT customer AS buyer, COUNT(order_number) AS customer FROM er.entity.order GROUP BY customer",
                "SELECT customer, SUM(value) AS value FROM er.entity.order GROUP BY customer, value",
            )) {
                withClue(text) { refused(sql(text), "a grouped column") }
            }
        }

        "two aggregates of one name are refused, also where neither was given one" {
            refused(flow("group_by: customer  n = count(order_number)  n = sum(value)"), "`n`", "another aggregate")
            refused(
                sql("SELECT customer, COUNT(order_number), COUNT(value) FROM er.entity.order GROUP BY customer"),
                "another aggregate",
            )
        }

        "with names of their own they are taken" {
            flow("group_by: customer  n = count(order_number)  total = sum(value)").shouldBeEmpty()
            sql("SELECT customer, COUNT(order_number) AS n, COUNT(value) AS m FROM er.entity.order GROUP BY customer")
                .shouldBeEmpty()
            sql("SELECT customer AS buyer, COUNT(order_number) FROM er.entity.order GROUP BY customer").shouldBeEmpty()
        }
    })
