// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a manifest says of types without the text beside it: a column of a set that is handed to a recipe, the key that
 * an LLM call's answer carries, and the schema that an answer from a template list has to fit.
 */
class ManifestTypesSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val hero = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero")
        val operations = "hartland/automation/operations.ttrm"

        /** The file [text] of the project, built with the changes a test makes; one of nothing is a new file. */
        fun build(
            text: String,
            vararg changes: Triple<String, String, String>,
        ): BundleAssembler.BundleResult {
            val dir = Files.createTempDirectory("types")
            hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "")
            for ((file, before, after) in changes) {
                if (before.isEmpty()) {
                    Files.createDirectories(dir.resolve(file).parent)
                    Files.writeString(dir.resolve(file), after)
                    continue
                }
                val was = Files.readString(dir.resolve(file))
                check(was.split(before).size == 2) { "$before is not once in $file" }
                Files.writeString(dir.resolve(file), was.replace(before, after))
            }
            val source = dir.resolve("hartland/$text.ttrp")
            return BundleAssembler("1.0.0").build(
                source = Files.readString(source),
                fileName = source.toString(),
                recipeDir = source.parent,
                pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                modelsRoot = dir,
                outDir = Files.createTempDirectory("types-bundle"),
            )
        }

        fun text(b: BundleAssembler.BundleResult) = Files.readString(b.dir.resolve("manifest.json"))

        fun parsed(text: String): JsonElement = Json.parseToJsonElement(text)

        fun JsonObject.o(vararg path: String) = path.fold(this) { o, k -> o.getValue(k).jsonObject }

        fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content

        fun JsonObject.one(key: String) = getValue(key).jsonArray.single().jsonObject

        fun recipe(b: BundleAssembler.BundleResult) = parsed(text(b)).jsonObject.o("recipe")

        fun problems(b: BundleAssembler.BundleResult) =
            JsonSchemaFactory
                .getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(javaClass.getResourceAsStream("/schemas/bundle-manifest-v5.schema.json")!!)
                .validate(ObjectMapper().readTree(text(b)))
                .map { it.message }

        /** The recipe with a set handed to it that has the column `more` of [type] beside those its rule set reads. */
        fun given(type: String) =
            build(
                "recipes/release_payment_block",
                Triple(
                    "hartland/recipes/release_payment_block.ttrp",
                    "context overdue(in blocks, out rows) query open_invoices per customer",
                    "context overdue given schema handed_invoices",
                ),
                Triple(
                    operations,
                    "def schema remark_in ",
                    "def schema handed_invoices { columns: [def column block_id { type: int }, " +
                        "def column open_amount { type: { type: decimal, length: 12, precision: 2 } }, " +
                        "def column more { type: $type }] }\ndef schema remark_in ",
                ),
            )

        /** The recipe with an LLM call whose key, the block's number, is of [type]. */
        fun keyed(type: String) =
            build(
                "recipes/release_comment_block",
                Triple(
                    "hartland/model/er.ttrm",
                    "def attribute block_id { type: int, isKey: true }",
                    "def attribute block_id { type: $type, isKey: true }",
                ),
            )

        /** The workflow whose answer has the column `more` of [type]. */
        fun answered(type: String) =
            build(
                "workflows/release_blocked_order",
                Triple(
                    "hartland/automation/release_schemas.ttrm",
                    "def column message { type: text }",
                    "def column message { type: text }, def column more { type: $type, optional: true }",
                ),
            )

        fun typeGiven(type: String) =
            recipe(given(type))
                .one("given")
                .getValue("columns")
                .jsonArray
                .map { it.jsonObject }
                .single { it.s("name") == "more" }
                .s("type")

        fun keyOf(b: BundleAssembler.BundleResult) =
            recipe(b)
                .one("llmCalls")
                .o("out")
                .getValue("columns")
                .jsonArray
                .map { it.jsonObject }
                .single { it.s("class") == "key" }
                .s("type")

        fun typeOfKey(type: String) = keyOf(keyed(type))

        /** A column's type in a workflow's manifest, in the words of a recipe's. */
        fun typeAnswered(type: String): String {
            val schema =
                parsed(text(answered(type))).jsonObject.o("workflow", "result", "properties", "more")
            val of = schema.getValue("type").jsonArray.map { it.jsonPrimitive.content } - "null"
            return when (of.single() to schema["format"]?.jsonPrimitive?.content) {
                "integer" to null -> "int"
                "number" to null -> "decimal"
                "boolean" to null -> "bool"
                "string" to null -> "text"
                "string" to "date" -> "date"
                "string" to "date-time" -> "timestamp"
                else -> error("$schema")
            }
        }

        val types =
            mapOf(
                "bigint" to "int",
                "smallint" to "int",
                "long" to "int",
                "numeric" to "decimal",
                "money" to "decimal",
                "real" to "decimal",
                "bit" to "bool",
                "datetime2" to "timestamp",
                // as they were
                "int" to "int",
                "decimal" to "decimal",
                "float" to "decimal",
                "bool" to "bool",
                "date" to "date",
                "datetime" to "timestamp",
                "text" to "text",
                "nvarchar" to "text",
            )
        val item = "closed_list.order_remark_types"

        "a column of a set that is handed to a recipe has the type that a workflow's manifest gives it" {
            types.forEach { (type, said) ->
                withClue(type) {
                    typeGiven(type) shouldBe said
                    typeAnswered(type) shouldBe said
                }
            }
        }

        "the key that an LLM call's answer carries has it too" {
            types.forEach { (type, said) -> withClue(type) { typeOfKey(type) shouldBe said } }
        }

        "an item of a closed list is a text" {
            typeGiven(item) shouldBe "text"
            typeOfKey(item) shouldBe "text"
        }

        "a key that no import brings in has the type of the rows that are asked about" {
            val b =
                build(
                    "recipes/release_comment_block",
                    Triple(
                        "shop/model/er.ttrm",
                        "",
                        "package shop.model\nmodel er\n\n" +
                            "def entity held_order {\n" +
                            "    attributes: [def attribute block_id { type: text, isKey: true }]\n}\n",
                    ),
                    Triple(
                        "hartland/recipes/release_comment_block.ttrp",
                        "key: order_block.block_id",
                        "key: held_order.block_id",
                    ),
                )
            keyOf(b) shouldBe "int"
        }

        "a key whose attribute is written without a type is a text" {
            val before = "def attribute block_id { type: int, isKey: true }"
            keyOf(
                build(
                    "recipes/release_comment_block",
                    Triple("hartland/model/er.ttrm", before, "def attribute block_id { isKey: true }"),
                ),
            ) shouldBe "text"
        }

        "a type that is no type of a column is an error, and never a text" {
            fun refused(build: () -> Unit) =
                shouldThrow<BundleAssembler.BundleRefused> { build() }.diagnostics.map { it.id to it.message }
            for (type in listOf("time", "object", "geography")) {
                val why = "has the type `$type`, which a recipe does not take"
                withClue(type) {
                    refused { given(type) } shouldContain
                        (TtrpDiagnosticId.REC_106 to "the column `more` of `handed_invoices` $why")
                    refused { keyed(type) } shouldContain
                        (TtrpDiagnosticId.REC_107 to "the key `block_id`, which each answer carries, $why")
                }
            }
        }

        "the type of a set's column is part of the recipe's text" {
            fun text(b: BundleAssembler.BundleResult) = recipe(b).o("fingerprints").s("text")
            text(given("smallint")) shouldNotBe text(given("text"))
            text(given("smallint")) shouldBe text(given("int"))
        }

        /** The recipe whose call answers from a template list with [items], in rows or not. */
        fun templated(
            items: String,
            rows: Boolean = false,
        ) = build(
            "recipes/release_comment_block",
            Triple(
                operations,
                "returns: { remark_type: closed_list.order_remark_types }",
                "returns: ${if (rows) "rows " else ""}" +
                    "{ remark_type: closed_list.order_remark_types, change: template_list.order_changes }",
            ),
            Triple(
                operations,
                "def closed_list order_remark_types",
                "def template_list order_changes { items: { $items } }\ndef closed_list order_remark_types",
            ),
        )

        val order =
            """
            change_order: { description: "another number of pieces or another day",
                            params: { quantity: int, price: decimal, day: date, at: timestamp, urgent: bool } },
            cancel: { description: "no order any more" }
            """.trimIndent()

        fun record(
            fields: List<String>,
            properties: String,
        ) = """{"type":"object","additionalProperties":false,"required":[${fields.joinToString { "\"$it\"" }}],
            "properties":{$properties}}"""

        fun branch(
            name: String,
            params: String,
        ) = record(listOf("template", "params"), """"template":{"const":"$name"},"params":$params""")

        val wanted =
            listOf(
                branch(
                    "change_order",
                    record(
                        listOf("quantity", "price", "day", "at", "urgent"),
                        """"quantity":{"type":["integer","null"]},"price":{"type":["number","null"]},
                           "day":{"type":["string","null"],"format":"date"},
                           "at":{"type":["string","null"],"format":"date-time"},
                           "urgent":{"type":["boolean","null"]}""",
                    ),
                ),
                branch("cancel", record(emptyList(), "")),
                branch("unknown", record(emptyList(), "")),
            ).joinToString(",", """{"oneOf":[""", "]}")

        "an answer from a template list may be unknown, and a parameter of it null" {
            val b = templated(order)
            val schema = recipe(b).one("llmCalls").o("schema")
            schema.o("properties").getValue("change") shouldBe parsed(wanted)
            // The closed list beside it, and that both fields are asked for, are as before.
            schema.getValue("required") shouldBe parsed("""["remark_type","change"]""")
            schema.o("properties", "remark_type").s("type") shouldBe "string"
            problems(b).shouldBeEmpty()
            RunManifest.fromJson(text(b)) shouldBe b.manifest
            parsed(text(b)).jsonObject.s("schemaVersion") shouldBe "5"
        }

        "rows of such answers" {
            val schema = recipe(templated(order, rows = true)).one("llmCalls").o("schema")
            schema.s("type") shouldBe "array"
            schema.o("items", "properties").getValue("change") shouldBe parsed(wanted)
        }

        "what the schema takes and what it does not" {
            val schema = recipe(templated(order)).one("llmCalls").o("schema")
            val answers =
                JsonSchemaFactory
                    .getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(schema.toString())

            fun wrong(change: String) =
                answers.validate(ObjectMapper().readTree("""{"remark_type":"hold","change":$change}""")).isNotEmpty()

            val none = """"quantity":null,"price":null,"day":null,"at":null,"urgent":null"""
            for (fits in listOf(
                """{"template":"unknown","params":{}}""",
                """{"template":"cancel","params":{}}""",
                """{"template":"change_order","params":{$none}}""",
                """{"template":"change_order","params":{${none.replace("\"quantity\":null", "\"quantity\":5")}}}""",
            )) {
                withClue(fits) { wrong(fits) shouldBe false }
            }
            for (not in listOf(
                """{"template":"unknown","params":{"quantity":5}}""",
                """{"template":"change_order","params":{}}""",
                """{"template":"change_order","params":{${none.replace("\"quantity\":null", "\"quantity\":\"5\"")}}}""",
                """{"template":"another","params":{}}""",
                "null",
            )) {
                withClue(not) { wrong(not) shouldBe true }
            }
        }

        "a template list with a template named unknown has that branch once, without parameters" {
            val schema =
                recipe(templated("""$order, unknown: { description: "x", params: { quantity: int } }"""))
                    .one("llmCalls")
                    .o("schema", "properties", "change")
            schema shouldBe parsed(wanted)
        }
    })
