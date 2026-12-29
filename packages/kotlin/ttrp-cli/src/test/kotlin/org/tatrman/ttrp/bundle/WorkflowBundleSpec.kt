// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttrp.cli.TtrpCli
import org.tatrman.ttrp.graph.TtrpPipeline
import org.tatrman.ttrp.graph.workflow.CheckedStep
import org.tatrman.ttrp.graph.workflow.CheckedWorkflow
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The workflows that release a blocked order, compiled to bundles: every field is read from the written file, and a
 * change of a piece they name moves that piece alone.
 */
class WorkflowBundleSpec :
    StringSpec({
        fun locate(rel: String): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve(rel) }.first(Files::exists)
        val hero = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero")
        val workflows = "hartland/workflows"
        val names = listOf("format_release", "release_blocked_order", "release_order")

        fun project(vararg changes: Triple<String, String, String>): Path {
            val dir = Files.createTempDirectory("workflows")
            hero.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve("modeler.toml"), "[ttrp]\nworld = \"hartland.worlds.hero\"\n")
            for ((file, before, after) in changes) {
                val text = Files.readString(dir.resolve(file))
                check(text.split(before).size == 2) { "$before is not once in $file" }
                Files.writeString(dir.resolve(file), text.replace(before, after))
            }
            return dir
        }

        fun build(
            dir: Path,
            file: String,
        ): BundleAssembler.BundleResult {
            val source = dir.resolve(file)
            return BundleAssembler("1.0.0").build(
                source = Files.readString(source),
                fileName = source.toString(),
                recipeDir = source.parent,
                pipelineManifest = TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir),
                modelsRoot = dir,
                outDir = Files.createTempDirectory("workflow-bundle"),
            )
        }

        fun build(
            name: String,
            vararg changes: Triple<String, String, String>,
        ) = build(project(*changes), "$workflows/$name.ttrp")

        fun text(b: BundleAssembler.BundleResult) = Files.readString(b.dir.resolve("manifest.json"))

        fun json(b: BundleAssembler.BundleResult): JsonObject = Json.parseToJsonElement(text(b)).jsonObject

        fun JsonObject.o(vararg path: String) = path.fold(this) { o, k -> o.getValue(k).jsonObject }

        fun JsonObject.s(key: String) = getValue(key).jsonPrimitive.content

        fun JsonObject.all(key: String) = getValue(key).jsonArray.map { it.jsonObject }

        fun JsonObject.uses() = all("uses").map { it.s("kind") + " " + it.s("name") }

        fun JsonObject.flat(): List<JsonObject> =
            all("steps").flatMap { s ->
                listOf(s) + (if ("steps" in s) s.flat() else emptyList()) +
                    (if ("branches" in s) s.all("branches").flatMap { it.flat() } else emptyList())
            }

        fun JsonObject.step(name: String) = o("workflow").flat().single { it["name"]?.jsonPrimitive?.content == name }

        fun parsed(text: String) = Json.parseToJsonElement(text)

        val schema =
            JsonSchemaFactory
                .getInstance(SpecVersion.VersionFlag.V202012)
                .getSchema(javaClass.getResourceAsStream("/schemas/bundle-manifest-v5.schema.json")!!)

        fun problems(manifest: String) = schema.validate(ObjectMapper().readTree(manifest)).map { it.message }

        for (name in names) {
            "$name: its manifest is the reviewed one, and its schema's" {
                val b = build(name)
                val golden = locate("packages/kotlin/ttrp-cli/src/test/resources/fixtures").resolve("hero/$name.json")
                if (System.getProperty("updateGolden") == "true") Files.writeString(golden, text(b))
                text(b) shouldBe Files.readString(golden)
                RunManifest.fromJson(text(b)) shouldBe b.manifest
                problems(text(b)).shouldBeEmpty()
            }
            "$name: the head, and nothing of a program or a recipe" {
                val m = json(build(name))
                m.keys.toList() shouldContainExactly
                    listOf(
                        "schemaVersion",
                        "kind",
                        "ttrpVersion",
                        "toolchain",
                        "world",
                        "name",
                        "fingerprints",
                        "uses",
                        "files",
                        "tests",
                        "workflow",
                    )
                m.s("schemaVersion") shouldBe "5"
                m.s("kind") shouldBe "workflow"
                m.s("name") shouldBe name
                m.o("world").s("qname") shouldBe "hartland.worlds.hero"
                m.o("fingerprints").values.forEach { it.jsonPrimitive.content shouldMatch Regex("sha256:[0-9a-f]{64}") }
            }
        }

        "what it is asked, what it answers, and what it lets a write depend on" {
            val w = json(build("release_blocked_order")).o("workflow")
            w.getValue("request") shouldBe
                parsed(
                    """{"type":"object","additionalProperties":false,"required":["order","block"],
                    "properties":{"order":{"type":"integer"},"block":{"type":"integer"}}}""",
                )
            w.o("result", "properties").keys shouldContainExactly setOf("outcome", "message")
            w.s("llm") shouldBe "closed_static_list"
        }

        "a read" {
            json(build("release_blocked_order")).step("block") shouldBe
                parsed(
                    """{"kind":"call","name":"block","path":"block","operation":"read_order_block","write":false,
                    "retryable":true,"in":{"block_id":{"ref":"request.block","set":false}},
                    "out":{"schema":{"type":"object","additionalProperties":false,"required":["block_type"],
                    "properties":{"block_type":{"type":"string"},"remark":{"type":["string","null"]}}},"set":true},
                    "timeout":{"amount":10,"unit":"seconds"},"approval":"none","taint":"none","mode":"sync"}""",
                )
        }

        "a write: its key is no input of the step, and it depends on what chose its branch" {
            val release = json(build("release_blocked_order")).step("release")
            release.s("write") shouldBe "true"
            release.s("taint") shouldBe "closed"
            release.s("approval") shouldBe "none"
            release.s("retryable") shouldBe "true"
            release.o("in").keys shouldContainExactly setOf("block_id")
            release.o("out").s("set") shouldBe "false"
        }

        "a write that waits for an approval, one that is not sent twice, and one that answers later" {
            val dir = project()
            Files.copy(
                locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/workflows/typings.ttrm"),
                dir.resolve("hartland/automation/typings.ttrm"),
            )
            Files.writeString(
                dir.resolve("$workflows/change_order.ttrp"),
                """
                uses world "hartland.worlds.hero"
                import hartland.*
                import hartland.automation.*
                def schema change_request { block: int, remark: text }
                def schema change_answer { effect: text }
                workflow change_order {
                    request: change_request
                    result: change_answer
                    llm: closed_list_with_params
                    begun   := call start_change(block_id: request.block)
                    typed   := call type_change(remark: request.remark)
                    changed := call change_order(block_id: request.block, change: typed.change)
                    return { effect: changed.effect }
                }
                """.trimIndent(),
            )
            val b = build(dir, "$workflows/change_order.ttrp")
            problems(text(b)).shouldBeEmpty()
            val m = json(b)
            listOf("begun", "typed", "changed").associateWith { step ->
                listOf("write", "taint", "approval", "retryable", "mode").map { m.step(step).s(it) }
            } shouldBe
                mapOf(
                    "begun" to listOf("true", "none", "none", "true", "async"),
                    "typed" to listOf("false", "none", "none", "true", "sync"),
                    "changed" to listOf("true", "templated", "required", "false", "sync"),
                )
            m.step("changed").s("retry") shouldBe "none"
            m.step("begun").o("in").keys shouldContainExactly setOf("block_id")
        }

        "a call has the time-out and the retry in force: the step's own, else its operation's" {
            val step = "release := call release_order_block(block_id: request.block)"
            val file = "$workflows/release_blocked_order.ttrp"

            fun release(own: String) = json(build("release_blocked_order", Triple(file, step, step + own)))

            fun inForce(m: JsonObject) =
                m.step("release").let { s -> listOf("timeout", "retry", "retryable").map { s[it]?.toString() } }
            val operation = """{"amount":30,"unit":"seconds"}"""
            val minutes = """{"amount":5,"unit":"minutes"}"""
            for ((own, expected) in mapOf(
                "" to listOf(operation, null, "true"),
                " { timeout: 5 minutes }" to listOf(minutes, null, "true"),
                " { retry: 3 }" to listOf(operation, "3", "true"),
                " { retry: none }" to listOf(operation, "\"none\"", "false"),
                " { timeout: 5 minutes, retry: 3 }" to listOf(minutes, "3", "true"),
            )) {
                withClue(own) {
                    val m = release(own)
                    inForce(m) shouldBe expected
                    problems(m.toString()).shouldBeEmpty()
                }
            }
            // It is part of the text that is approved, however it is spelled, and no part of the operation's values.
            val prints =
                listOf(
                    "",
                    " { retry: 3, timeout: 5 minutes }",
                    " { timeout: 5 minutes, retry: 3, }",
                    " { retry: 4, timeout: 5 minutes }",
                ).map { release(it).o("fingerprints") }
            prints[1] shouldBe prints[2]
            prints.map { it.s("text") }.distinct().size shouldBe 3
            prints.map { it.s("values") }.distinct().size shouldBe 1
        }

        "a step's own retry replaces the operation's, also when the operation says none" {
            val dir = project()
            Files.copy(
                locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/workflows/typings.ttrm"),
                dir.resolve("hartland/automation/typings.ttrm"),
            )
            Files.writeString(
                dir.resolve("$workflows/change_order.ttrp"),
                """
                uses world "hartland.worlds.hero"
                import hartland.*
                import hartland.automation.*
                def schema change_request { block: int, remark: text }
                def schema change_answer { effect: text }
                workflow change_order {
                    request: change_request
                    result: change_answer
                    once    := call change_order(block_id: request.block, change: request.remark)
                    again   := call change_order(block_id: request.block, change: request.remark) { retry: 2 }
                    noted   := call note_order(remark: request.remark) { timeout: 5 seconds }
                    asked   := call read_order_block(block_id: request.block) { retry: none }
                    return { effect: again.effect }
                }
                """.trimIndent(),
            )
            val b = build(dir, "$workflows/change_order.ttrp")
            problems(text(b)).shouldBeEmpty()
            listOf("once", "again", "noted", "asked").associateWith { step ->
                json(b).step(step).let { listOf(it["retry"]?.toString(), it.s("retryable")) }
            } shouldBe
                mapOf(
                    "once" to listOf("\"none\"", "false"),
                    "again" to listOf("2", "true"),
                    "noted" to listOf(null, "false"),
                    "asked" to listOf("\"none\"", "true"),
                )
        }

        "a build of what runs a workflow with a wrong name is refused, and does not break" {
            val let = "let message := coalesce("
            val dir = project(Triple("$workflows/format_release.ttrp", let, "let outcome__gate := 1\n    $let"))
            for (name in names) {
                withClue(name) {
                    shouldThrow<BundleAssembler.BundleRefused> { build(dir, "$workflows/$name.ttrp") }
                }
            }
        }

        "a declared decimal says how many digits it has, and a float does not" {
            val schemas = "hartland/automation"
            val changes =
                arrayOf(
                    Triple(
                        "$workflows/release_blocked_order.ttrp",
                        "def schema block_request { order: int, block: int }",
                        "def schema block_request { order: int, block: int, sized: decimal(12,4), plain: decimal, share: float }",
                    ),
                    Triple(
                        "$schemas/release_schemas.ttrm",
                        "def column message { type: text }",
                        "def column message { type: text }, def column open { type: { type: decimal, length: 9, precision: 3 }, optional: true }",
                    ),
                )
            val b = build("release_blocked_order", *changes)
            val w = json(b).o("workflow")
            val number = """{"type":"number"}"""
            w.o("request", "properties").getValue("sized") shouldBe
                parsed("""{"type":"number","precision":12,"scale":4}""")
            w.o("request", "properties").getValue("plain") shouldBe
                parsed("""{"type":"number","precision":19,"scale":2}""")
            w.o("request", "properties").getValue("share") shouldBe parsed(number)
            val open = parsed("""{"type":["number","null"],"precision":9,"scale":3}""")
            w.o("result", "properties").getValue("open") shouldBe open
            json(b).step("answer").o("out", "properties").getValue("open") shouldBe open
            problems(text(b)).shouldBeEmpty()
            for ((before, after) in listOf(
                "\"scale\": 4" to "\"scale\": \"4\"",
                "\"scale\": 4" to "\"scales\": 4",
                "\"precision\": 12" to "\"precision\": 0",
                "\"precision\": 12," to "",
            )) {
                withClue(after) {
                    text(b).split(before).size shouldBe 2
                    problems(text(b).replace(before, after)).shouldNotBeEmpty()
                }
            }
        }

        fun computed(vararg lets: Pair<String, String>) =
            build(
                "release_blocked_order",
                Triple(
                    "$workflows/release_blocked_order.ttrp",
                    "def schema block_request { order: int, block: int }",
                    "def schema block_request { order: int, block: int, sized: decimal(12,4), plain: decimal, share: float }",
                ),
                Triple(
                    "$workflows/release_blocked_order.ttrp",
                    "    let route  :=",
                    lets.joinToString("") { (name, value) -> "    let $name := $value\n" } + "    let route  :=",
                ),
            )

        "a decimal that a let computes says how many digits it has" {
            val b =
                computed(
                    "same" to "request.sized",
                    "bare" to "request.plain",
                    "half" to "request.sized / 2",
                    "both" to "request.sized + request.plain",
                    "third" to "request.block / 3",
                    "twice" to "half * 2",
                )
            for ((name, digits) in mapOf(
                "same" to (12 to 4),
                "bare" to (19 to 2),
                "half" to (38 to 6),
                "both" to (38 to 4),
                "third" to (38 to 6),
                "twice" to (38 to 6),
            )) {
                withClue(name) {
                    val (precision, scale) = digits
                    val step = json(b).step(name)
                    step.getValue("out") shouldBe
                        parsed("""{"type":"number","precision":$precision,"scale":$scale}""")
                    // The value itself is cast to what the keys say.
                    step.getValue("expr").jsonPrimitive.content shouldEndWith "AS DECIMAL($precision,$scale))"
                }
            }
            problems(text(b)).shouldBeEmpty()
            val alone = text(computed("half" to "request.sized / 2"))
            for ((before, after) in listOf(
                "\"scale\": 6" to "\"scales\": 6",
                "\"scale\": 6" to "\"scale\": \"6\"",
            )) {
                withClue(after) {
                    alone.split(before).size shouldBe 2
                    problems(alone.replace(before, after)).shouldNotBeEmpty()
                }
            }
        }

        "a float that a let computes has no digits, and neither has a whole number" {
            val b =
                computed(
                    "same" to "request.share",
                    "half" to "request.share / 2",
                    "mixed" to "request.sized + request.share",
                    "next" to "request.block + 1",
                )
            for (name in listOf("same", "half", "mixed")) {
                withClue(name) { json(b).step(name).getValue("out") shouldBe parsed("""{"type":"number"}""") }
            }
            json(b).step("next").getValue("out") shouldBe parsed("""{"type":"integer"}""")
            problems(text(b)).shouldBeEmpty()
        }

        "a call's answer has the digits of its columns" {
            val b =
                build(
                    "release_blocked_order",
                    Triple(
                        "hartland/automation/operations.ttrm",
                        "def column block_type { type: text },",
                        "def column block_type { type: text }, def column due { type: decimal, optional: true }, def column rate { type: float, optional: true },",
                    ),
                )
            val out = json(b).step("block").o("out", "schema", "properties")
            out.getValue("due") shouldBe parsed("""{"type":["number","null"],"precision":19,"scale":2}""")
            out.getValue("rate") shouldBe parsed("""{"type":["number","null"]}""")
        }

        "a decision says whether it may answer several rows" {
            val file = "$workflows/release_blocked_order.ttrp"
            val keyed = "stock   := decide release_stock_block(block_id: request.block)"
            val open =
                json(build("release_blocked_order", Triple(file, keyed, "stock := decide release_stock_block()")))
            open.step("stock").o("out").s("set") shouldBe "true"
            val rules = "hartland/rules/overdue_invoice.ttrp"
            val table = Files.readString(hero.resolve(rules)).lines().single { "mode: first" in it }
            val all = json(build("release_blocked_order", Triple(rules, table, "        mode: all")))
            all.step("payment").o("out").s("set") shouldBe "true"
            all.step("stock").o("out").s("set") shouldBe "false"
            // The schema takes no other form.
            val out = all.step("payment").o("out")
            problems(all.toString()).shouldBeEmpty()
            problems(all.toString().replace(out.toString(), out.o("schema").toString())).isEmpty() shouldBe false
        }

        "a decision: the fingerprint its recipe is approved on, its key and its verdict" {
            val dir = project()
            val comment = json(build(dir, "$workflows/release_blocked_order.ttrp")).step("comment")
            val recipe = json(build(dir, "hartland/recipes/release_comment_block.ttrp"))
            comment.o("recipe").s("name") shouldBe "release_comment_block"
            comment.o("recipe").s("fingerprint") shouldBe recipe.o("fingerprints").s("text")
            comment.getValue("key") shouldBe parsed("""{"block_id":"request.block"}""")
            comment.getValue("given") shouldBe parsed("{}")
            comment.o("out").s("set") shouldBe "false"
            comment.o("out", "schema", "properties").keys shouldContainAll setOf("block_id", "route", "because")
        }

        "branches: each value, its name, its steps, and always the last one" {
            val m = json(build("release_blocked_order"))
            val byType = m.step("by_type")
            byType.s("kind") shouldBe "switch"
            byType.getValue("in") shouldBe parsed("""{"block_block_type":{"ref":"block.block_type","set":false}}""")
            byType.all("branches").map {
                Triple(
                    it.s("value"),
                    it.s("branch"),
                    it.all("steps").map { s ->
                        s.s("path")
                    },
                )
            } shouldBe
                listOf(
                    Triple("comment", "case_1", listOf("comment")),
                    Triple("payment", "case_2", listOf("payment")),
                    Triple("stock", "case_3", listOf("stock")),
                    Triple("else", "else", emptyList()),
                )
            val made = m.step("if_1")
            made.s("kind") shouldBe "if"
            made.all("branches").map { it.getValue("value").toString() to it.s("branch") } shouldBe
                listOf("true" to "then", "\"else\"" to "else")
        }

        "the last step reads the effect of the write inside the if" {
            val answer = json(build("release_blocked_order")).step("answer")
            answer.s("kind") shouldBe "do"
            answer.o("in", "effect") shouldBe parsed("""{"ref":"release.effect","set":false}""")
            answer.o("workflow").s("name") shouldBe "format_release"
            answer.o("out", "properties").keys shouldContainExactly setOf("outcome", "message")
        }

        "a loop: its set, its item, and the address of a step inside it" {
            val m = json(build("release_order"))
            val loop = m.step("per_block")
            loop.s("kind") shouldBe "for_each"
            loop.s("over") shouldBe "blocks"
            loop.s("item") shouldBe "block"
            m.step("released").s("path") shouldBe "per_block/released"
            m.step("released").o("in", "block").s("ref") shouldBe "block.block_id"
        }

        "a return and an expression" {
            val m = json(build("release_order"))
            m.o("workflow").all("steps").last() shouldBe
                parsed(
                    """{"kind":"return","id":"ttr_return_1","value":{"outcome":"outcome","blocks_left":"blocks_left"}}""",
                )
            val left = m.step("blocks_left")
            left.getValue("in") shouldBe parsed("""{"left":{"ref":"left","set":true}}""")
            left.getValue("out") shouldBe parsed("""{"type":"integer"}""")
            left.s("expr") shouldContain "\"left\""
        }

        "the pieces it names, and what a change of one of them moves" {
            val m = json(build("release_blocked_order"))
            m.uses() shouldContainExactly
                listOf(
                    "operation read_order_block",
                    "operation release_order_block",
                    "recipe release_comment_block",
                    "recipe release_payment_block",
                    "recipe release_stock_block",
                    "workflow format_release",
                )

            fun moved(vararg changes: Triple<String, String, String>): Pair<Set<String>, Set<String>> {
                val n = json(build("release_blocked_order", *changes))
                val prints = m.o("fingerprints").keys.filter { m.o("fingerprints")[it] != n.o("fingerprints")[it] }
                val pieces = m.uses().zip(m.all("uses").zip(n.all("uses"))).filter { (_, p) -> p.first != p.second }
                return prints.toSet() to pieces.map { it.first }.toSet()
            }
            val text = "$workflows/release_blocked_order.ttrp"
            moved(Triple(text, "// Releases one block", "// One block")) shouldBe (emptySet<String>() to emptySet())
            moved(Triple(text, "route = \"release\"", "route <> \"keep\"")) shouldBe (setOf("text") to emptySet())
            moved(Triple(text, "{ order: int, block: int }", "{ order: int, block: int, note: text }")) shouldBe
                (setOf("text") to emptySet())
            moved(Triple("$workflows/format_release.ttrp", "\"resolved\"", "\"done\"")) shouldBe
                (emptySet<String>() to setOf("workflow format_release"))
            moved(
                Triple(
                    "hartland/recipes/release_stock_block.ttrp",
                    "s.quantity < l.quantity",
                    "s.quantity <= l.quantity",
                ),
            ) shouldBe
                (emptySet<String>() to setOf("recipe release_stock_block"))
        }

        "what an operation it calls names moves the operation and its values: the query's text, a column of a schema" {
            val before = json(build("release_blocked_order"))

            fun moved(vararg changes: Triple<String, String, String>): Pair<Set<String>, List<String>> {
                val after = json(build("release_blocked_order", *changes))
                val prints =
                    before.o("fingerprints").keys.filter {
                        before.o("fingerprints")[it] !=
                            after.o("fingerprints")[it]
                    }
                return prints.toSet() to (after.all("uses") - before.all("uses").toSet()).map { it.s("name") }
            }
            val query = "hartland/queries/order_block.ttrm"
            moved(
                Triple(query, "where block_id = {block_id}", "where block_id = {block_id} and remark is not null"),
            ) shouldBe
                (setOf("values") to listOf("read_order_block"))
            moved(Triple(query, "The type of an order block", "What an order block is")) shouldBe
                (emptySet<String>() to emptyList())
            moved(
                Triple("hartland/automation/operations.ttrm", "action_id { type: text }", "action_id { type: string }"),
            ).second shouldBe listOf("release_order_block")
        }

        "a workflow whose operation names a query the model does not have is no bundle" {
            val file = "hartland/automation/operations.ttrm"
            shouldThrow<BundleAssembler.BundleRefused> {
                build("release_blocked_order", Triple(file, "query: order_block_type", "query: order_block_types"))
            }.diagnostics.joinToString { it.message } shouldContain "order_block_types"
        }

        "an operation it calls moves its values" {
            val file = "hartland/automation/blocks_of_order.ttrm"
            val before = json(build("release_order"))
            val slower = json(build("release_order", Triple(file, "timeout: 10 seconds", "timeout: 20 seconds")))
            slower.o("fingerprints").s("text") shouldBe before.o("fingerprints").s("text")
            slower.o("fingerprints").s("values") shouldNotBe before.o("fingerprints").s("values")
            val more =
                json(
                    build(
                        "release_order",
                        Triple(
                            file,
                            "block_type { type: text }",
                            "block_type { type: text }, def column since { type: date }",
                        ),
                    ),
                )
            more.o("fingerprints").s("values") shouldNotBe before.o("fingerprints").s("values")
        }

        "the schema refuses a workflow with a graph, a recipe without one, and a step with a field of another" {
            val workflow = text(build("release_order"))
            val recipe = text(build(project(), "hartland/recipes/release_stock_block.ttrp"))
            problems(recipe).shouldBeEmpty()

            fun changed(
                text: String,
                before: String,
                after: String,
            ): List<String> {
                check(before in text) { "$before is not in the manifest" }
                return problems(text.replaceFirst(before, after))
            }
            changed(workflow, "\"tests\": []", "\"tests\": [], \"islands\": []") shouldNotBe emptyList<String>()
            changed(workflow, "\"kind\": \"workflow\"", "\"kind\": \"recipe\"") shouldNotBe emptyList<String>()
            changed(recipe, "\"kind\": \"recipe\"", "\"kind\": \"workflow\"") shouldNotBe emptyList<String>()
            changed(workflow, "\"item\": \"block\"", "\"item\": \"block\", \"message\": \"x\"") shouldNotBe
                emptyList<String>()
            changed(workflow, "\"name\": \"per_block\"", "\"name\": \"ttr_block\"") shouldNotBe emptyList<String>()
            changed(workflow, "\"name\": \"per_block\"", "\"name\": \"per__block\"") shouldNotBe emptyList<String>()
        }

        "the schema demands each field of the process, and names the one that is left out or wrong" {
            val end = "    return { outcome: outcome, blocks_left: blocks_left }"
            val change =
                Triple("$workflows/release_order.ttrp", end, "    if blocks_left > 9 { fail \"too many\" }\n$end")
            val manifest = json(build("release_order", change))
            problems(manifest.toString()).shouldBeEmpty()

            fun step(kind: String): (JsonObject) -> Boolean = { it["kind"] == JsonPrimitive(kind) }
            val workflow = { o: JsonObject -> "llm" in o }
            val bpmn = { o: JsonObject -> "binding" in o }
            val called = { o: JsonObject -> "fingerprint" in o && "processKey" in o }
            val digits = "0".repeat(12)
            val keys = listOf("release_order", "wf_release_order", "wf_x_${digits}0_", "wf_${"a".repeat(240)}_$digits")
            val bodies =
                listOf("wf_release_order_$digits", "release_order__per_block", "wf_x_${digits}__${"a".repeat(240)}")
            for (binding in listOf(0, 2)) {
                withClue("binding: $binding") {
                    val other = manifest.with(bpmn) { it + ("binding" to JsonPrimitive(binding)) }
                    problems(other.toString()).filter { "binding:" in it }.shouldNotBeEmpty()
                }
            }
            for ((owner, field, wrong) in listOf(
                Triple(workflow, "bpmn", listOf()),
                Triple(bpmn, "file", listOf("release_order.bpmn", "bpmn/a/b.bpmn", "bpmn/release_order.xml")),
                Triple(bpmn, "sha256", listOf("release_order")),
                Triple(bpmn, "binding", listOf("1")),
                Triple(bpmn, "processKey", keys),
                Triple(called, "processKey", keys),
                Triple(step("for_each"), "bodyProcessKey", bodies),
                Triple(step("return"), "id", listOf("ttr_fail_1", "ttr_return_0", "ttr_return")),
                Triple(step("fail"), "id", listOf("ttr_return_1", "ttr_fail_0", "ttr_fail")),
            )) {
                withClue("without $field") {
                    problems(
                        manifest.with(owner) { it - field }.toString(),
                    ).filter { "'$field'" in it }.shouldNotBeEmpty()
                }
                for (value in wrong) {
                    withClue("$field: $value") {
                        val other = manifest.with(owner) { it + (field to JsonPrimitive(value)) }
                        problems(other.toString()).filter { "$field:" in it }.shouldNotBeEmpty()
                    }
                }
            }
        }

        "the schema refuses a name the process has, for a step of every kind" {
            val manifests = listOf(json(build("release_order")), json(build("release_blocked_order")))
            for (kind in listOf("call", "decide", "do", "for_each", "let", "if", "switch")) {
                val step = manifests.flatMap { it.o("workflow").flat() }.first { it.s("kind") == kind }
                val manifest = manifests.first { step in it.o("workflow").flat() }
                for (name in listOf("ttr_a", "a__b")) {
                    withClue("$kind $name") {
                        val other = manifest.with({ it == step }) { it + ("name" to JsonPrimitive(name)) }
                        problems(other.toString()).filter { "name:" in it }.shouldNotBeEmpty()
                    }
                }
            }
        }

        "ttrp check ends with an error for a deployment, and for a grant, of a workflow that nobody writes" {
            val world = "hartland/worlds/hero.ttrm"
            val deployment =
                Triple(world, "        workflow: release_blocked_order,\n", "        workflow: release_blocks,\n")
            val grant = Triple(world, "workflow: release_blocked_order, as:", "workflow: release_block, as:")
            val missing = "and no document of this project writes it"
            val said =
                mapOf(
                    deployment to "deployment `release_blocked_order` names the workflow `release_blocks`, $missing",
                    grant to "a grant of `hero` names the workflow `release_block`, $missing",
                )

            fun check(
                dir: Path,
                file: String,
            ): Pair<Int, List<String>> {
                Files.deleteIfExists(dir.resolve("hartland/worlds/hero.yaml"))
                val out = mutableListOf<String>()
                val code = TtrpCli.runCheck(dir.resolve(file), { out += it }, dir)
                return code to out.filter { "TTRP-WF-" in it }
            }
            // Whatever document is checked: a workflow, a recipe, a rule set.
            for (file in listOf(
                "$workflows/format_release.ttrp",
                "$workflows/release_order.ttrp",
                "hartland/recipes/release_stock_block.ttrp",
                "hartland/rules/overdue_invoice.ttrp",
            )) {
                check(project(), file) shouldBe (0 to emptyList())
                for ((change, message) in said) {
                    val (code, found) = check(project(change), file)
                    code shouldBe 1
                    found.single() shouldContain message
                }
            }
        }

        "its process is a file of the bundle, and the manifest has its checksum, its binding and its key" {
            for (name in names) {
                val b = build(name)
                val file = b.dir.resolve("bpmn/$name.bpmn")
                val hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
                val sha = "sha256:" + hash.joinToString("") { "%02x".format(it) }
                val m = json(b)
                m.all("files") shouldBe listOf(parsed("""{"path":"bpmn/$name.bpmn","sha256":"$sha"}"""))
                val bpmn = m.o("workflow", "bpmn")
                bpmn.keys.toList() shouldContainExactly listOf("file", "sha256", "binding", "processKey")
                bpmn.s("file") shouldBe "bpmn/$name.bpmn"
                bpmn.s("sha256") shouldBe sha
                bpmn.s("binding") shouldBe "1"
                Files.readString(file) shouldContain
                    "<process camunda:historyTimeToLive=\"P30D\" id=\"${bpmn.s("processKey")}\""
                Files.walk(b.dir).use { all -> all.filter(Files::isRegularFile).count() } shouldBe 2
            }
        }

        "a loop has the key of its body, and a `do` the key of the workflow it runs, which its own file has not" {
            val b = build("release_order")
            val m = json(b)
            val key = m.o("workflow", "bpmn").s("processKey")
            m.step("per_block").s("bodyProcessKey") shouldBe "${key}__per_block"
            val file = Files.readString(b.dir.resolve("bpmn/release_order.bpmn"))
            file shouldContain "id=\"${key}__per_block\""
            val called = json(build("release_blocked_order")).o("workflow", "bpmn").s("processKey")
            m.step("released").o("workflow").s("processKey") shouldBe called
            file shouldNotContain called

            // The called workflow gets another process: its key moves in the caller's manifest, the caller's file stays.
            val step = "    let message := coalesce("
            val format = Triple("$workflows/format_release.ttrp", step, "    let more := \"\"\n$step")
            val before = json(build("release_blocked_order"))
            val after = json(build("release_blocked_order", format))
            after.step("answer").o("workflow").s("processKey") shouldNotBe
                before.step("answer").o("workflow").s("processKey")
            after.o("workflow", "bpmn") shouldBe before.o("workflow", "bpmn")
        }

        "each return and each fail has the id of its end event, counted over the whole workflow with its loops" {
            val file = "$workflows/release_order.ttrp"
            val loop = "        released := do release_blocked_order(order: request.order, block: block.block_id)\n"
            val end = "    return { outcome: outcome, blocks_left: blocks_left }"
            val b =
                build(
                    "release_order",
                    Triple(file, loop, "        if block.block_id < 1 { fail \"no block\" }\n$loop"),
                    Triple(
                        file,
                        end,
                        "    if blocks_left = 0 {\n    $end\n    }\n" +
                            "    if blocks_left > 9 { fail \"too many\" }\n$end",
                    ),
                )
            problems(text(b)).shouldBeEmpty()
            val process = Files.readString(b.dir.resolve("bpmn/release_order.bpmn"))
            val ends = json(b).o("workflow").flat().filter { it.s("kind") in setOf("return", "fail") }
            ends.map { it.s("id") to (it["message"]?.jsonPrimitive?.content ?: "return") } shouldContainExactly
                listOf(
                    "ttr_fail_1" to "no block",
                    "ttr_return_1" to "return",
                    "ttr_fail_2" to "too many",
                    "ttr_return_2" to "return",
                )
            for (e in ends) process shouldContain "<endEvent id=\"${e.s("id")}\""
        }

        "a step has no name with two underscores together, whichever step it is" {
            val file = "$workflows/release_order.ttrp"
            for ((before, after) in listOf(
                "left := call" to "left__over := call",
                "per_block := for each" to "per__block := for each",
                "released := do" to "released__one := do",
            )) {
                val dir = project(Triple(file, before, after))
                val out = mutableListOf<String>()
                // `left` is read again below, so its new name is written there too
                val text = Files.readString(dir.resolve(file))
                val all = if (before == "left := call") text.replace("(left)", "(left__over)") else text
                Files.writeString(dir.resolve(file), all)
                TtrpCli.runCheck(dir.resolve(file), { out += it }, dir) shouldBe 1
                out.single { "TTRP-WF-" in it } shouldContain
                    "TTRP-WF-004"
                shouldThrow<BundleAssembler.BundleRefused> { build(dir, file) }.diagnostics.single().message shouldBe
                    "`${after.substringBefore(" ")}` cannot name a step, for it holds `__`"
            }
            build(
                "release_order",
                Triple(file, "per_block := for each", "per_block_ := for each"),
            ).diagnostics.shouldBeEmpty()
        }

        "a process whose key the engine's tables do not take is refused: a workflow's own, and a loop's" {
            val file = "$workflows/release_order.ttrp"

            // The longest names a text can have are far below it.
            val longest =
                project(
                    Triple(file, "workflow release_order {", "workflow ${"a".repeat(64)} {"),
                    Triple(file, "per_block := for each", "${"b".repeat(64)} := for each"),
                )
            problems(text(build(longest, file))).shouldBeEmpty()

            // So the limit is asked of a workflow that no text gives.
            val dir = project()
            val source = dir.resolve(file)
            val plan =
                TtrpPipeline(TtrpManifest(world = "hartland.worlds.hero", manifestDir = dir), dir)
                    .plan(Files.readString(source), source.toString())
            val w = plan.workflows.single()

            fun said(changed: CheckedWorkflow) =
                WorkflowBundleAssembler.check(plan.copy(workflows = listOf(changed))).map { it.message }

            fun loop(length: Int) =
                w.copy(
                    steps = w.steps.map { if (it is CheckedStep.ForEach) it.copy(name = "a".repeat(length)) else it },
                )
            val tooMuch = "would have a key of 256 characters; 255 is the most"
            said(loop(224)).shouldBeEmpty()
            said(loop(225)).single() shouldContain tooMuch
            // The loop's key holds the workflow's.
            val alone = w.copy(steps = w.steps.filterNot { it is CheckedStep.ForEach })
            said(alone.copy(name = "a".repeat(239))).shouldBeEmpty()
            said(alone.copy(name = "a".repeat(240))).single() shouldContain tooMuch
        }

        "a document of two workflows checks and does not build" {
            val dir = project()
            val both =
                Files.readString(dir.resolve("$workflows/format_release.ttrp")) +
                    "\nworkflow second {\n    request: release_outcome\n    result: release_answer\n" +
                    "    return { outcome: request.route, message: request.reason }\n}\n"
            Files.writeString(dir.resolve("$workflows/format_release.ttrp"), both)
            shouldThrow<BundleAssembler.BundleRefused> { build(dir, "$workflows/format_release.ttrp") }
                .diagnostics
                .single()
                .message shouldBe "a document builds one workflow; give `second` a document of its own"
        }

        "ttrp check and ttrp explain read a workflow" {
            val file = "$workflows/release_blocked_order.ttrp"

            fun lines(run: ((String) -> Unit) -> Int): Pair<Int, String> {
                val out = mutableListOf<String>()
                return run { out += it } to out.joinToString("\n")
            }
            val dir = project()
            lines { TtrpCli.runCheck(dir.resolve(file), it, dir) } shouldBe (0 to "")
            val (code, said) = lines { TtrpCli.runExplain(dir.resolve(file), it, dir) }
            code shouldBe 0
            said shouldContain "answer := do format_release(because: reason, effect: release.effect"
            said shouldContain
                "write release · release_order_block · depends on an item an LLM chose from a closed list"
            val broken = project(Triple(file, "call read_order_block", "call read_block"))
            val (failed, why) = lines { TtrpCli.runCheck(broken.resolve(file), it, broken) }
            failed shouldBe 1
            why shouldContain "TTRP-WF-005"
            lines { TtrpCli.runExplain(broken.resolve(file), it, broken) }.first shouldBe 1
        }
    })

/** This manifest with [change] made in the one object that [owner] finds. */
private fun JsonObject.with(
    owner: (JsonObject) -> Boolean,
    change: (Map<String, JsonElement>) -> Map<String, JsonElement>,
): JsonObject {
    var found = 0

    fun walk(e: JsonElement): JsonElement =
        when (e) {
            is JsonObject -> {
                val inner = JsonObject(e.mapValues { walk(it.value) })
                if (owner(e)) JsonObject(change(inner)).also { found++ } else inner
            }
            is JsonArray -> JsonArray(e.map(::walk))
            else -> e
        }
    val changed = walk(this) as JsonObject
    check(found == 1) { "$found objects of the manifest are meant" }
    return changed
}
