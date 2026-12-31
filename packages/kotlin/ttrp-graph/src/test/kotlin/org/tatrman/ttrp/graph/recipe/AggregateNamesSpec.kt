// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId

/** A row holds a name once: no two aggregates, keys or selected columns are called the same. */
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

        /** Each order beside another one of the same number, so that both sides have every column. */
        val beside =
            "{ o = load(er.entity.order)  p = load(er.entity.order)\n" +
                "o -> join(right: p, on: left.order_number = right.order_number) -> "

        fun pandas(chain: String) =
            findings(
                "\"\"\"pandas\no = load(order)\np = load(order)\n" +
                    "both = o.join(right: p, type: inner, on: left.order_number == right.order_number)\n" +
                    "both.$chain\n\"\"\"",
            )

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

        "two columns of one name are refused in a select, for what follows could read only one" {
            refused(findings("${beside}select(left.customer, right.customer) -> rows }"), "`customer`", "selected")
            refused(pandas("select(left.customer, right.customer)"), "`customer`", "selected")
        }

        "in SQL two columns of one name are said once, by the check of the text" {
            fun beside(select: String) =
                sql(
                    "SELECT $select FROM er.entity.order o " +
                        "JOIN er.entity.order p ON p.order_number = o.order_number",
                ).map { it.id }
            beside("o.customer, p.customer") shouldContainExactly listOf(TtrpDiagnosticId.SQL_022)
            // One column that is written twice is one column.
            beside("o.customer, o.customer").shouldBeEmpty()
        }

        "two values of one name are refused in a calc" {
            refused(findings("{ load(er.entity.order) -> calc { n = value  n = customer } -> rows }"), "`n`", "`calc`")
            refused(pandas("calc(n: left.value, n: right.value)"), "`n`", "`calc`")
        }

        "two grouped columns of one name are refused in TTR-pandas" {
            refused(
                pandas("aggregate(by: left.customer, by: right.customer, n: count(left.value))"),
                "`customer`",
                "grouped",
            )
        }

        "with names of their own they are taken" {
            findings("${beside}select(left.customer, other = right.customer) -> rows }").shouldBeEmpty()
            pandas("calc(other: right.customer).aggregate(by: left.customer, by: other, n: count(left.value))")
                .shouldBeEmpty()
            flow("group_by: customer  n = count(order_number)  total = sum(value)").shouldBeEmpty()
            sql("SELECT customer, COUNT(order_number) AS n, COUNT(value) AS m FROM er.entity.order GROUP BY customer")
                .shouldBeEmpty()
            sql("SELECT customer AS buyer, COUNT(order_number) FROM er.entity.order GROUP BY customer").shouldBeEmpty()
        }
    })
