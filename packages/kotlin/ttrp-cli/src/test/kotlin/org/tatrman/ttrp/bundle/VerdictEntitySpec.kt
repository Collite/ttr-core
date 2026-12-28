// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.recipe.RecipeCatalog
import java.nio.file.Files
import java.nio.file.Path

/** The one entity a build generates for a recipe's verdicts: a row per run, step, candidate and matching row. */
class VerdictEntitySpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val fixtures = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes")
        val recipes = locate("packages/kotlin/ttrp-frontend/src/test/resources/recipes")
        val all = listOf("release_order", "decide_return", "monitor_inbound", "settle")

        fun build(
            name: String,
            text: String = Files.readString(recipes.resolve("$name.ttrp")),
        ): BundleAssembler.BundleResult =
            BundleAssembler("1.0.0").build(
                source = text,
                fileName = "$name.ttrp",
                recipeDir = recipes,
                pipelineManifest = TtrpManifest(world = "hartland.worlds.demo", manifestDir = fixtures),
                modelsRoot = fixtures.resolve("model"),
                outDir = Files.createTempDirectory("verdict-entity"),
            )

        fun hero(
            name: String,
            from: Path = fixtures.resolve("hero"),
        ): BundleAssembler.BundleResult {
            val dir = Files.createTempDirectory("hero")
            from.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "")
            val source = dir.resolve("hartland/recipes/$name.ttrp")
            return BundleAssembler("1.0.0").build(
                source = Files.readString(source),
                fileName = source.toString(),
                recipeDir = source.parent,
                pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                modelsRoot = dir,
                outDir = Files.createTempDirectory("hero-bundle"),
            )
        }

        fun catalog(b: BundleAssembler.BundleResult) =
            Files.readString(b.dir.resolve("catalog/${b.manifest.recipe!!.name}_verdict.ttrm"))

        fun entities(b: BundleAssembler.BundleResult) =
            Regex("""def entity (\w+)""").findAll(catalog(b)).map { it.groupValues[1] }.toList()

        /** Each attribute as `name type`, with `key` or `optional` where it is one. */
        fun attributes(b: BundleAssembler.BundleResult) =
            Regex("""def attribute (\w+) \{ type: (\w+)(, optional: true)?(, isKey: true)? }""")
                .findAll(catalog(b))
                .map { m ->
                    listOf(
                        m.groupValues[1],
                        m.groupValues[2],
                        "optional".takeIf { m.groupValues[3].isNotEmpty() },
                        "key".takeIf { m.groupValues[4].isNotEmpty() },
                    ).filterNotNull().joinToString(" ")
                }.toList()

        val twoKeys =
            """
            uses world "hartland.worlds.demo"
            import hartland.*
            import hartland.automation.*

            recipe {
                key: [sales_line.order_number, sales_line.line_no]
                candidates picked(out lines) target erp ${"\"\"\""}sql
                    SELECT l.order_number, l.line_no, l.quantity FROM er.entity.sales_line l
                ${"\"\"\""}
                decision verdict(in lines) {
                    lines -> switch {
                        mode: exclusive
                        many: quantity > 10 because: "many"
                        else: few
                    }
                }
            }
            """.trimIndent()

        val tail =
            listOf("route text optional", "refused text optional", "as_of timestamp", "verdict_reason text optional")
        val end = listOf("parameters_fp text", "run_as text", "written_at timestamp")

        "one key column: the attributes in their order, with the key's five and no more" {
            val b = build("release_order")
            attributes(b) shouldContainExactly
                listOf("run text key", "step text key", "order_number int key", "ordinal int key") + tail + end
            catalog(b) shouldContain "one row per run, step, candidate and matching row"
        }

        "two key columns stand between the step and the ordinal, in the key's order" {
            attributes(build("two_keys", twoKeys)) shouldContainExactly
                listOf("run text key", "step text key", "order_number int key", "line_no int key", "ordinal int key") +
                tail + end
        }

        "the values a rule set names stand after the reason and are optional" {
            val b = hero("release_payment_block")
            attributes(b) shouldContainExactly
                listOf("run text key", "step text key", "block_id int key", "ordinal int key") + tail +
                "amount_owed decimal optional" + end
        }

        "a build writes the one entity, and its manifest names no other" {
            for (b in all.map { build(it) } + hero("release_payment_block")) {
                val name = b.manifest.recipe!!.name
                withClue(name) {
                    entities(b) shouldContainExactly listOf("${name}_verdict")
                    val schema =
                        ObjectMapper()
                            .readTree(
                                Files.readString(b.dir.resolve("manifest.json")),
                            ).at("/recipe/verdictSchema")
                    schema.fieldNames().asSequence().toList() shouldContainExactly listOf("entity", "columns")
                    schema["entity"].asText() shouldBe "${name}_verdict"
                    schema["columns"].map { "${it["name"].asText()} ${it["type"].asText()}" } shouldBe
                        attributes(b).map { it.split(" ").take(2).joinToString(" ") }
                    // the routes still say which contexts they attach
                    if (name == "release_order") {
                        b.manifest.recipe!!
                            .roles.routes
                            .single { it.name == "hold_sales" }
                            .detail shouldContainExactly listOf("shortfall", "price_differences")
                    }
                }
            }
        }

        "a manifest of version 5 with the two side entities is still valid and still read" {
            val text = Files.readString(build("release_order").dir.resolve("manifest.json"))

            fun findings(json: JsonNode) =
                JsonSchemaFactory
                    .getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(javaClass.getResourceAsStream("/schemas/bundle-manifest-v5.schema.json")!!)
                    .validate(json)
                    .map { it.message }
            findings(ObjectMapper().readTree(text)).shouldBeEmpty()
            val before = ObjectMapper().readTree(text)
            (before.at("/recipe/verdictSchema") as ObjectNode)
                .put("detail", "release_order_verdict_detail")
                .put("current", "release_order_verdict_current")
            findings(before).shouldBeEmpty()
            val read = RunManifest.fromJson(before.toString()).recipe!!.verdictSchema
            read.detail shouldBe "release_order_verdict_detail"
            read.current shouldBe "release_order_verdict_current"
        }

        "a recipe reads its own past verdicts as the entity a build writes" {
            for (name in all) {
                val b = build(name)
                val source = Files.readString(recipes.resolve("$name.ttrp"))
                val own = RecipeCatalog.ownEntities(TtrpParser.parseString(source).document!!, "$name.ttrp", null)
                withClue(name) {
                    own.keys shouldBe setOf("${name}_verdict")
                    own.values.single().map { it.name } shouldBe
                        b.manifest.recipe!!
                            .verdictSchema.columns
                            .map { it.name }
                }
            }
        }

        "a recipe that counts its own past verdicts by the run and the key builds" {
            val before = "ON v.line_id = q.line_id AND v.route = 'remind'"
            val source = Files.readString(recipes.resolve("monitor_inbound.ttrp"))
            (before in source) shouldBe true
            val b =
                build(
                    "monitor_inbound",
                    source.replace(before, "$before AND v.step <> '' AND v.ordinal = 0 AND v.refused IS NULL"),
                )
            b.manifest.recipe!!
                .parts!!
                .flatMap { it.columns }
                .map { it.name }
                .containsAll(listOf("run", "step", "ordinal", "refused")) shouldBe true
        }

        /** The files of [from] with the word [column] written as [key]. */
        fun renamed(
            from: Path,
            column: String,
            key: String,
        ): Path {
            val to = Files.createTempDirectory("renamed-key")
            Files.walk(from).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { path ->
                    val target = to.resolve(from.relativize(path))
                    Files.createDirectories(target.parent)
                    Files.writeString(target, Files.readString(path).replace(Regex("\\b$column\\b"), key))
                }
            }
            return to
        }

        /** A recipe with a switch, and a route that attaches a context, whose key column is [key]. */
        fun switchKeyed(key: String): BundleAssembler.BundleResult =
            BundleAssembler("1.0.0").build(
                source =
                    Files.readString(fixtures.resolve("base-order.ttrp")).replace(Regex("\\border_number\\b"), key),
                fileName = "named_key.ttrp",
                recipeDir = recipes,
                pipelineManifest = TtrpManifest(world = "hartland.worlds.demo", manifestDir = fixtures),
                modelsRoot = renamed(fixtures.resolve("model"), "order_number", key),
                outDir = Files.createTempDirectory("named-key-out"),
            )

        /** A recipe with a rule set, whose key column is [key]. */
        fun rulesKeyed(key: String) = hero("release_payment_block", renamed(fixtures.resolve("hero"), "block_id", key))

        fun refusesKey(
            key: String,
            build: (String) -> BundleAssembler.BundleResult,
            message: String = "key column `$key` has the name `$key`",
        ) = withClue(key) {
            val refused = shouldThrow<BundleAssembler.BundleRefused> { build(key) }
            refused.diagnostics.single().id shouldBe TtrpDiagnosticId.REC_000
            refused.message!! shouldContain message
        }

        "a key column cannot have a name of the entity's own" {
            // the switch itself writes the first two, and refuses them before the entity is made
            for (key in listOf("route", "verdict_reason")) {
                refusesKey(key, ::switchKeyed, "the decision's rows carry a `$key` column")
                refusesKey(key, ::rulesKeyed)
            }
            for (key in OWN - setOf("route", "verdict_reason")) refusesKey(key, ::switchKeyed)
        }

        "a key column cannot be named as the column a detail row names its context by" {
            refusesKey("context", ::switchKeyed)
            refusesKey("context", ::rulesKeyed)
        }

        "a key column cannot be named as a column of the rule set's island" {
            refusesKey("because", ::rulesKeyed)
            for (key in listOf("ttr_refused", "ttr_refused_names", "ttr_explain", "ttr_other")) {
                refusesKey(key, ::rulesKeyed, "key column `$key` has the name `ttr_…`")
            }
        }

        "the case of a key column's name makes no difference" {
            refusesKey("Context", ::switchKeyed, "key column `Context` has the name `context`")
            refusesKey("Run_As", ::switchKeyed, "key column `Run_As` has the name `run_as`")
            refusesKey("Because", ::rulesKeyed, "key column `Because` has the name `because`")
            refusesKey("TTR_refused", ::rulesKeyed, "key column `TTR_refused` has the name `ttr_…`")
        }

        "a rule set cannot set a value named as a key column, whatever the case" {
            val refused = shouldThrow<BundleAssembler.BundleRefused> { rulesKeyed("Amount_owed") }
            refused.diagnostics.single().id shouldBe TtrpDiagnosticId.REC_104
            refused.message!! shouldContain "sets a value `amount_owed`, and `Amount_owed` is a key column"
        }

        "a key column of another name stays in every keyed output, once" {
            for (key in listOf("row_no", "truncated", "because", "ttr_refused")) {
                withClue(key) {
                    val keyed =
                        switchKeyed(key)
                            .manifest.islands
                            .flatMap { it.outputs.orEmpty() }
                            .filter { it.keyed == true }
                    keyed.any { it.port == "hold_ar.overdue" } shouldBe true
                    keyed.forEach { o -> o.columns.orEmpty().count { it.name.equals(key, true) } shouldBe 1 }
                }
            }
        }

        "a context a route attaches may have a column `run` or `truncated`" {
            val base = Files.readString(fixtures.resolve("base-order.ttrp"))
            val source =
                base.replace(
                    "SELECT o.order_number, i.invoice_id FROM orders o",
                    "SELECT o.order_number, i.invoice_id, i.issued AS run, i.amount AS truncated FROM orders o",
                )
            (source != base) shouldBe true
            attributes(build("detail_probe", source)) shouldContainExactly
                listOf("run text key", "step text key", "order_number int key", "ordinal int key") + tail + end
        }
    })

private val OWN =
    listOf(
        "run",
        "step",
        "ordinal",
        "route",
        "refused",
        "as_of",
        "verdict_reason",
        "parameters_fp",
        "run_as",
        "written_at",
    )
