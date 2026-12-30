// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files

/** A recipe over a model whose bindings write the package in front of every entity and attribute. */
class PackagedBindingRecipeSpec :
    StringSpec({
        val pipeline by lazy {
            val dir = Files.createTempDirectory("recipes-with-packaged-bindings")
            RecipeFixtures.root
                .resolve("model")
                .toFile()
                .copyRecursively(dir.resolve("model").toFile())
            val binding = dir.resolve("model/hartland/binding/er2db.ttrm")
            val before = Files.readString(binding)
            val after = before.replace(Regex("(entity|attribute): er\\."), "$1: hartland.er.")
            check(after != before && ": er.entity." !in after)
            Files.writeString(binding, after)
            TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = dir), dir.resolve("model"))
        }

        /** Both plans of a recipe, over the model as it is and over the other one: they say and read the same. */
        fun same(
            source: String,
            name: String,
        ): TtrpPipeline.PlanResult {
            val plain = RecipeFixtures.plan(source, name)
            val named = pipeline.plan(source, name)
            named.diagnostics.map { "${it.id.id} ${it.message}" } shouldBe
                plain.diagnostics.map { "${it.id.id} ${it.message}" }
            named.graph!!
                .loadSources.values
                .toList() shouldBe
                plain.graph!!
                    .loadSources.values
                    .toList()
            return named
        }

        fun recipe(
            entity: String,
            key: String,
            context: String,
        ) = """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*
            recipe {
                key: $entity.$key
                candidates found(out rows) target erp { load(er.entity.$entity) -> rows }
                $context
                decision v(in rows) { rows -> switch { go: true  because: "x" } }
            }
            """.trimIndent()

        for (name in RecipeFixtures.SEVENTEEN) {
            "$name has the same statements" {
                val source = Files.readString(RecipeFixtures.shared.resolve(name))
                val named = same(source, name)
                RecipeStatements.plan(named).shouldNotBeEmpty()
                RecipeStatements.plan(named) shouldBe RecipeStatements.plan(RecipeFixtures.sharedRecipe(name))
            }
        }

        "an entity that the world declares writable is read from its table and not as one that its storage holds" {
            val source =
                same(recipe("reorder_proposal", "proposal_id", ""), "proposals.ttrp")
                    .graph!!
                    .loadSources.values
                    .single()
            source.unbound shouldBe false
            source.columns.single { it.name == "item" }.physical shouldBe "rp_item_sk"
        }

        "a time column that only a foreign key leads to the calendar" {
            val stock =
                "context c(in rows, out late) target erp {\n" +
                    "load(er.entity.inventory) -> within(as_of_date, from: :as_of - weeks(4), to: :as_of) " +
                    "-> join(right: rows, kind: inner, on: left.warehouse = right.fulfilling_warehouse) -> late\n}"
            same(recipe("order", "order_number", stock), "stock.ttrp").ok shouldBe true
        }
    })
