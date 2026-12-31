// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files

/** `review` of a deployment names routes, and only a build of the whole project knows which routes there are. */
class ReviewedRoutesSpec :
    StringSpec({
        val header = "uses world \"hartland.worlds.hero\"\nimport hartland.*\nimport hartland.automation.*\n"
        val hero = "    def deployment release_blocked_order {"
        val ofTheHero = listOf("hand_over", "keep", "not_active", "release")

        /** `review` with each of [routes] on a line of its own. */
        fun review(routes: Array<out String>) =
            routes.joinToString(",\n", "review: {\n", "\n        }") { "            $it: released_sample" }

        /** A deployment of the recipe or the workflow [piece], under its name. */
        fun deployment(
            kind: String,
            piece: String,
            vararg routes: String,
        ) = "    def deployment $piece {\n        $kind: $piece,\n        run_as: identity.automation_decider,\n" +
            "        deadline: 10 minutes,\n        ${review(routes)}\n    }\n"

        /** The world, whose own deployment reviews [routes], with [more] deployments in front of it. */
        fun ModelProject.world(
            vararg routes: String,
            more: String = "",
        ) {
            val (before, after) = Files.readString(root.resolve(ModelProject.WORLD)).split(hero)
            val changed = after.replace(Regex("review: \\{[^}]*}")) { review(routes) }
            write(ModelProject.WORLD, before + more + hero + changed)
        }

        /** The lines of the world on which [route] stands. */
        fun ModelProject.linesOf(route: String): List<Int> =
            Files.readString(root.resolve(ModelProject.WORLD)).lines().mapIndexedNotNull { i, line ->
                (i + 1).takeIf { line.trim().startsWith("$route: ") }
            }

        fun ModelProject.errors(): List<Finding> =
            ModelRepository.inDirectory { ModelRepository.open(root, "ttrp check").compile(it) }.errors

        /** The routes that an error offers: whatever it has in backticks, but the entry that it is about. */
        fun Finding.offers(): List<String> = Regex("`([a-z_]+)`").findAll(message).map { it.groupValues[1] }.toList()

        /** The one error of the project: [route] in the review of [deployment], where only [routes] can be taken. */
        fun ModelProject.refuses(
            deployment: String,
            route: String,
            routes: List<String>,
        ) {
            val found = errors()
            withClue(found.joinToString("\n") { it.render() }) {
                val error = found.single()
                error.id shouldBe "ttr/automation-unknown-reference"
                error.file shouldBe "${root.toRealPath().resolve(ModelProject.WORLD)}"
                linesOf(route) shouldContainExactly listOf(error.line)
                error.message shouldContain "deployment '$deployment'"
                error.message shouldContain "`review.$route:`"
                error.offers() shouldContainExactly routes
            }
        }

        fun ModelProject.isClean() {
            val found = errors()
            withClue(found.joinToString("\n") { it.render() }) { found.shouldBeEmpty() }
        }

        fun ModelProject.workflow(
            name: String,
            schemas: String,
            steps: String,
        ) = write(
            "hartland/workflows/$name.ttrp",
            "$header\n$schemas\nworkflow $name {\n    request: ${name}_in\n    result:  ${name}_out\n\n$steps\n}\n",
        )

        fun schemas(name: String) = "def schema ${name}_in  { order: int }\ndef schema ${name}_out { blocks: int }\n"

        /** Decides inside a loop, and has no other decision. */
        fun ModelProject.lookAtEach() =
            workflow(
                "look_at_order",
                schemas("look_at_order"),
                """
                |    blocks := call read_blocks_of_order(order_number: request.order)
                |    per_block := for each block in blocks {
                |        there := decide still_blocked(block_id: block.block_id)
                |    }
                |    let n := count(blocks)
                |    return { blocks: n }
                """.trimMargin(),
            )

        "the project as it is reviews routes that its recipes can decide" {
            ModelProject.with {
                build().statusCode shouldBe 0
                val decided =
                    listOf("comment", "payment", "stock").flatMap { type ->
                        val manifest = Files.readString(bundles.resolve("release_${type}_block.bundle/manifest.json"))
                        val whole = Json.parseToJsonElement(manifest).jsonObject
                        val recipe = whole.getValue("recipe").jsonObject
                        val roles = recipe.getValue("roles").jsonObject
                        roles.getValue("routes").jsonArray.map {
                            it.jsonObject
                                .getValue("name")
                                .jsonPrimitive.content
                        }
                    }
                decided.distinct().sorted() shouldContainExactly ofTheHero
                val world = Files.readString(root.resolve(ModelProject.WORLD))
                val review = requireNotNull(Regex("review: \\{([^}]*)}").find(world)).groupValues[1]
                val reviewed = review.split(',').map { it.substringBefore(':').trim() }.filter { it.isNotEmpty() }
                reviewed.shouldNotBeEmpty()
                decided shouldContainAll reviewed
            }
        }

        "a route that nothing decides ends the build, at its line, with the routes that there are" {
            ModelProject.with {
                world("released")
                val r = build()
                withClue(r.output) { r.statusCode shouldBe 1 }
                r.output shouldContain "hero.ttrm:${linesOf("released").single()}:"
                r.output shouldContain "`review.released:`"
                for (route in ofTheHero) r.output shouldContain "`$route`"
                built().shouldBeEmpty()
                refuses("release_blocked_order", "released", ofTheHero)
                world("release")
                withClue(build().output) { built().shouldNotBeEmpty() }
            }
        }

        "every route of the recipes that a workflow asks may be reviewed, and none of a rule set below them" {
            ModelProject.with {
                world(*ofTheHero.toTypedArray())
                isClean()
                // `block_state` decides it, and the rule set that asks `block_state` makes other routes of it.
                world("release", "active")
                refuses("release_blocked_order", "active", ofTheHero)
            }
        }

        "each wrong route is an error of its own, and a right one beside them is none" {
            ModelProject.with {
                world("released", "keep", "kept")
                errors().map { it.line } shouldContainExactly linesOf("released") + linesOf("kept")
            }
        }

        "a deployment of a recipe has the routes of that recipe alone" {
            ModelProject.with {
                world("release", more = deployment("recipe", "still_blocked", "active"))
                isClean()
            }
            ModelProject.with {
                world("release", more = deployment("recipe", "still_blocked", "keep"))
                refuses("still_blocked", "keep", listOf("active", "hand_over", "not_active"))
            }
        }

        "a route that only an `else` names is a route, of a rule set and of a recipe's own switch" {
            ModelProject.with {
                val rule = "hartland/rules/overdue_invoice.ttrp"
                change(rule, "else                  : keep ", "else                  : ask_sales ")
                world("ask_sales")
                isClean()
            }
            ModelProject.with {
                write(
                    "hartland/recipes/still_there.ttrp",
                    header + "import hartland.model.*\n" +
                        """
                        |
                        |recipe {
                        |    key: order_block.block_id
                        |
                        |    candidates blocks(out blocks) target erp ${"\"\"\""}sql
                        |        SELECT b.block_id, b.state FROM er.entity.order_block b
                        |    ${"\"\"\""}
                        |
                        |    decision verdict(in blocks) {
                        |        blocks -> switch {
                        |            mode: exclusive
                        |            there: state = 'active'    because: "the block is active"
                        |            else:  look_again          because: "somebody has to look"
                        |        }
                        |    }
                        |}
                        |
                        """.trimMargin(),
                )
                world("release", more = deployment("recipe", "still_there", "there", "look_again"))
                isClean()
                val text = Files.readString(root.resolve(ModelProject.WORLD))
                write(ModelProject.WORLD, text.replace("look_again:", "look_again_later:"))
                refuses("still_there", "look_again_later", listOf("look_again", "there"))
            }
        }

        "a decision inside a loop counts" {
            ModelProject.with {
                lookAtEach()
                world("release", more = deployment("workflow", "look_at_order", "not_active"))
                isClean()
            }
            ModelProject.with {
                lookAtEach()
                world("release", more = deployment("workflow", "look_at_order", "release"))
                errors().single().offers() shouldContainExactly listOf("active", "hand_over", "not_active")
            }
        }

        "what a workflow runs with `do` decides for it too: inside a loop, and two levels down" {
            fun ModelProject.twoOrders() =
                workflow(
                    "release_two_orders",
                    "def schema release_two_orders_in  { order: int, other_order: int }\n" +
                        "def schema release_two_orders_out { outcome: text }\n",
                    """
                    |    one := do release_order(order: request.order)
                    |    if request.other_order > 0 {
                    |        two := do release_order(order: request.other_order)
                    |    }
                    |    return { outcome: one.outcome }
                    """.trimMargin(),
                )
            // `release_order` decides nothing itself; it runs `release_blocked_order` for each block.
            for (piece in listOf("release_order", "release_two_orders")) {
                ModelProject.with {
                    twoOrders()
                    world("release", more = deployment("workflow", piece, *ofTheHero.toTypedArray()))
                    isClean()
                }
                ModelProject.with {
                    twoOrders()
                    world("release", more = deployment("workflow", piece, "released"))
                    refuses(piece, "released", ofTheHero)
                }
            }
        }

        "a workflow that decides itself has its own routes and those of what it runs" {
            fun ModelProject.releaseAndLook(vararg routes: String) {
                workflow(
                    "release_and_look",
                    "def schema release_and_look_in  { order: int, other_block: int }\n" +
                        "def schema release_and_look_out { outcome: text }\n",
                    """
                    |    there := decide still_blocked(block_id: request.other_block)
                    |    one := do release_order(order: request.order)
                    |    return { outcome: one.outcome }
                    """.trimMargin(),
                )
                world("release", more = deployment("workflow", "release_and_look", *routes))
            }
            ModelProject.with {
                releaseAndLook("active", "release")
                isClean()
            }
            ModelProject.with {
                releaseAndLook("released")
                refuses("release_and_look", "released", listOf("active") + ofTheHero)
            }
        }

        "a workflow that decides nothing has no route to review, and the error says so" {
            ModelProject.with {
                world("release", more = deployment("workflow", "format_release", "handed_over"))
                val error = errors().single()
                error.message shouldContain "deployment 'format_release'"
                error.message shouldContain "`review.handed_over:`"
                error.message shouldContain "decides nothing"
            }
        }

        "a deployment whose piece has an error of its own gets no second one, and the others are checked" {
            ModelProject.with {
                // `release_order` runs the workflow that asks the broken recipe: two steps below its deployment.
                val more =
                    deployment("recipe", "still_blocked", "keep") + deployment("workflow", "release_order", "released")
                world("released", more = more)
                change(ModelProject.PAYMENT, "tolerance: :invoice_tolerance", "tolerance: :invoice_allowance")
                val found = errors()
                withClue(found.joinToString("\n") { it.render() }) {
                    found.filter { "invoice_allowance" in it.message }.shouldNotBeEmpty()
                    found.filter { "review." in it.message }.map { it.line } shouldContainExactly linesOf("keep")
                }
            }
        }

        "a deployment of a workflow that nobody writes, or of two that run each other, is not looked at" {
            ModelProject.with {
                world("released")
                change(ModelProject.WORLD, "workflow: release_blocked_order,\n", "workflow: release_blocks,\n")
                errors().single().message shouldContain "release_blocks"
            }
            ModelProject.with {
                for ((one, other) in listOf("ping" to "pong", "pong" to "ping")) {
                    workflow(
                        one,
                        schemas(one),
                        "    x := do $other(order: request.order)\n    return { blocks: x.blocks }",
                    )
                }
                world("release", more = deployment("workflow", "ping", "released"))
                val found = errors()
                found.map { it.id } shouldContainAll listOf("TTRP-WF-020")
                found.filter { "review." in it.message }.shouldBeEmpty()
            }
        }

        "the deployments of every world of the project are checked, whichever the project names" {
            ModelProject.with {
                world("release")
                val trial =
                    Files
                        .readString(root.resolve(ModelProject.WORLD))
                        .replace("def world hero {", "def world trial {")
                        .replace("release: released_sample", "released: released_sample")
                write("hartland/worlds/trial.ttrm", trial)
                val error = errors().single()
                error.file shouldBe "${root.toRealPath().resolve("hartland/worlds/trial.ttrm")}"
                error.offers() shouldContainExactly ofTheHero
            }
        }

        // Which recipes a workflow asks, and what they decide, is known only when all of them are compiled.
        "the check and the build of one document do not look at the routes" {
            ModelProject.with {
                world("released")
                for (command in listOf(listOf("check"), listOf("build", "--out", "$bundles"))) {
                    val r = run(*command.toTypedArray(), "$root/${ModelProject.PAYMENT}")
                    withClue(r.output) { r.statusCode shouldBe 0 }
                    r.output shouldNotContain "review."
                }
            }
        }
    })
