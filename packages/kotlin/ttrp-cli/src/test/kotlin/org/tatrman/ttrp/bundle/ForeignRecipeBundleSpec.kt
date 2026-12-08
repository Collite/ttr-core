// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.*
import org.tatrman.ttrp.cli.BuildCommand
import org.tatrman.ttrp.cli.TtrpCommand
import org.tatrman.ttrp.cli.TtrpCli
import java.nio.file.Files
import java.nio.file.Path

class ForeignRecipeBundleSpec : FunSpec({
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
    Files.walk(original).use { paths -> paths.forEach { p ->
        val to = models.resolve(original.relativize(p))
        if (Files.isDirectory(p)) Files.createDirectories(to) else Files.copy(p, to)
    } }
    Files.writeString(project.resolve("modeler.toml"), "[ttrp]\nworld = \"hartland.worlds.demo\"\n")
    Files.writeString(models.resolve("hartland/automation/foreign.ttrm"), """
        package hartland.automation
        model automation
        def schema share_output { columns: [
          def column line_id { type: return_request_line.line_id },
          def column return_share { type: double }
        ] }
    """.trimIndent())
    fun source(text: String = Files.readString(fixture)): Path = project.resolve("return_share.ttrp").also { Files.writeString(it, text) }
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
        m.getValue("execution").jsonObject.getValue("steps").jsonArray.toString() shouldContain "return_share"
        m.getValue("recipe").jsonObject.getValue("foreignEvidence").jsonObject.getValue("version").jsonPrimitive.int shouldBe 1
        val execution = m.getValue("execution").jsonObject
        execution.getValue("key").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("line_id")
        val input = Json.parseToJsonElement(Files.readString(dir.resolve("schemas/received.lines.json"))).jsonArray.associate { it.jsonObject.getValue("name").jsonPrimitive.content to it.jsonObject }
        input.getValue("orders").getValue("physical").jsonPrimitive.content shouldBe "int64"
        input.getValue("orders").getValue("nullable").jsonPrimitive.boolean shouldBe true
        input.getValue("orders").getValue("required").jsonPrimitive.boolean shouldBe true
        input.getValue("line_id").getValue("nullable").jsonPrimitive.boolean shouldBe false
        val output = Json.parseToJsonElement(Files.readString(dir.resolve("schemas/return_share.rows.json"))).jsonArray.last().jsonObject
        output.getValue("physical").jsonPrimitive.content shouldBe "float64"
        output.getValue("nullable").jsonPrimitive.boolean shouldBe true
    }
    test("Python body only changes logic approval and leaves decision SQL unchanged") {
        val (a, am) = build()
        val (b, bm) = build(Files.readString(fixture).replace("pl.col(\"returns\") / pl.col(\"orders\")", "pl.col(\"returns\") / pl.col(\"orders\") / 2"))
        val af = am.getValue("recipe").jsonObject.getValue("fingerprints").jsonObject
        val bf = bm.getValue("recipe").jsonObject.getValue("fingerprints").jsonObject
        (af.getValue("text") == bf.getValue("text")) shouldBe false
        af.getValue("values") shouldBe bf.getValue("values")
        af.getValue("labels") shouldBe bf.getValue("labels")
        Files.readString(a.resolve("islands/way.reject_abuse.sql")) shouldBe Files.readString(b.resolve("islands/way.reject_abuse.sql"))
    }
    test("explanation edits preserve executable bytes and text approval") {
        val (a, am) = build()
        val (b, bm) = build(Files.readString(fixture).replace("above the limit", "over the threshold"))
        val af = am.getValue("recipe").jsonObject.getValue("fingerprints").jsonObject
        val bf = bm.getValue("recipe").jsonObject.getValue("fingerprints").jsonObject
        af.getValue("text") shouldBe bf.getValue("text")
        (af.getValue("labels") == bf.getValue("labels")) shouldBe false
        Files.readString(a.resolve("islands/way.reject_abuse.sql")) shouldBe Files.readString(b.resolve("islands/way.reject_abuse.sql"))
    }
    test("unsupported output scalar is refused by normal CLI") {
        val schema = models.resolve("hartland/automation/foreign.ttrm")
        val before = Files.readString(schema)
        try {
            Files.writeString(schema, before.replace("type: double", "type: object"))
            val messages = mutableListOf<String>()
            TtrpCli.runCheck(source(), messages::add) shouldBe 1
            messages.joinToString("\n") shouldContain "unsupported foreign scalar"
        } finally { Files.writeString(schema, before) }
    }
    test("typed v4 slice refuses text versus numeric predicate") {
        val messages = mutableListOf<String>()
        val file = source(Files.readString(fixture).replace("return_share > 0.20", "return_share > \"bad\""))
        TtrpCli.runCheck(file, messages::add) shouldBe 1
        messages.joinToString("\n") shouldContain "numeric"
    }
})
