// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.tatrman.ttr.yaml.YamlData
import java.nio.file.Files
import java.nio.file.Path

/** `pieces-yaml.schema.json` is written by hand; the reader's keys and the pieces of the tests hold it. */
class PieceSchemaSpec :
    StringSpec({
        val path = Path.of("../../grammar/schemas/pieces-yaml.schema.json")
        val tree = ObjectMapper().readTree(Files.readString(path))
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(tree)

        fun problems(yaml: String) =
            schema.validate(ObjectMapper().readTree(YamlData.read(yaml, "piece.ttrp.yaml").value.toString())).map {
                it.message
            }

        fun pieces(dir: String): List<Path> =
            Files.walk(Path.of(dir)).use { all ->
                all.filter { it.toString().endsWith(PieceFiles.YAML) }.sorted().toList()
            }

        "every key the reader knows is a key of the schema, and no other" {
            fun defOf(block: YamlBlock) =
                Regex("_(.)").replace(block.name.lowercase()) { it.groupValues[1].uppercase() }
            for (block in YamlBlock.entries) {
                withClue(block) {
                    val def = tree["\$defs"][defOf(block)]
                    def shouldNotBe null
                    def["additionalProperties"].asBoolean() shouldBe false
                    def["properties"].fieldNames().asSequence().toSet() shouldBe block.words.toSet()
                    def["patternProperties"]
                        ?.fieldNames()
                        ?.asSequence()
                        ?.toSet()
                        .orEmpty() shouldBe
                        block.named.map { "^$it \\S+$" }.toSet()
                }
            }
        }

        "every piece of the tests is valid" {
            val all =
                pieces("src/test/resources/pieces") +
                    pieces("../ttrp-graph/src/test/resources/fixtures/recipes/hero-yaml")
            all.size shouldBeGreaterThan 45
            all.flatMap { p -> problems(Files.readString(p)).map { "${p.fileName}: $it" } }.shouldBeEmpty()
        }

        "what the reader refuses for its shape, the schema refuses" {
            listOf(
                "rules r: {if: [{if: a, then: b}]}",
                "rules r: {switch: [a], else: {then: b}}",
                "rules r: {if: [{if: a, then: b, reason: c}], else: {then: d}}",
                "rules r: {if: [{if: a, then: b, because: 1}], else: {then: d}}",
                "import: a\nrules r: {if: [{if: a, then: b}], else: {then: d}}",
                "recipe: {context c: {ports: [out a], foreign: python}}",
                "workflow w: {steps: [{while: a}]}",
                "workflow w: {steps: {let a: 1}}",
                "workflow: {steps: []}",
            ).forEach { withClue(it) { problems(it) shouldNotBe emptyList<String>() } }
        }
    })
