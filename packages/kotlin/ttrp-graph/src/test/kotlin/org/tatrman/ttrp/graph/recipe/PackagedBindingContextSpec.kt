// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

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
    })
