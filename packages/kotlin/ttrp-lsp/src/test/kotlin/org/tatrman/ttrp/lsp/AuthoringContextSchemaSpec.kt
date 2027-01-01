// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.lsp

import com.google.gson.JsonParser
import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.parser.TtrpParser
import java.nio.file.Files
import java.nio.file.Path

/** The committed example instances must validate against the committed schema (T4.2.5). */
class AuthoringContextSchemaSpec :
    StringSpec({
        val schemaPath = Path.of("src/main/resources/authoring-context.schema.json")
        val examplesDir = Path.of("src/test/resources/authoring-context")

        listOf("hero-at-cursor.json", "bare-sql-no-cursor.json").forEach { name ->
            "example $name validates against authoring-context.schema.json" {
                val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                val schema = factory.getSchema(Files.readString(schemaPath))
                val instance = Files.readString(examplesDir.resolve(name))
                schema.validate(instance, InputFormat.JSON).map { it.message } shouldBe emptyList()
            }
        }

        // This one is compared with what the server answers (RecipeAuthoringContextSpec).
        "each step that an assistant is offered is one that the check knows" {
            val context = JsonParser.parseString(Files.readString(examplesDir.resolve("recipe-at-cursor.json")))
            val rosters = context.asJsonObject.getAsJsonObject("grammar").getAsJsonObject("dialectRosters")
            val steps = rosters.getAsJsonArray("ttrp").map { it.asString }
            steps shouldContain "union"

            fun isUnknown(step: String): Boolean =
                TtrpParser
                    .parseString("x = a -> $step(b)\n", "steps.ttrp")
                    .diagnostics
                    .any { it.message == "`$step` is no operation" }
            isUnknown("head") shouldBe true
            steps.filter { isUnknown(it) }.shouldBeEmpty()
        }
    })
