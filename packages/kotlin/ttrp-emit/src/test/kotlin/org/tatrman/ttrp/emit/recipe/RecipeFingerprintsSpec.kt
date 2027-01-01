// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.emit.GoldenSupport
import java.nio.file.Files

/**
 * An approval is given to a recipe's `text` fingerprint, so a change of the compiler that moves one asks the owner of
 * the recipe for the approval again. This holds them still (`src/test/golden/recipes/fingerprints.txt`): a change that
 * moves one says so in the changelog, and why it has to.
 */
class RecipeFingerprintsSpec :
    StringSpec({
        "the recipes' `text` fingerprints stay, so their approvals hold" {
            val kotlin = RecipeFixtures.root.parent.parent.parent.parent.parent.parent
            val files =
                listOf(RecipeFixtures.shared, RecipeFixtures.shared.resolve("hartland-engine"), RecipeFixtures.root)
                    .flatMap { dir -> Files.list(dir).use { all -> all.filter { "$it".endsWith(".ttrp") }.toList() } }
            val lines =
                files.mapNotNull { file ->
                    val plan = RecipeFixtures.plan(Files.readString(file), file.fileName.toString())
                    // The others of the folder are programs, or need another model.
                    val recipe = plan.recipe?.takeIf { plan.ok } ?: return@mapNotNull null
                    "${kotlin.relativize(
                        file,
                    )} ${RecipeFingerprints.of(plan, recipe, recipe.protocol, recipe.asOf).text}"
                }
            withClue(lines) { lines.size shouldBe 11 }
            GoldenSupport.assertMatchesGolden(lines.sorted().joinToString("\n"), "recipes/fingerprints.txt")
        }
    })
