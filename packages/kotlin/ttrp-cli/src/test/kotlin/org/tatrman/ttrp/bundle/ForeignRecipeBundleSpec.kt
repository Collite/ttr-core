// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.throwables.shouldThrow
import org.tatrman.ttrp.emit.recipe.ForeignRecipeVerifier
import org.tatrman.ttrp.emit.recipe.ForeignRecipeCompiler
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttrp.cli.BuildCommand
import org.tatrman.ttrp.cli.TtrpCommand
import org.tatrman.ttrp.cli.TtrpCli
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import java.nio.file.Files
import java.nio.file.Path

class ForeignRecipeBundleSpec :
    FunSpec({
        fun locate(relative: String): Path {
            var dir: Path? = Path.of("").toAbsolutePath()
            while (dir != null) {
                val p = dir.resolve(relative)
                if (Files.exists(p)) return p
                dir = dir.parent
            }
            error(relative)
        }
        val fixture = locate("packages/kotlin/ttrp-cli/src/test/resources/foreign-python/return-share.ttrp")
        val project = Files.createTempDirectory("foreign-recipe")
        val models = project.resolve("models")
        val original = locate("packages/kotlin/ttrp-graph/src/test/resources/fixtures/recipes/model")
        Files.walk(original).use { paths ->
            paths.forEach { p ->
                val to = models.resolve(original.relativize(p))
                if (Files.isDirectory(p)) Files.createDirectories(to) else Files.copy(p, to)
            }
        }
        Files.writeString(project.resolve("modeler.toml"), "[ttrp]\nworld = \"hartland.worlds.demo\"\n")
        Files.writeString(
            models.resolve("hartland/automation/foreign.ttrm"),
            """
            package hartland.automation
            model automation
            def schema share_output { columns: [
              def column line_id { type: return_request_line.line_id },
              def column return_share { type: double }
            ] }
            """.trimIndent(),
        )

        fun source(text: String = Files.readString(fixture)): Path =
            project.resolve("return_share.ttrp").also {
                Files.writeString(it, text)
            }

        fun build(text: String = Files.readString(fixture)): Pair<Path, JsonObject> {
            val file = source(text)
            val out = Files.createTempDirectory("foreign-out")
            val result = TtrpCommand().subcommands(BuildCommand()).test("build $file --json --out $out")
            check(result.statusCode == 0) { result.stdout + result.stderr }
            val dir = out.resolve("return_share.bundle")
            return dir to Json.parseToJsonElement(Files.readString(dir.resolve("manifest.json"))).jsonObject
        }
        test("normal check and build emit a v4 typed materialized boundary") {
            val messages = mutableListOf<String>()
            val status = TtrpCli.runCheck(source(), messages::add)
            check(status == 0) { messages.joinToString("\n") }
            val (dir, m) = build()
            m.getValue("schemaVersion").jsonPrimitive.int shouldBe 4
            m
                .getValue("execution")
                .jsonObject
                .getValue("steps")
                .jsonArray
                .toString() shouldContain "return_share"
            m
                .getValue(
                    "recipe",
                ).jsonObject
                .getValue("foreignEvidence")
                .jsonObject
                .getValue("version")
                .jsonPrimitive.int shouldBe
                1
            val execution = m.getValue("execution").jsonObject
            execution.getValue("key").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("line_id")
            val input =
                Json
                    .parseToJsonElement(
                        Files.readString(dir.resolve("schemas/received.lines.json")),
                    ).jsonArray
                    .associate {
                        it.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content to
                            it.jsonObject
                    }
            input
                .getValue("orders")
                .getValue("physical")
                .jsonPrimitive.content shouldBe "int64"
            input
                .getValue("orders")
                .getValue("nullable")
                .jsonPrimitive.boolean shouldBe true
            input
                .getValue("orders")
                .getValue("required")
                .jsonPrimitive.boolean shouldBe true
            input
                .getValue("line_id")
                .getValue("nullable")
                .jsonPrimitive.boolean shouldBe false
            val output =
                Json
                    .parseToJsonElement(
                        Files.readString(dir.resolve("schemas/return_share.rows.json")),
                    ).jsonArray
                    .last()
                    .jsonObject
            output.getValue("physical").jsonPrimitive.content shouldBe "float64"
            output.getValue("nullable").jsonPrimitive.boolean shouldBe true
        }
        test("Python body only changes logic approval and leaves decision SQL unchanged") {
            val (a, am) = build()
            val (b, bm) =
                build(
                    Files
                        .readString(
                            fixture,
                        ).replace(
                            "pl.col(\"returns\") / pl.col(\"orders\")",
                            "pl.col(\"returns\") / pl.col(\"orders\") / 2",
                        ),
                )
            val af =
                am
                    .getValue("recipe")
                    .jsonObject
                    .getValue("fingerprints")
                    .jsonObject
            val bf =
                bm
                    .getValue("recipe")
                    .jsonObject
                    .getValue("fingerprints")
                    .jsonObject
            (af.getValue("text") == bf.getValue("text")) shouldBe false
            af.getValue("values") shouldBe bf.getValue("values")
            af.getValue("labels") shouldBe bf.getValue("labels")
            Files.readString(a.resolve("islands/way.reject_abuse.sql")) shouldBe
                Files.readString(b.resolve("islands/way.reject_abuse.sql"))
        }
        test("explanation edits preserve executable bytes and text approval") {
            val (a, am) = build()
            val (b, bm) = build(Files.readString(fixture).replace("above the limit", "over the threshold"))
            val af =
                am
                    .getValue("recipe")
                    .jsonObject
                    .getValue("fingerprints")
                    .jsonObject
            val bf =
                bm
                    .getValue("recipe")
                    .jsonObject
                    .getValue("fingerprints")
                    .jsonObject
            af.getValue("text") shouldBe bf.getValue("text")
            (af.getValue("labels") == bf.getValue("labels")) shouldBe false
            Files.readString(a.resolve("islands/way.reject_abuse.sql")) shouldBe
                Files.readString(b.resolve("islands/way.reject_abuse.sql"))
        }
        test("unsupported output scalar is refused by normal CLI") {
            val schema = models.resolve("hartland/automation/foreign.ttrm")
            val before = Files.readString(schema)
            try {
                Files.writeString(schema, before.replace("type: double", "type: object"))
                val messages = mutableListOf<String>()
                TtrpCli.runCheck(source(), messages::add) shouldBe 1
                messages.joinToString("\n") shouldContain "unsupported foreign scalar"
            } finally {
                Files.writeString(schema, before)
            }
        }
        test("typed v4 slice refuses text versus numeric predicate") {
            val messages = mutableListOf<String>()
            val file = source(Files.readString(fixture).replace("return_share > 0.20", "return_share > \"bad\""))
            TtrpCli.runCheck(file, messages::add) shouldBe 1
            messages.joinToString("\n") shouldContain "numeric"
        }
        test("canonical evidence has stable byte and hash vectors") {
            val input = Json.parseToJsonElement("{\"z\":[\"a\\nb\",true],\"a\":\"é\"}")
            val expected = "{\"a\":\"é\",\"z\":[\"a\\nb\",true]}"
            ForeignRecipeCompiler.canonical(input) shouldBe expected
            ForeignRecipeCompiler.hash(expected) shouldBe
                "sha256:77ee7c8f0b5ac0e72fda72706f5f91a31ca830a09124943b256829e9e8a81ee9"
        }
        test("verified artifact refuses tampering missing body and the old approval") {
            val (dir, m) = build()
            val approved =
                m
                    .getValue(
                        "recipe",
                    ).jsonObject
                    .getValue("fingerprints")
                    .jsonObject
                    .getValue("text")
                    .jsonPrimitive.content
            ForeignRecipeVerifier.verify(dir, approved)
            val body = dir.resolve("islands/return_share.rows.py")
            val original = Files.readString(body)
            Files.writeString(body, original + "# tampered\n")
            shouldThrow<IllegalArgumentException> { ForeignRecipeVerifier.verify(dir, approved) }
            Files.delete(body)
            shouldThrow<IllegalArgumentException> { ForeignRecipeVerifier.verify(dir, approved) }
            val (changed, _) =
                build(
                    Files
                        .readString(
                            fixture,
                        ).replace(
                            "pl.col(\"returns\") / pl.col(\"orders\")",
                            "pl.col(\"returns\") / pl.col(\"orders\") / 2",
                        ),
                )
            shouldThrow<IllegalArgumentException> { ForeignRecipeVerifier.verify(changed, approved) }
        }
        test("v4 manifest validates against its version-specific schema") {
            val (dir, _) = build()
            val schema =
                JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(
                    ForeignRecipeCompiler::class.java.getResourceAsStream("/schemas/bundle-manifest-v4.schema.json")!!,
                )
            schema.validate(ObjectMapper().readTree(Files.readString(dir.resolve("manifest.json")))).toList() shouldBe
                emptyList()
        }
        test("v4 writer evidence is nested and requires independent metadata verification") {
            val file = models.resolve("hartland/automation/foreign.ttrm")
            val before = Files.readString(file)
            try {
                Files.writeString(
                    file,
                    before +
                        """

                        def action stamp {
                            columns: [def column line { type: return_request_line.line_id },
                                      def column state { type: return_request_line.state, optional: true }]
                            sinks: { native: writer }
                            writer_defaults: { state: { expression: "'received'" } }
                            approval: none
                        }
                        """.trimIndent(),
                )
                val source =
                    Files
                        .readString(fixture)
                        .replace("set_state { line: line_id, to: rejected }", "stamp { line: line_id }")
                        .replace("set_state { line: line_id, to: received }", "stamp { line: line_id }")
                val (dir, m) = build(source)
                val recipe = m.getValue("recipe").jsonObject
                val writer =
                    recipe
                        .getValue("foreignEvidence")
                        .jsonObject
                        .getValue("writer")
                        .jsonObject
                writer.getValue("version").jsonPrimitive.int shouldBe 2
                val approved =
                    recipe
                        .getValue("fingerprints")
                        .jsonObject
                        .getValue("text")
                        .jsonPrimitive.content
                shouldThrow<IllegalArgumentException> { ForeignRecipeVerifier.verify(dir, approved) }
                var checked = false
                ForeignRecipeVerifier.verify(dir, approved) { evidence ->
                    checked = true
                    evidence
                        .getValue(
                            "actions",
                        ).jsonObject.values
                        .all { it.jsonPrimitive.content.startsWith("sha256:") }
                }
                checked shouldBe true
            } finally {
                Files.writeString(file, before)
            }
        }
        test("numeric route predicate refuses a declared text parameter") {
            val file = models.resolve("hartland/automation/foreign.ttrm")
            val before = Files.readString(file)
            try {
                Files.writeString(file, before + "\ndef parameter bad_threshold { type: text, value: \"bad\" }\n")
                val text =
                    Files
                        .readString(fixture)
                        .replace(
                            "key: return_request_line.line_id",
                            "key: return_request_line.line_id\nparameters: [bad_threshold]",
                        ).replace("return_share > 0.20", "return_share > :bad_threshold")
                val messages = mutableListOf<String>()
                TtrpCli.runCheck(source(text), messages::add) shouldBe 1
                messages.joinToString("\n") shouldContain "numeric predicate"
            } finally {
                Files.writeString(file, before)
            }
        }
        test("manifest invocation cannot differ from the approved execution descriptor") {
            val (dir, m) = build()
            val approved =
                m
                    .getValue(
                        "recipe",
                    ).jsonObject
                    .getValue("fingerprints")
                    .jsonObject
                    .getValue("text")
                    .jsonPrimitive.content
            val islands =
                m.getValue("islands").jsonArray.map { element ->
                    val island = element.jsonObject
                    if (island.getValue("name").jsonPrimitive.content == "return_share") {
                        JsonObject(
                            island + ("invocation" to JsonPrimitive("different-runtime")),
                        )
                    } else {
                        island
                    }
                }
            Files.writeString(
                dir.resolve("manifest.json"),
                JsonObject(
                    m + ("islands" to JsonArray(islands)),
                ).toString(),
            )
            shouldThrow<IllegalArgumentException> { ForeignRecipeVerifier.verify(dir, approved) }
        }
    })
