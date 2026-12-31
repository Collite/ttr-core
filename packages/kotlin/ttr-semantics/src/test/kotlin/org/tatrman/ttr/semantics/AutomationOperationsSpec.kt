// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.semantics

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.ttr.parser.loader.TtrLoader

/**
 * The property contract of operations, LLM calls, their lists, clients, and a workflow's deployments and grants: one
 * valid project, and `cases.json`, each case one edit of it with the findings it must give. The TypeScript twin
 * `automation-operations.test.ts` reads the same files.
 */
class AutomationOperationsSpec :
    StringSpec({
        fun text(name: String) =
            requireNotNull(object {}.javaClass.classLoader.getResource("automation/operations/$name")).readText()

        val base = listOf("model", "query", "world").associateWith { text("$it.ttrm") }

        fun findings(files: Map<String, String>): List<AutomationDiagnostic> =
            AutomationValidator
                .validate(
                    files.map { (name, source) ->
                        TtrLoader.parseString(source, "$name.ttrm").also { it.errors shouldBe emptyList() }
                    },
                    workflows = setOf("release_order", "my_orders"),
                    recipes = setOf("release_stock_block"),
                ).filter { it.severity != "info" }

        "the project as written has no finding" { findings(base) shouldBe emptyList() }

        "a recipe is accepted by name, and that is said, when the names of the recipes are not given" {
            val world = base.getValue("world").replace("recipe: *", "recipe: release_stock_block")
            AutomationValidator
                .validate(
                    (base + ("world" to world)).map { (name, source) -> TtrLoader.parseString(source, "$name.ttrm") },
                ).filter { it.code == "ttr/automation-recipe-precatalog" }
                .map { it.severity to it.message } shouldBe
                listOf("info" to "grant: recipe 'release_stock_block' is not in the catalog yet (accepted by name)")
        }

        for (case in Json.parseToJsonElement(text("cases.json")).jsonArray.map { it.jsonObject }) {
            fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
            val name = case.string("name")
            name {
                val file = case.string("file")
                val source = base.getValue(file)
                source.split(case.string("replace")).size shouldBe 2
                // `beside` is one more text of the model
                val beside = case["beside"]?.let { mapOf("beside" to it.jsonPrimitive.content) }.orEmpty()
                val got = findings(base + (file to source.replace(case.string("replace"), case.string("by"))) + beside)
                val expected =
                    case.getValue("expect").jsonArray.map { e -> e.jsonArray.map { it.jsonPrimitive.content } }
                // a finding that is no error has its severity beside it
                got.zip(expected).forEach { (g, e) -> if (e.size > 2) g.severity shouldBe e[2] }
                got.map { listOf(it.code, it.message) } shouldBe expected.map { it.take(2) }
            }
        }
    })
