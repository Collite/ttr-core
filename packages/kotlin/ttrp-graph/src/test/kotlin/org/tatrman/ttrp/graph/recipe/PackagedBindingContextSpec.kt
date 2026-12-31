// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/** A shared context whose entity is bound in the binding model, with the package in front. */
class PackagedBindingContextSpec :
    StringSpec({
        val pipeline by lazy {
            val dir = Files.createTempDirectory("shared-contexts-with-packaged-bindings")
            RecipeFixtures.root
                .resolve("model")
                .toFile()
                .copyRecursively(dir.resolve("model").toFile())
            RecipeFixtures.root
                .resolve(
                    "shared",
                ).toFile()
                .copyRecursively(dir.resolve("model/hartland/shared").toFile())
            for (rules in listOf("rule_sets.ttrp", "shared/typing_rules.ttrp")) {
                val from = RecipeFixtures.root.resolve(rules)
                Files.copy(from, dir.resolve(from.fileName.toString()))
            }
            val file = dir.resolve("model/hartland/shared/overdue_invoices.ttrm")
            val inline = Regex("binding: \\{ (target: \\{ query: [\\w.]+ }) },\\s*")
            val text = Files.readString(file)
            val pkg = Regex("^package ([\\w.]+)", RegexOption.MULTILINE).find(text)!!.groupValues[1]
            val bindings =
                inline.findAll(text).toList().map { m ->
                    val entity = text.substring(0, m.range.first).substringAfterLast("def entity ").substringBefore(' ')
                    "def er2db_entity ${entity}_map { entity: $pkg.er.entity.$entity, ${m.groupValues[1]} }"
                }
            check(bindings.size == Regex("binding:").findAll(text).count())
            Files.writeString(file, inline.replace(text, ""))
            Files.writeString(
                dir.resolve("model/hartland/shared/binding.ttrm"),
                "package $pkg\nmodel binding\n\n" + bindings.joinToString("\n") + "\n",
            )
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }
        val recipe = Files.readString(RecipeFixtures.root.resolve("shared-order.ttrp"))

        fun findings(query: String) =
            RecipeFixtures.findings(
                pipeline.plan(recipe.replace("query overdue_invoices per", "query $query per"), "shared-order.ttrp"),
            )

        "the entity that describes the query is found" {
            findings("overdue_invoices").map { it.message }.shouldBeEmpty()
        }

        "two entities that describe one query" {
            val found = findings("described_twice")
            found.map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.REC_105)
            found.single().message shouldContain "`first_view` and `second_view`"
        }

        "a parameter of a query behind an entity that the query reads" {
            val found = findings("over_by_state")
            found.map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.REC_105)
            found.single().message shouldContain "has the parameter `state`"
        }

        "a calendar whose binding names another package is refused with both packages, not as one without a binding" {
            fun said(target: String): List<String> {
                val dir = Files.createTempDirectory("calendar-of-another-package")
                RecipeFixtures.root
                    .resolve("model")
                    .toFile()
                    .copyRecursively(dir.resolve("model").toFile())
                val file = dir.resolve("model/hartland/binding/er2db.ttrm")
                val text = Files.readString(file)
                val bound = "er.entity.date_dim, target: { table: db.dbo.date_dim }"
                check(text.split(bound).size == 2)
                Files.writeString(file, text.replace(bound, "er.entity.date_dim, target: { $target }"))
                val source =
                    """
                    |uses world "hartland.worlds.demo"
                    |import hartland.*
                    |import hartland.automation.*
                    |
                    |recipe {
                    |    key: order.order_number
                    |    candidates placed(out orders) target erp { load(er.entity.order) -> orders }
                    |    context c(in orders, out rows) target erp {
                    |        orders -> calc(days_open = age(since: placed_date))
                    |            -> select(order_number, days_open) -> rows
                    |    }
                    |    decision v(in orders) { orders -> switch { go: true  because: "x" } }
                    |}
                    |
                    """.trimMargin()
                val manifest = TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir)
                val plan = TtrpPipeline(manifest, dir.resolve("model")).plan(source, "inline.ttrp")
                return RecipeFixtures.findings(plan).map { "${it.id.id} ${it.message}" }.distinct()
            }
            said("table: hartland.db.dbo.date_dim").shouldBeEmpty()
            val refused = said("table: bank.db.dbo.date_dim")
            withClue(refused.joinToString("\n")) {
                // `age` stays where it is without a calendar, which is a message of its own.
                refused.single { "TTRP-RES-005" in it }.let {
                    it shouldContain "'bank.db.dbo.date_dim'"
                    it shouldContain "from the package 'hartland'"
                }
            }
        }
    })
