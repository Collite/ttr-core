// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.project.TtrpManifestReader
import java.nio.file.Files
import java.nio.file.Path

/** CG-2: the engine seam is observable in the checker, catalog and manifest v3. */
class EngineAttributesSpec :
    StringSpec({
        fun locate(rel: String): Path {
            var dir: Path? = Path.of("").toAbsolutePath()
            while (dir != null) {
                val candidate = dir.resolve(rel)
                if (Files.exists(candidate)) return candidate
                dir = dir.parent
            }
            error("could not locate $rel")
        }
        val fixture = locate("packages/kotlin/ttrp-frontend/src/test/resources/recipes/hartland-engine")

        fun project(): Path {
            val dir = Files.createTempDirectory("cg2-project")
            Files.walk(fixture).use { paths ->
                paths.forEach { p ->
                    val target = dir.resolve(fixture.relativize(p).toString())
                    if (Files.isDirectory(p)) Files.createDirectories(target) else Files.copy(p, target)
                }
            }
            return dir
        }

        /** The project with its programs: every check of it refuses them, and still reads their deployments. */
        fun programProject(): Path =
            project().also { ProgramFixtures.addTo(it.resolve("models/hartland"), ProgramFixtures.engine) }

        /** What the checker says beside the refusal of programs and of what only a program's deployment has. */
        fun beside(checked: TtrpPipeline.PlanResult) =
            checked.diagnostics.map { it.id.id }.filterNot {
                it in
                    setOf(
                        "TTRP-CUT-019",
                        "TTRP-CUT-020",
                        "TTRP-CUT-021",
                    )
            }

        fun edit(
            dir: Path,
            file: String,
            before: String,
            after: String,
        ) {
            val path = dir.resolve(file)
            val source = Files.readString(path)
            check(before in source)
            Files.writeString(path, source.replace(before, after))
        }

        fun plan(
            dir: Path,
            name: String = "release_order",
        ) = TtrpPipeline(
            TtrpManifestReader.resolve(dir).manifest,
        ).plan(Files.readString(dir.resolve("$name.ttrp")), "$name.ttrp")

        fun build(
            dir: Path,
            name: String = "release_order",
        ) = BundleAssembler("1.0.0").build(
            source = Files.readString(dir.resolve("$name.ttrp")),
            fileName = "$name.ttrp",
            recipeDir = dir,
            pipelineManifest = TtrpManifestReader.resolve(dir).manifest,
            modelsRoot = dir.resolve("models"),
            outDir = Files.createTempDirectory("cg2-bundle"),
        )
        val automation = "models/hartland/automation/automation.ttrm"
        val world = "models/hartland/worlds/demo.ttrm"

        fun worldModel(checked: TtrpPipeline.PlanResult) =
            checked.frontendReport!!
                .modelIndex!!
                .objectsByQname.values
                .filterIsInstance<org.tatrman.ttr.metadata.model.World>()
                .single { it.qname.name == "demo" }

        "startable_by checks every role in a list" {
            val dir = programProject()
            edit(dir, world, "startable_by: role.sales_manager", "startable_by: [role.sales_manager, role.nobody]")
            val result = plan(dir)
            result.ok shouldBe false
            result.diagnostics.single { it.id.id == "TTRP-ACT-002" }.message shouldContain "nobody"
        }
        "malformed startable_by stays fail-closed and the checker refuses it" {
            for (value in listOf("42", "[role.sales_manager, 42]", "sales_manager")) {
                val dir = programProject()
                edit(dir, world, "startable_by: role.sales_manager", "startable_by: $value")
                val checked = plan(dir)
                checked.ok shouldBe false
                checked.diagnostics.any { it.id.id == "TTRP-ACT-002" } shouldBe true
                worldModel(checked).deployment("release_event")!!.startableBy shouldBe emptyList()
            }
        }
        "absent and explicit empty startable_by remain distinct in metadata" {
            for ((entry, expected) in listOf("" to null, "startable_by: []" to emptyList<String>())) {
                val dir = programProject()
                edit(dir, world, "startable_by: role.sales_manager", entry)
                val checked = plan(dir)
                beside(checked).shouldBeEmpty()
                worldModel(checked).deployment("release_event")!!.startableBy shouldBe expected
            }
        }
        "egress_url must be a string" {
            val dir = project()
            edit(dir, world, "egress_url: \"http://process-engine-egress/automation\"", "egress_url: 42")
            val checked = plan(dir)
            checked.ok shouldBe false
            val diagnostic = checked.diagnostics.single { it.id.id == "TTRP-ACT-004" }
            val line = Files.readAllLines(dir.resolve(world))[diagnostic.location.line - 1]
            line.substring(diagnostic.location.column).startsWith("42") shouldBe true
        }
        "action by checks the declared role" {
            val dir = project()
            edit(dir, automation, "by:         role.sales_manager", "by:         role.nobody")
            val result = plan(dir)
            result.ok shouldBe false
            result.diagnostics.single { it.id.id == "TTRP-ACT-001" }.message shouldContain "nobody"
        }
        "approval required without by is ACT-001" {
            val dir = project()
            edit(dir, automation, "by:         role.sales_manager", "")
            val result = plan(dir)
            result.ok shouldBe false
            result.diagnostics.single { it.id.id == "TTRP-ACT-001" }.message shouldContain "release_confirmed"
        }
        "due must be a whole non-negative duration with a supported unit" {
            for (due in listOf("\"tomorrow\"", "-1 days", "1.5 days", "2 bananas")) {
                val dir = project()
                edit(dir, automation, "due:        2 working_days", "due:        $due")
                val result = plan(dir)
                result.ok shouldBe false
                result.diagnostics.any { it.id.id == "TTRP-ACT-003" } shouldBe true
            }
        }
        "the four engine recipes check clean and bundle" {
            for (name in listOf("release_order", "decide_return", "monitor_inbound", "settle")) {
                val dir = project()
                val checked = plan(dir, name)
                checked.diagnostics.shouldBeEmpty()
                checked.ok shouldBe true
                val bundled = build(dir, name)
                bundled.manifest.schemaVersion shouldBe 5
                RunManifest.fromJson(bundled.manifest.toJson()) shouldBe bundled.manifest
            }
        }
    })
