// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import org.tatrman.ttr.semantics.RemovedConstructs
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * AU-core CG (D-142) T1 — a recipe build refuses every orchestration construct the grammar cut removed: one
 * `TTRP-CUT-nnn` per occurrence, at the construct, with the engine replacement as its suggestion. The planted model is
 * the Core fixture model as cut plus at least one of each removed construct; the same recipes over the
 * model as cut check clean ([RecipeCheckerSpec]).
 */
class RemovedConstructSpec :
    StringSpec({
        /** The Core fixture model, copied, with [world] appended to `def world demo` and [automation] as `cut.ttrm`. */
        fun planted(
            world: String,
            automation: String?,
        ): Path {
            val root = Files.createTempDirectory("cut-planted")
            val src = RecipeFixtures.root.resolve("model")
            Files.walk(src).use { paths ->
                paths.forEach { p ->
                    val dst = root.resolve("model").resolve(src.relativize(p).toString())
                    if (Files.isDirectory(p)) Files.createDirectories(dst) else Files.copy(p, dst)
                }
            }
            val demo = root.resolve("model/hartland/worlds/demo.ttrm")
            val text = Files.readString(demo)
            Files.writeString(demo, text.substring(0, text.lastIndexOf('}')) + world + "}\n")
            automation?.let { Files.writeString(root.resolve("model/hartland/automation/cut.ttrm"), it) }
            return root
        }

        /** [recipe] with an `actions` block again, whose wiring has [extra] beside its arguments. */
        fun withActions(
            recipe: String,
            extra: String,
        ) = recipe.trimEnd().removeSuffix("}") +
            "\n    actions {\n        verdict.release -> release { order: order_number$extra }\n    }\n}\n"

        val everyWorldCut =
            """
            |    def deployment cut_native  { program: morning_release, target: native, run_as: caller, trigger: schedule "06:00 Europe/Prague" }
            |    def deployment cut_connect { program: morning_release, target: n8n, run_as: caller, connectors: { deliver: "smtp" } }
            |    def process cut_flow { instance: order.order_number, steps: [ def step s { program: morning_release, port: key } ] }
            |    def deployment cut_proc    { process: cut_flow, target: n8n, run_as: caller }
            |    def deployment cut_start   { program: morning_release, target: n8n, run_as: caller, startable_by: role.sales_manager, debug: true }
            |    def grant { who: role.ops, program: *, as: author }
            |
            """.trimMargin()

        val everyAutomationCut =
            """
            |package hartland.automation
            |model automation
            |
            |def program cut_program { recipe: release_order, port: event, event: schema.cut_event, mode: on_event,
            |                          as_of: event, deliver: immediate, schedule: "06:00 Europe/Prague", ask_due: 2 days }
            |def schema cut_event { columns: [def column order_number { type: order.order_number }] }
            |def action cut_mail  { columns: [def column order { type: order.order_number }], sinks: { native: deliver }, approval: none }
            |def action cut_task  { columns: [def column order { type: order.order_number }], sinks: { native: task }, approval: required,
            |                       on_due: hold { order: order, department: "Sales" } }
            |def action cut_start { columns: [def column order { type: order.order_number }], sinks: { native: start }, approval: none }
            |def action cut_emit  { columns: [def column order { type: order.order_number }], sinks: { native: emit }, approval: none }
            |def service cut_service { request: cut_event, response: cut_event }
            |def approval program { by: role.cut_role }
            |def role cut_role    { resolve: keycloak_group "cut", delivery: { email: "cut@hartland.example" } }
            |
            """.trimMargin()

        fun plan(
            root: Path,
            source: String,
            fileName: String,
        ) = TtrpPipeline(TtrpManifest(world = "hartland.worlds.demo", manifestDir = root), root.resolve("model"))
            .plan(source, fileName)

        fun cut(r: TtrpPipeline.PlanResult) = r.diagnostics.filter { it.id.id.startsWith("TTRP-CUT-") }

        "a model with removed constructs fails the recipe: one TTRP-CUT per occurrence, with the replacement" {
            val root = planted(everyWorldCut, everyAutomationCut)
            val source =
                withActions(
                    Files.readString(RecipeFixtures.shared.resolve("release_order.ttrp")),
                    ", on_due: hold { order: order_number, department: \"Sales\" }",
                ).replace(
                    "    context overdue(",
                    "    context cut_call(in orders, out rows) call cut_service\n\n    context overdue(",
                )
            val r = plan(root, source, "release_order.ttrp")
            r.ok shouldBe false
            cut(r).map { it.id.id } shouldContainExactlyInAnyOrder
                listOf(
                    "TTRP-CUT-001", // def process cut_flow
                    "TTRP-CUT-002", // cut_proc { process: … } — a deployment that does not load (no `program:`)
                    "TTRP-CUT-003", // cut_native { trigger: … }
                    "TTRP-CUT-004", // cut_native { target: native }
                    "TTRP-CUT-005", // cut_connect { connectors: … }
                    "TTRP-CUT-006", // cut_program { deliver: … }
                    "TTRP-CUT-007", // cut_program { schedule: … }
                    "TTRP-CUT-008", // cut_program { ask_due: … }
                    "TTRP-CUT-009", // cut_program { port: event }
                    "TTRP-CUT-010", // cut_program { event: … }
                    "TTRP-CUT-011", // cut_mail { sinks.native: deliver }
                    "TTRP-CUT-012", // cut_task { sinks.native: task }
                    "TTRP-CUT-013", // cut_start { sinks.native: start }
                    "TTRP-CUT-014", // cut_emit { sinks.native: emit }
                    "TTRP-CUT-015", // cut_task { on_due: … }
                    "TTRP-CUT-015", // the recipe's wiring `on_due:`
                    "TTRP-CUT-016", // cut_role { delivery: … }
                    "TTRP-CUT-017", // def service cut_service
                    "TTRP-CUT-018", // the recipe's `call` island
                    "TTRP-CUT-019", // def program cut_program
                    "TTRP-CUT-020", // cut_native { program: … }
                    "TTRP-CUT-020", // cut_connect { program: … }
                    "TTRP-CUT-020", // cut_start { program: … }
                    "TTRP-CUT-021", // cut_start { startable_by: … }
                    "TTRP-CUT-022", // cut_start { debug: … }
                    "TTRP-CUT-023", // the grant's `program:`
                    "TTRP-CUT-024", // the recipe's `actions` block
                    "TTRP-CUT-026", // def approval program
                )
            for (d in cut(r)) {
                d.severity shouldBe Severity.ERROR
                val since =
                    when {
                        d.id.id in listOf("TTRP-CUT-024", "TTRP-CUT-025") -> "TTR-P 0.9"
                        d.id.id >= "TTRP-CUT-017" -> "grammar 0.23"
                        else -> "grammar 0.22"
                    }
                d.message shouldContain "removed in $since"
                d.suggestedAlternative shouldBe
                    RemovedConstructs.Cut.entries
                        .single { "TTRP-${it.ref}" == d.id.id }
                        .replacement
            }
            cut(r).single { it.id == TtrpDiagnosticId.CUT_001 }.let {
                it.message shouldContain "process `cut_flow`"
                it.location.file shouldEndWith "demo.ttrm"
            }
            val at = { id: TtrpDiagnosticId -> cut(r).single { it.id == id } }
            at(TtrpDiagnosticId.CUT_017).message shouldContain "service `cut_service`"
            at(TtrpDiagnosticId.CUT_018).message shouldContain "`cut_call`"
            at(TtrpDiagnosticId.CUT_018).location.file shouldEndWith "release_order.ttrp"
            at(TtrpDiagnosticId.CUT_019).message shouldContain "program `cut_program`"
            at(TtrpDiagnosticId.CUT_023).location.file shouldEndWith "demo.ttrm"
            cut(r)
                .filter {
                    it.id == TtrpDiagnosticId.CUT_015
                }.map { it.location.file.substringAfterLast('/') } shouldContainExactlyInAnyOrder
                listOf("cut.ttrm", "release_order.ttrp")
        }

        "a half-migrated world (its process deleted, the deployment left) still fails, each cut at its own entry" {
            val line =
                "    def deployment cut_left { process: gone_flow, target: native, run_as: caller, " +
                    "trigger: schedule \"06:00 Europe/Prague\" }"
            val root = planted("$line\n", null)
            val r =
                plan(root, Files.readString(RecipeFixtures.shared.resolve("release_order.ttrp")), "release_order.ttrp")
            r.ok shouldBe false
            cut(r).map { it.id.id } shouldContainExactly listOf("TTRP-CUT-002", "TTRP-CUT-004", "TTRP-CUT-003")
            val at = Files.readAllLines(root.resolve("model/hartland/worlds/demo.ttrm")).indexOf(line) + 1
            for ((d, entry) in cut(r).zip(listOf("process:", "native", "trigger:"))) {
                d.message shouldContain "deployment `cut_left`"
                d.location.file shouldEndWith "demo.ttrm"
                d.location.line shouldBe at
                d.location.column shouldBe line.indexOf(entry)
            }
        }

        "a removed construct in a world other than the manifest's fails the recipe too, located in that world" {
            val root = planted("", null)
            val other =
                listOf(
                    "package hartland.worlds",
                    "model world",
                    "",
                    "def world other {",
                    "    def executor x { extends: n8n_l1 }",
                    "    def process other_flow { instance: order.order_number, steps: [ def step s { program: " +
                        "morning_release, port: key } ] }",
                    "    def deployment o1 { program: morning_release, target: x, run_as: caller, " +
                        "trigger: schedule \"06:00 Europe/Prague\" }",
                    "    def deployment o2 { program: morning_release, target: native, run_as: caller }",
                    "}",
                )
            Files.write(root.resolve("model/hartland/worlds/other.ttrm"), other)
            val r =
                plan(root, Files.readString(RecipeFixtures.shared.resolve("release_order.ttrp")), "release_order.ttrp")
            r.ok shouldBe false
            val expected =
                listOf(
                    Triple("TTRP-CUT-001", "process `other_flow`", "def process"),
                    Triple("TTRP-CUT-020", "deployment `o1`", "program:"),
                    Triple("TTRP-CUT-003", "deployment `o1`", "trigger:"),
                    Triple("TTRP-CUT-020", "deployment `o2`", "program:"),
                    Triple("TTRP-CUT-004", "deployment `o2`", "native"),
                )
            cut(r).map { it.id.id } shouldContainExactlyInAnyOrder expected.map { it.first }
            for ((id, what, entry) in expected) {
                val d = cut(r).single { it.id.id == id && what in it.message }
                val line = other.indexOfFirst { it.contains(what.substringAfter('`').substringBefore('`') + " {") }
                d.message shouldContain what
                d.location.file shouldEndWith "other.ttrm"
                d.location.line shouldBe line + 1
                d.location.column shouldBe other[line].indexOf(entry)
            }
        }

        "a program still on `port: event` is refused once: its event column reads are not REC-020 as well" {
            fun reader(port: String) =
                """
                |package hartland.automation
                |model automation
                |
                |def program cut_event_reader { recipe: cut_event_reader, $port, mode: on_event, as_of: event }
                |def schema cut_event { columns: [def column order_number { type: order.order_number }] }
                |
                """.trimMargin()
            val source =
                Files
                    .readString(RecipeFixtures.root.resolve("base-order.ttrp"))
                    .replace("hold_ar: n_due > 0 ", "hold_ar: n_due > 0 and order_number = :order_number ")
            val stale =
                plan(planted("", reader("port: event, event: schema.cut_event")), source, "cut_event_reader.ttrp")
            cut(stale).map { it.id.id } shouldContainExactlyInAnyOrder
                listOf("TTRP-CUT-009", "TTRP-CUT-010", "TTRP-CUT-019")
            stale.diagnostics.filter { it.id == TtrpDiagnosticId.REC_020 }.shouldBeEmpty()
            // control: the same read under a program that binds nothing is REC-020
            val none = plan(planted("", reader("port: none")), source, "cut_event_reader.ttrp")
            cut(none).map { it.id.id } shouldContainExactly listOf("TTRP-CUT-019")
            none.diagnostics.map { it.id } shouldContain TtrpDiagnosticId.REC_020
            // a quoted `port: "event"` is not the removed construct (no CUT-009), so it silences nothing either
            val quoted = plan(planted("", reader("port: \"event\"")), source, "cut_event_reader.ttrp")
            cut(quoted).map { it.id.id } shouldContainExactly listOf("TTRP-CUT-019")
            quoted.ok shouldBe false
            quoted.diagnostics.map { it.id } shouldContain TtrpDiagnosticId.REC_020
        }

        "a recipe's actions block is refused once, at the block, whatever it wires" {
            val source = withActions(Files.readString(RecipeFixtures.root.resolve("base-order.ttrp")), "")
            val d = cut(RecipeFixtures.plan(source, "base-order.ttrp")).single()
            d.id.id shouldBe "TTRP-CUT-024"
            d.severity shouldBe Severity.ERROR
            d.message shouldContain "removed in TTR-P 0.9"
            d.suggestedAlternative shouldBe "a workflow, which calls a `def operation` on the decision's route"
            d.location.line shouldBe source.lines().indexOfFirst { it.trim() == "actions {" } + 1
        }

        "a recipe's `turn` island is refused at the island and names the LLM call" {
            val r = RecipeFixtures.negative("cut-025-turn.ttrp")
            r.ok shouldBe false
            val d = cut(r).single { it.id.id == "TTRP-CUT-025" }
            d.message shouldContain "`care`"
            d.message shouldContain "removed in TTR-P 0.9"
            d.suggestedAlternative shouldBe "`llm <def llm_call> per candidate`"
        }

        "the hero recipes over the model as cut say nothing of removed constructs" {
            for (f in RecipeFixtures.SEVENTEEN) cut(RecipeFixtures.sharedRecipe(f)).shouldBeEmpty()
        }
    })
