// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttrp.emit.recipe.ForeignRecipeCompiler
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * The four recipes that release a blocked order, compiled to bundles of the manifest's version 5: every field of the
 * head and of the recipe is read from the written file, and a change of a piece they name moves that piece alone.
 */
class HeroRecipeBundleSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val hero = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero")
        val names = listOf("release_comment_block", "release_payment_block", "release_stock_block", "still_blocked")

        /** The project as a folder of its own, with the changes a test makes to its files. */
        fun build(
            name: String,
            vararg changes: Triple<String, String, String>,
        ): BundleAssembler.BundleResult {
            val dir = Files.createTempDirectory("hero")
            hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "")
            for ((file, before, after) in changes) {
                val text = Files.readString(dir.resolve(file))
                check(text.split(before).size == 2) { "$before is not once in $file" }
                Files.writeString(dir.resolve(file), text.replace(before, after))
            }
            val source = dir.resolve("hartland/recipes/$name.ttrp")
            return try {
                BundleAssembler("1.0.0").build(
                    source = Files.readString(source),
                    fileName = source.toString(),
                    recipeDir = source.parent,
                    pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                    modelsRoot = dir,
                    outDir = Files.createTempDirectory("hero-bundle"),
                )
            } catch (e: BundleAssembler.BundleRefused) {
                error("$name: " + e.diagnostics.joinToString("\n") { "${it.id.id} ${it.location.line}: ${it.message}" })
            }
        }

        fun json(b: BundleAssembler.BundleResult): JsonObject =
            Json.parseToJsonElement(Files.readString(b.dir.resolve("manifest.json"))).jsonObject

        fun JsonObject.o(vararg path: String) = path.fold(this) { o, k -> o.getValue(k).jsonObject }

        fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content

        fun JsonObject.uses() =
            getValue("uses").jsonArray.map { it.jsonObject.s("kind") + " " + it.jsonObject.s("name") }

        for (name in names) {
            "$name: its manifest is the reviewed one, and its schema's" {
                val b = build(name)
                val text = Files.readString(b.dir.resolve("manifest.json"))
                val golden = locate("packages/kotlin/ttrp-cli/src/test/resources/fixtures").resolve("hero/$name.json")
                if (System.getProperty("updateGolden") == "true") {
                    Files.createDirectories(golden.parent)
                    Files.writeString(golden, text)
                }
                text shouldBe Files.readString(golden)
                RunManifest.fromJson(text) shouldBe b.manifest
                JsonSchemaFactory
                    .getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(javaClass.getResourceAsStream("/schemas/bundle-manifest-v5.schema.json")!!)
                    .validate(ObjectMapper().readTree(text))
                    .map { it.message }
                    .shouldBeEmpty()
            }
            "$name: the head, the files, and nothing that served an action" {
                val b = build(name)
                val m = json(b)
                m.s("schemaVersion") shouldBe "5"
                m.s("kind") shouldBe "recipe"
                m.s("name") shouldBe name
                m.o("fingerprints") shouldBe m.o("recipe", "fingerprints")
                m.o("fingerprints").keys shouldContainExactly setOf("text", "values", "labels")
                val files = m.getValue("files").jsonArray.map { it.jsonObject }
                val written =
                    Files.walk(b.dir).use { all ->
                        all.filter(Files::isRegularFile).map { b.dir.relativize(it).toString() }.toList()
                    }
                files.map { it.s("path") }.sorted() shouldBe (written - "manifest.json").sorted()
                files.forEach { it.s("sha256") shouldMatch Regex("sha256:[0-9a-f]{64}") }
                for (gone in listOf("wiring", "actions", "approvalDependencies")) (gone in m.o("recipe")) shouldBe false
            }
            "$name: the parameters of every statement are the names its text binds, quoted text left out" {
                val b = build(name)
                for (output in b.manifest.islands.flatMap { it.outputs.orEmpty() }) {
                    val file = output.file ?: continue
                    withClue(file) {
                        if (file.endsWith("verdict.verdict.duckdb.sql")) {
                            // the explanation spells its truth values as JSON, inside quoted text
                            (":true" in Files.readString(b.dir.resolve(file))) shouldBe true
                        }
                        val bare = Files.readString(b.dir.resolve(file)).replace(Regex("'(?:[^']|'')*'|\"[^\"]*\""), "")
                        val bound = Regex("(?<![:\\w]):([A-Za-z_]\\w*)").findAll(bare).map { it.groupValues[1] }.toSet()
                        output.params.orEmpty().toSet() shouldBe bound
                    }
                }
            }
        }

        "the deployments and the executors of an older manifest are read, and version 5 has neither" {
            val m = build("still_blocked").manifest
            val old =
                m.recipe!!.copy(
                    deployments = mapOf("nightly" to RecipeDeployment(listOf("role.support"))),
                    executors = mapOf("runner" to RecipeExecutor("https://runner.example")),
                )

            fun said(
                version: Int,
                text: String,
            ) = JsonSchemaFactory
                .getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(javaClass.getResourceAsStream("/schemas/bundle-manifest-v$version.schema.json")!!)
                .validate(ObjectMapper().readTree(text))
                .map { it.message }
                .filter { "deployments" in it || "executors" in it }

            for (version in listOf(3, 4)) {
                val text = m.copy(schemaVersion = version, recipe = old).toJson()
                val read = RunManifest.fromJson(text).recipe!!
                read.deployments shouldBe old.deployments
                read.executors shouldBe old.executors
                said(version, text).shouldBeEmpty()
            }
            for ((key, recipe) in listOf(
                "deployments" to old.copy(executors = null),
                "executors" to old.copy(deployments = null),
            )) {
                withClue(key) { said(5, m.copy(recipe = recipe).toJson()).single() shouldContain key }
            }
        }

        "the decision: its rule sets with their fingerprints, the engine, the explain columns, the mode of each table" {
            val d = json(build("release_comment_block")).o("recipe", "decision")
            d.getValue("ruleSets").jsonArray.map { it.jsonObject.s("name") } shouldContainExactly
                listOf("comment_block", "block_state")
            d.s("engine") shouldBe "duckdb"
            d.s("explain") shouldBe "true"
            d.o("mode").mapValues { it.value.jsonPrimitive.content } shouldBe
                mapOf("block_state" to "exclusive", "comment_block" to "first")
        }

        "the decision: beside each rule set the closed list that an input of it is an item of" {
            val text = Files.readString(build("release_comment_block").dir.resolve("manifest.json"))
            val m = Json.parseToJsonElement(text).jsonObject
            val sets =
                m
                    .o("recipe", "decision")
                    .getValue("ruleSets")
                    .jsonArray
                    .map { it.jsonObject }
            sets.single { it.s("name") == "comment_block" }.getValue("lists") shouldBe
                Json.parseToJsonElement("""{"remarks.remark_type":"order_remark_types"}""")
            sets.filter { "lists" in it }.map { it.s("name") } shouldContainExactly listOf("comment_block")
            // A manifest that does not name them stays one of version 5.
            val without = JsonObject(sets.single { it.s("name") == "comment_block" } - "lists")
            val recipe = m.o("recipe")
            val decision = recipe.o("decision")
            val old =
                JsonObject(
                    m + (
                        "recipe" to
                            JsonObject(
                                recipe + (
                                    "decision" to
                                        JsonObject(
                                            decision + (
                                                "ruleSets" to
                                                    JsonArray(
                                                        sets.map {
                                                            if (it.s("name") ==
                                                                "comment_block"
                                                            ) {
                                                                without
                                                            } else {
                                                                it
                                                            }
                                                        },
                                                    )
                                            ),
                                        )
                                ),
                            )
                    ),
                ).toString()
            JsonSchemaFactory
                .getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(javaClass.getResourceAsStream("/schemas/bundle-manifest-v5.schema.json")!!)
                .validate(ObjectMapper().readTree(old))
                .map { it.message }
                .shouldBeEmpty()
            RunManifest
                .fromJson(old)
                .recipe!!
                .decision!!
                .ruleSets
                .map { it.name } shouldBe sets.map { it.s("name") }
        }

        "the decision: each rule set has its table, and no fingerprint sees one" {
            for (name in names) {
                val m = build(name).manifest
                val recipe = m.recipe!!
                val decision = recipe.decision!!
                val sets = decision.ruleSets
                sets.shouldNotBeEmpty()
                sets.forEach { withClue("$name: ${it.name}") { it.table!!.mode shouldBe decision.mode[it.name] } }
                val without = decision.copy(ruleSets = sets.map { it.copy(table = null) })
                // What a recipe with a foreign island is approved on is taken from the manifest itself.
                ForeignRecipeCompiler.semanticProjection(m.copy(recipe = recipe.copy(decision = without))) shouldBe
                    ForeignRecipeCompiler.semanticProjection(m)
            }
            val block = "hartland/rules/comment_block.ttrp"
            val before = build("release_comment_block").manifest
            // A remark in the text moves neither the table nor the fingerprint; a cell moves both, and the recipe's stays.
            val remark = build("release_comment_block", Triple(block, "mode: first", "mode: first // another")).manifest
            remark.recipe!!.decision shouldBe before.recipe!!.decision
            val cell = build("release_comment_block", Triple(block, "case -; true ", "case \"active\"; true ")).manifest

            fun RunManifest.block() =
                recipe!!
                    .decision!!
                    .ruleSets
                    .single { it.name == "comment_block" }
            val rows = cell.block().table!!.rows
            rows[2].cells[0] shouldBe "\"active\""
            cell.block().fingerprint shouldNotBe before.block().fingerprint
            cell.fingerprints shouldBe before.fingerprints
        }

        "the LLM call: what it reads, what it answers, and a schema whose list has every item and unknown" {
            val r = json(build("release_comment_block")).o("recipe")
            val call =
                r
                    .getValue("llmCalls")
                    .jsonArray
                    .single()
                    .jsonObject
            call.s("island") shouldBe "typing"
            call.o("llmCall").s("name") shouldBe "order_remark_type"
            call.o("in").s("island") shouldBe "remarks"
            val field = call.o("schema", "properties", "remark_type")
            field
                .getValue("enum")
                .jsonArray
                .map { it.jsonPrimitive.content }
                .toSet() shouldBe
                setOf("release_now", "hold", "change_order", "no_request", "unknown")
            call
                .o(
                    "out",
                ).getValue("columns")
                .jsonArray
                .map { it.jsonObject.s("name") to it.jsonObject.s("class") } shouldBe
                listOf("block_id" to "key", "remark_type" to "closed")
            r.s("writeMayFollowTyping") shouldBe "true"
            val silent = json(build("release_payment_block")).o("recipe")
            ("writeMayFollowTyping" in silent) shouldBe false
            ("given" in r) shouldBe false
        }

        "the shared context: its query, entity and per" {
            val m = json(build("release_payment_block"))
            val c =
                m
                    .o("recipe", "roles")
                    .getValue("contexts")
                    .jsonArray
                    .single()
                    .jsonObject
            val shared = c.o("shared")
            shared.s("query") shouldBe "open_invoices"
            shared.s("entity") shouldBe "open_invoice"
            shared.getValue("per").jsonArray.map { it.jsonObject.s("key") to it.jsonObject.s("candidate") } shouldBe
                listOf("customer" to "customer")
            m.uses() shouldContainExactly listOf("context open_invoices", "rule_set overdue_invoice")
        }

        val payment = "hartland/recipes/release_payment_block.ttrp"
        val entities = "hartland/model/er.ttrm"

        fun JsonObject.reads() = o("recipe").getValue("objectsRead").jsonArray.map { it.jsonPrimitive.content }

        "what a shared query reads itself is in the list of what the recipe reads, through a query on a query too" {
            val name = "release_payment_block"
            json(build(name)).reads() shouldContainExactly
                listOf("customer_order", "invoice", "open_invoice", "order_block").map { "er.entity.$it" }
            val stacked =
                Triple(
                    entities,
                    "FROM er.entity.invoice i\nWHERE i.status = 'open'\n\"\"\" }",
                    "FROM er.entity.not_paid i\nWHERE i.customer IN " +
                        "(SELECT o.customer FROM er.entity.customer_order o)\n\"\"\" }\n" +
                        "def query unpaid { description: \"x\", sourceText: \"\"\"sql\n" +
                        "SELECT i.customer, i.invoice_id, i.amount, i.paid FROM er.entity.invoice i " +
                        "JOIN er.entity.order_line l " +
                        "ON l.line_id = i.invoice_id\n\"\"\" }\n" +
                        "def entity not_paid { binding: { target: { query: er.query.unpaid } }, attributes: [ " +
                        "def attribute customer { type: int }, def attribute invoice_id { type: int, isKey: true }, " +
                        "def attribute amount { type: { type: decimal, length: 12, precision: 2 } }, " +
                        "def attribute paid { type: { type: decimal, length: 12, precision: 2 } } ] }",
                )
            // nor does it move what a recipe with a foreign island is approved on
            ForeignRecipeCompiler.semanticProjection(build(name, stacked).manifest) shouldBe
                ForeignRecipeCompiler.semanticProjection(build(name).manifest)
            json(build(name, stacked)).reads() shouldContainExactly
                listOf("customer_order", "invoice", "not_paid", "open_invoice", "order_block", "order_line")
                    .map { "er.entity.$it" }
        }

        "a shared query nobody could run is refused, naming it" {
            val change = Triple(entities, "FROM er.entity.invoice i", "FROM er.entity.nowhere i")
            shouldThrow<IllegalStateException> { build("release_payment_block", change) }.message!! shouldContain
                "`open_invoices`"
        }

        "a query behind an entity that writes a name with escapes is refused at its place, naming the query" {
            val escaped =
                Triple("hartland/model/er.ttrm", "SELECT i.customer,", "SELECT i.U&\"\\0063ustomer\" AS customer,")
            shouldThrow<IllegalStateException> { build("release_payment_block", escaped) }.message!!.let {
                it shouldContain "TTRP-REC-105 18: the query `open_invoices` cannot be read: "
                it shouldContain "writes a name with escapes"
            }
        }

        "an entity bound twice is refused where the recipe reads it, naming the entity" {
            val twice =
                Triple(
                    "hartland/model/er2db.ttrm",
                    "def er2db_entity order_block_map",
                    "def er2db_entity again { entity: er.entity.order_block, target: { table: db.dbo.stock } }\n" +
                        "def er2db_entity order_block_map",
                )
            shouldThrow<IllegalStateException> { build("release_stock_block", twice) }.message!!.let {
                it shouldContain "TTRP-REC-105"
                it shouldContain
                    "the entity 'order_block' is bound twice, by 'again' and 'order_block_map'; keep one binding"
            }
        }

        // The binding is there, so "no er2db binding" would be untrue; a shared context finds its entity by the query.
        for ((name, file, target) in listOf(
            Triple("release_stock_block", "hartland/model/er2db.ttrm", "table: db.dbo.order_block }"),
            Triple("release_payment_block", "hartland/model/er.ttrm", "query: er.query.open_invoices }"),
        )) {
            "$name: a target of another package is refused with both packages, and with its own it is read" {
                fun of(pkg: String) = build(name, Triple(file, target, target.replace(": ", ": $pkg.")))
                val written = target.substringAfter(": ").removeSuffix(" }")
                // a package that the model does not have, and one that it has
                for (pkg in listOf("bank", "hartland.automation")) {
                    withClue(pkg) {
                        shouldThrow<IllegalStateException> { of(pkg) }.message!!.let {
                            it shouldContain "'$pkg.$written'"
                            it shouldContain "from the package 'hartland.model'"
                            it shouldNotContain "no er2db binding"
                            it shouldNotContain "no entity bound"
                        }
                    }
                }
                json(of("hartland.model")).reads() shouldBe json(build(name)).reads()
            }
        }

        "an attribute bound twice is refused where the recipe reads its entity, naming the attribute" {
            val twice =
                Triple(
                    "hartland/model/er2db.ttrm",
                    "def er2db_attribute stock_quantity_map",
                    "def er2db_attribute again { attribute: er.entity.stock.quantity, " +
                        "target: { column: db.dbo.stock.st_item } }\ndef er2db_attribute stock_quantity_map",
                )
            shouldThrow<IllegalStateException> { build("release_stock_block", twice) }.message!!.let {
                it shouldContain "TTRP-REC-105"
                it shouldContain
                    "the attribute 'stock.quantity' is bound twice, by 'again' and 'stock_quantity_map'; " +
                    "keep one binding"
            }
        }

        // A binding of an attribute may write a package in front of it; the entity is one over a shared query.
        fun amountIs(column: String) =
            Triple(
                "hartland/model/er2db.ttrm",
                "def er2db_entity stock_map",
                "def er2db_attribute owed_map { attribute: hartland.er.entity.open_invoice.open_amount, " +
                    "target: { column: db.dbo.open_invoices.$column } }\ndef er2db_entity stock_map",
            )

        "a shared context: the column behind an attribute, bound with a package in front, moves its fingerprint" {
            fun number(column: String): String {
                val change = amountIs(column)
                return json(build("release_payment_block", change))
                    .getValue("uses")
                    .jsonArray
                    .map { it.jsonObject }
                    .single { it.s("kind") == "context" }
                    .s("fingerprint")
            }
            number("open_amount") shouldNotBe number("invoice_id")
            shouldThrow<IllegalStateException> { number("nowhere") }.message!! shouldContain
                "the query `open_invoices` returns no column `nowhere`, which `open_amount` of the entity"
        }

        "a saved query that the condition of a binding reads: what it reads is listed, and its text counts" {
            fun rows(sql: String) =
                Triple(
                    "hartland/model/er2db.ttrm",
                    "target: { table: db.dbo.stock }",
                    "target: { table: db.dbo.stock }, whereFilter: { sql: \"$sql\" }",
                )
            val filter = rows("st_item in (select invoice_id from obj.query.open_invoices)")
            val name = "release_stock_block"
            val before = json(build(name, filter))
            before.reads() shouldContainExactly
                listOf("customer_order", "invoice", "order_block", "order_line", "stock").map { "er.entity.$it" }
            json(build(name)).reads().contains("er.entity.invoice") shouldBe false
            val other = json(build(name, filter, Triple(entities, "i.status = 'open'", "i.status <> 'paid'")))
            other.o("fingerprints").s("text") shouldNotBe before.o("fingerprints").s("text")

            // through one over tables, however a text writes it among others
            fun through(
                late: String,
                rows: String = "ob_block_id in (select item from obj.query.late_items)",
            ) = build(
                "still_blocked",
                Triple(
                    entities,
                    "def entity open_invoice {",
                    "def query late { description: \"x\", sourceText: \"\"\"sql\n" +
                        "SELECT i.item FROM er.entity.order_line i\n\"\"\" }\n" +
                        "def entity open_invoice {",
                ),
                Triple(
                    "hartland/model/db.ttrm",
                    "def table stock {",
                    "def query late_items { description: \"x\", sourceText: \"\"\"sql\n$late\n\"\"\" }\ndef table stock {",
                ),
                Triple(
                    "hartland/model/er2db.ttrm",
                    "target: { table: db.dbo.order_block }",
                    "target: { table: db.dbo.order_block }, whereFilter: { sql: \"$rows\" }",
                ),
            )
            val after = "select l.item from stock s, obj.query.late l where l.item = s.st_item"
            for (made in listOf(
                through("SELECT item FROM obj.query.late"),
                through(after),
                through("SELECT st_item AS item FROM stock", rows = "ob_block_id in ($after)"),
            )) {
                json(made).reads() shouldContainExactly listOf("er.entity.order_block", "er.entity.order_line")
            }
            // a query over tables is not expanded, and an error in it stands at the recipe's place all the same
            shouldThrow<IllegalStateException> {
                through("SELECT U&\"\\0069tem\" AS item FROM stock")
            }.message!!.let {
                it shouldContain "TTRP-REC-105"
                it shouldContain "query 'late_items' writes a name with escapes"
            }
            // the entity stands behind the one that the recipe reads
            val behind =
                Triple(
                    "hartland/model/er2db.ttrm",
                    "target: { table: db.dbo.invoice }",
                    "target: { table: db.dbo.invoice }, " +
                        "whereFilter: { sql: \"iv_paid in (select x from obj.query.nobody)\" }",
                )
            val nobody =
                Triple(
                    entities,
                    "def entity open_invoice {",
                    "def query nobody { description: \"x\", sourceText: \"\"\"sql\n" +
                        "SELECT x FROM er.entity.nowhere\n\"\"\" }\n" +
                        "def entity open_invoice {",
                )
            shouldThrow<IllegalStateException> { build("release_payment_block", behind, nobody) }
                .message!! shouldContain "the condition of the binding of `invoice`: "

            shouldThrow<IllegalStateException> {
                build(name, rows("st_item in (select \\\"x\\\" from U&\\\"\\\\0061\\\")"))
            }.message!!.let {
                it shouldContain "TTRP-REC-105"
                it shouldContain "the binding of the entity 'stock' writes a name with escapes"
            }
        }

        "a table that a recipe loads itself: the type of a column it names, and whether that is optional" {
            fun stock(column: String) =
                build(
                    "release_stock_block",
                    Triple(
                        "hartland/recipes/release_stock_block.ttrp",
                        "er.entity.stock s ON s.item",
                        "hartland.model.db.stock s ON s.st_item",
                    ),
                    Triple(
                        "hartland/recipes/release_stock_block.ttrp",
                        "l.quantity - s.quantity",
                        "l.quantity - s.st_quantity",
                    ),
                    Triple("hartland/recipes/release_stock_block.ttrp", "s.quantity < l", "s.st_quantity < l"),
                    Triple("hartland/model/db.ttrm", "def column st_quantity { type: int }", column),
                )
            val plain = json(stock("def column st_quantity { type: int }"))
            plain.reads().first() shouldBe "db.dbo.stock"
            val optional = json(stock("def column st_quantity { type: int, optional: true }"))
            optional.o("fingerprints").s("text") shouldNotBe plain.o("fingerprints").s("text")
        }

        "a recipe's statement cannot read a saved query by its name" {
            for (written in listOf(
                "obj.query.open_invoices",
                "er.query.open_invoices",
                "hartland.model.er.open_invoices",
                // a name alone is an input or a table of the text itself
                "open_invoices",
            )) {
                val change = Triple("hartland/recipes/release_stock_block.ttrp", "er.entity.stock s", "$written s")
                withClue(written) {
                    val message = shouldThrow<IllegalStateException> { build("release_stock_block", change) }.message!!
                    message shouldContain "TTRP-RES-001"
                    message shouldContain "`$written`"
                }
            }
        }

        "a manifest that lists a file twice is refused" {
            val text = build("still_blocked").manifest.toJson()
            val file = "\"path\": \"islands/blocks.blocks.sql\""
            shouldThrow<IllegalArgumentException> {
                RunManifest.fromJson(text.replace("\"path\": \"README.md\"", file))
            }.message!! shouldContain "twice"
        }

        "a given context: a schema and no query, with its columns in the manifest" {
            val b =
                build(
                    "release_payment_block",
                    Triple(
                        payment,
                        "context overdue(in blocks, out rows) query open_invoices per customer",
                        "context overdue given schema handed_invoices",
                    ),
                    Triple(
                        "hartland/automation/operations.ttrm",
                        "def schema remark_in ",
                        "def schema handed_invoices { columns: [def column block_id { type: int }, " +
                            "def column open_amount { type: { type: decimal, length: 12, precision: 2 } }] }\ndef schema remark_in ",
                    ),
                )
            val given =
                json(b)
                    .o("recipe")
                    .getValue("given")
                    .jsonArray
                    .single()
                    .jsonObject
            given.s("name") shouldBe "overdue"
            given.s("schema") shouldBe "handed_invoices"
            given.getValue("columns").jsonArray.map { it.jsonObject.s("name") } shouldContainExactly
                listOf("block_id", "open_amount")
            json(b).o("recipe").getValue("kinds").toString() shouldBe "[\"given\",\"sql\"]"
            b.manifest.islands.map { it.name } shouldContainExactly listOf("blocks", "verdict")
        }

        "a rule set cannot set a value named as a column the verdict writer owns" {
            val change =
                Triple("hartland/rules/overdue_invoice.ttrp", "set amount_owed := owed", "set run_as := owed")
            shouldThrow<IllegalStateException> { build("release_payment_block", change) }.message!! shouldContain
                "run_as"
        }

        "a changed piece moves its own fingerprint, and the recipe's not at all" {
            val rules = "hartland/rules"
            for ((name, kind, change) in listOf(
                Triple(
                    "release_payment_block",
                    "context",
                    Triple("hartland/model/er.ttrm", "i.status = 'open'", "i.status <> 'paid'"),
                ),
                Triple(
                    "release_payment_block",
                    "rule_set",
                    Triple("$rules/overdue_invoice.ttrp", "case > 0; < tolerance :", "case > 0; <= tolerance :"),
                ),
                Triple(
                    "release_comment_block",
                    "rule_set",
                    Triple("$rules/block_state.ttrp", "\"removed\", \"expired\"", "\"removed\""),
                ),
                Triple(
                    "release_comment_block",
                    "llm_call",
                    Triple(
                        "hartland/automation/operations.ttrm",
                        "Say what the customer asks for.",
                        "Say what they ask for.",
                    ),
                ),
                Triple(
                    "release_comment_block",
                    "closed_list",
                    Triple("hartland/automation/operations.ttrm", "asks for nothing", "asks for nothing at all"),
                ),
            )) {
                withClue("$name: $kind") {
                    val before = json(build(name))
                    val after = json(build(name, change))
                    after.o("fingerprints") shouldBe before.o("fingerprints")

                    fun of(m: JsonObject) =
                        m.getValue("uses").jsonArray.map { it.jsonObject }.filter {
                            it.s("kind") ==
                                kind
                        }
                    of(after) shouldNotBe of(before)
                    after.uses() shouldBe before.uses()
                }
            }
        }

        "what an entity is bound to moves whatever reads it: the recipe's text or the shared query's fingerprint" {
            val binding = "hartland/model/er2db.ttrm"

            /** Whether the text of the recipe [name] moves, and the pieces it uses that do. */
            fun moved(
                name: String,
                vararg changes: Triple<String, String, String>,
            ): Pair<Boolean, List<String>> {
                val before = json(build(name))
                val after = json(build(name, *changes))
                val pieces = after.getValue("uses").jsonArray - before.getValue("uses").jsonArray.toSet()
                return (before.o("fingerprints").s("text") != after.o("fingerprints").s("text")) to
                    pieces.map { it.jsonObject.s("kind") + " " + it.jsonObject.s("name") }
            }
            // what a binding is changed to is in the model, or the build refuses it
            val tables = "hartland/model/db.ttrm"

            fun second(
                column: String,
                type: String = "varchar",
            ): Triple<String, String, String> {
                val first = "def column $column { type: $type }"
                return Triple(tables, first, "$first, def column ${column}_2 { type: $type }")
            }
            val state = Triple(binding, "order_block.ob_state", "order_block.ob_state_2")
            moved("release_stock_block", second("ob_state"), state) shouldBe (true to emptyList())
            moved("still_blocked", second("ob_state"), state) shouldBe (true to emptyList())
            val columns = "def column st_item { type: int, isKey: true }, def column st_quantity { type: int }"
            moved(
                "release_stock_block",
                Triple(tables, "def table stock {", "def table stock_2 { columns: [$columns] }\n\ndef table stock {"),
                Triple(binding, "table: db.dbo.stock }", "table: db.dbo.stock_2 }"),
            ) shouldBe
                (true to emptyList())
            // only the shared query reads the invoices
            moved(
                "release_payment_block",
                second("iv_paid", "{ type: decimal, length: 12, precision: 2 }"),
                Triple(binding, "invoice.iv_paid", "invoice.iv_paid_2"),
            ) shouldBe
                (false to listOf("context open_invoices"))
            moved(
                "release_payment_block",
                Triple(entities, "def query open_invoices { ", "def query open_invoices { skipSecurity: true, "),
            ) shouldBe
                (false to listOf("context open_invoices"))
            // an attribute that no statement names
            moved(
                "still_blocked",
                second("ob_block_type"),
                Triple(binding, "order_block.ob_block_type", "order_block.ob_block_type_2"),
            ) shouldBe
                (false to emptyList())
            val more = "def attribute state { type: text }"
            moved("still_blocked", Triple(entities, more, "$more, def attribute more { type: int }")) shouldBe
                (false to emptyList())
            // an entity that the recipe does not read
            moved(
                "release_stock_block",
                Triple(binding, "order_remark.om_remark ", "order_remark.om_remark_2 "),
            ) shouldBe
                (false to emptyList())
        }

        "a relation between two entities that are read moves whatever reads them, also where no `join` is written" {
            val still = "hartland/recipes/still_blocked.ttrp"
            val end = "// The open invoices of every customer. A recipe that reads them says which customers."

            fun relation(
                from: String,
                to: String,
            ) = Triple(
                entities,
                end,
                "def relation read_together { from: er.entity.${from.substringBefore('.')}, " +
                    "to: er.entity.${to.substringBefore('.')}, " +
                    "join: [{ from: er.entity.$from, to: er.entity.$to }] }\n$end",
            )

            fun json(
                name: String,
                changes: List<Triple<String, String, String>>,
            ) = json(build(name, *changes.toTypedArray()))

            fun JsonObject.shared() =
                getValue("uses").jsonArray.filter { it.jsonObject.s("kind") == "context" }.toString()
            val decision = "    decision verdict(in blocks) {"

            fun crossed(rows: String) =
                Triple(
                    still,
                    decision,
                    "    context extra(in blocks, out rows) target erp {\n        s = load(er.entity.stock)\n" +
                        "        $rows, right: s, type: cross) -> select(block_id, item)\n    }\n\n$decision",
                )
            listOf(
                crossed("b = load(er.entity.order_block)\n        rows = join(left: b"),
                crossed("rows = join(left: blocks"),
            ).forEach { cross ->
                val before = json("still_blocked", listOf(cross, relation("order_block.block_id", "stock.item")))
                val after = json("still_blocked", listOf(cross, relation("order_block.block_id", "stock.quantity")))
                withClue(cross.third) {
                    after.o("fingerprints").s("text") shouldNotBe before.o("fingerprints").s("text")
                }
            }

            // the shared query's own
            val comma =
                Triple(
                    entities,
                    "FROM er.entity.invoice i\nWHERE i.status = 'open'",
                    "FROM er.entity.invoice i, er.entity.customer_order o\nWHERE i.status = 'open'",
                )
            val own =
                listOf("customer", "order_number").map {
                    json("release_payment_block", listOf(comma, relation("invoice.customer", "customer_order.$it")))
                }
            own[1].shared() shouldNotBe own[0].shared()

            // one between the entity of a shared query and the recipe's own is the recipe's
            val between =
                listOf("customer", "invoice_id").map {
                    json("release_payment_block", listOf(relation("customer_order.customer", "open_invoice.$it")))
                }
            between[1].shared() shouldBe between[0].shared()
            between[1].o("fingerprints").s("text") shouldNotBe between[0].o("fingerprints").s("text")

            // and so is a foreign key between their tables
            val db = "hartland/model/db.ttrm"

            fun key(column: String) =
                Triple(
                    db,
                    "model db schema dbo\n",
                    "model db schema dbo\n\ndef fk paid_by { from: [db.dbo.invoice.$column], " +
                        "to: [db.dbo.customer_order.co_customer] }\n",
                )
            val keyed = listOf("iv_customer", "iv_paid").map { json("release_payment_block", listOf(key(it))) }
            keyed[1].shared() shouldBe keyed[0].shared()
            keyed[1].o("fingerprints").s("text") shouldNotBe keyed[0].o("fingerprints").s("text")
        }

        "a changed text of the recipe moves its text" {
            val change =
                Triple(
                    "hartland/recipes/release_stock_block.ttrp",
                    "s.quantity < l.quantity",
                    "s.quantity <= l.quantity",
                )
            val before = build("release_stock_block").manifest.fingerprints!!
            val after = build("release_stock_block", change).manifest.fingerprints!!
            after.text shouldNotBe before.text
            after.values shouldBe before.values
        }

        // Nothing is handed over between the parts of a recipe, for they become one script. So a change of how a
        // program hands its rows over moves no recipe: these values are of a compiler before such a change.
        "a part outside the engines after a flow form: the fingerprints and the waves are the recorded ones" {
            val file = "hartland/recipes/release_comment_block.ttrp"
            val flow =
                Triple(
                    file,
                    """
                    |    candidates blocks(out blocks) target erp ~sql
                    |        SELECT b.block_id, b.order_number, b.state
                    |        FROM   er.entity.order_block b
                    |        WHERE  b.block_type = 'comment'
                    |    ~
                    """.trimMargin().replace("~", "\"".repeat(3)),
                    """
                    |    candidates blocks(out blocks) target erp {
                    |        blocks = load(er.entity.order_block) -> filter(block_type = "comment")
                    |                                             -> select(block_id, order_number, state)
                    |    }
                    """.trimMargin(),
                )
            val typed = Triple(file, "typing(in remarks,", "typing(in blocks,")
            val told = Triple(file, "remark: remarks.remark", "remark: blocks.state")
            val m = json(build("release_comment_block", flow, typed, told))
            m.o("fingerprints").mapValues { it.value.jsonPrimitive.content } shouldBe
                mapOf(
                    "text" to "sha256:056bc9b7e6823d2caff7b1b343f62e0c073afcdfa09433c815a28b5f719e50bb",
                    "values" to "sha256:cf4cebb35ea628b58234678c397e0b46b5222084bbc7d909320e7854c6222e9f",
                    "labels" to "sha256:0559ea8fa21f6e429550e1ea7683ea3d89f37a2ae6f87100462fe8432fa95e7e",
                )
            m.getValue("waves").jsonArray.map { wave -> wave.jsonArray.map { it.jsonPrimitive.content } } shouldBe
                listOf(listOf("blocks"), listOf("remarks"), listOf("typing"), listOf("verdict"))
        }
    })
