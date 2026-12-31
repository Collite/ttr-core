// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.recipe

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.ttrp.bundle.RecipeRuleTable
import org.tatrman.ttrp.bundle.RunManifest
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.emit.rules.RuleCandidates
import org.tatrman.ttrp.emit.rules.RuleInputBinding
import org.tatrman.ttrp.emit.rules.RuleSetSql
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.rules.CheckedRuleSet
import org.tatrman.ttrp.rules.RuleSetChecker

/** The table of a rule set in the manifest is the one that decides, as its author would write it. */
class RuleSetTableSpec :
    StringSpec({
        fun ruleSet(
            text: String,
            name: String = "r",
        ): CheckedRuleSet {
            val library = RuleSetChecker().check(listOf(TtrpParser.parseString(text, "$name.ttrp").document))
            library.diagnostics.filter { it.severity == Severity.ERROR }.map { it.render() } shouldBe emptyList()
            return library.ruleSets.getValue(name)
        }

        fun RecipeRuleTable.json() = RunManifest.JSON.encodeToJsonElement(RecipeRuleTable.serializer(), this)

        // The part of the manifest's schema that a table has to fit.
        val file = javaClass.getResourceAsStream("/schemas/bundle-manifest-v5.schema.json")!!.reader().readText()
        val part =
            buildJsonObject {
                put("\$ref", "#/\$defs/ruleTable")
                put("\$defs", Json.parseToJsonElement(file).jsonObject.getValue("\$defs"))
            }
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(part.toString())

        fun RecipeRuleTable.faults() = schema.validate(ObjectMapper().readTree(json().toString())).map { it.message }

        /** Every table here fits the schema. */
        fun table(
            text: String,
            name: String = "r",
        ) = RuleSetTable.of(ruleSet(text, name)).also { it.faults().shouldBeEmpty() }

        "a whole table: inputs, named values, columns, rows and the else, and nothing that is not there" {
            table(
                """
                def schema invoice { open_amount: decimal(12,2) }
                // The author's remark stays in the text.
                rules r(overdue: set of invoice, tolerance: decimal(12,2)) {
                    n    := count(overdue)
                    owed := sum(overdue.open_amount)
                    switch n; owed {
                        mode: first
                        case 0                : release because "no overdue invoice"
                        case > 0; < tolerance : release because "owed {owed} is under the tolerance"
                        case > 0; null        : keep
                        else                  : keep because "{n} overdue" set amount_owed := owed + 1, seen := n
                    }
                }
                """.trimIndent(),
            ).json() shouldBe
                Json.parseToJsonElement(
                    """
                    {
                      "inputs": [
                        {"name": "overdue", "type": "invoice", "set": true},
                        {"name": "tolerance", "type": "decimal(12,2)", "set": false}
                      ],
                      "bindings": [
                        {"name": "n", "value": "count(overdue)"},
                        {"name": "owed", "value": "sum(overdue.open_amount)"}
                      ],
                      "columns": ["n", "owed"],
                      "mode": "first",
                      "rows": [
                        {"row": 1, "cells": ["0", "-"], "route": "release", "because": "no overdue invoice"},
                        {"row": 2, "cells": ["> 0", "< tolerance"], "route": "release",
                         "because": "owed {owed} is under the tolerance"},
                        {"row": 3, "cells": ["> 0", "null"], "route": "keep"}
                      ],
                      "otherwise": {"route": "keep", "because": "{n} overdue",
                        "values": [{"name": "amount_owed", "value": "owed + 1"}, {"name": "seen", "value": "n"}]}
                    }
                    """.trimIndent(),
                )
        }

        "each kind of cell stands in the language's own spelling" {
            table(
                "rules r(a: int, b: int) { switch a { mode: first " +
                    "case <= -3 : a  case [1..5) : b  case (5..b] : c  case 2, 3, > 9 : d  " +
                    "case not(1, null) : e  case null : f  case <> 4 : g  case - : h } }",
            ).rows.map { it.cells.single() } shouldContainExactly
                listOf("<= -3", "[1..5)", "(5..b]", "2, 3, > 9", "not(1, null)", "null", "<> 4", "-")
        }

        "a text keeps its quotes, and a calculation has brackets only where it needs them" {
            val t =
                table(
                    "rules r(a: int, b: text) { x := (a + 1) * 2 + a switch b; x { mode: first " +
                        "case \"web\"; > a : one  case 'a \"b\"' : two  else : three } }",
                )
            t.bindings!!.single().value shouldBe "(a + 1) * 2 + a"
            t.rows.map { it.cells } shouldContainExactly
                listOf(listOf("\"web\"", "> a"), listOf("'a \"b\"'", "-"))
        }

        "nested cases, left-out cells and named cells are the flat rows that decide" {
            val t =
                table(
                    """
                    rules r(a: int, b: text, c: bool) {
                        switch a; b; c {
                            mode: first
                            case 1 : {
                                case "x"       : one
                                case "y"; true : two
                                case c false   : three
                            }
                            case 2           : four
                            case b "z", null : five
                            case -; -; true  : six
                            else             : seven
                        }
                    }
                    """.trimIndent(),
                )
            t.columns shouldContainExactly listOf("a", "b", "c")
            t.rows.map { "${it.row} ${it.cells.joinToString("; ")} : ${it.route}" } shouldContainExactly
                listOf(
                    "1 1; \"x\"; - : one",
                    "2 1; \"y\"; true : two",
                    "3 1; -; false : three",
                    "4 2; -; - : four",
                    "5 -; \"z\", null; - : five",
                    "6 -; -; true : six",
                )
        }

        "the mode: one that is not written is `exclusive`" {
            fun mode(written: String) =
                table("rules r(a: int) { switch a { $written case > 0 : up  else : down } }").mode
            mode("") shouldBe "exclusive"
            mode("mode: exclusive") shouldBe "exclusive"
            mode("mode: first") shouldBe "first"
            mode("mode: all") shouldBe "all"
        }

        "a table without an else has none" {
            val t = table("rules r(a: int) { switch a { case null : missing  case not(null) : there } }")
            t.otherwise shouldBe null
            t.json().jsonObject.keys shouldBe setOf("inputs", "columns", "mode", "rows")
        }

        "an `if` has no columns: a row for each branch, with its condition as the one cell" {
            table(
                "rules r(a: int, b: text) { if a > 1 and b = \"x\" then one because \"{a}\" " +
                    "else if a is null then two set seen := 0 else three }",
            ).json() shouldBe
                Json.parseToJsonElement(
                    """
                    {
                      "inputs": [
                        {"name": "a", "type": "int", "set": false}, {"name": "b", "type": "text", "set": false}
                      ],
                      "form": "if",
                      "columns": [],
                      "mode": "first",
                      "rows": [
                        {"row": 1, "cells": ["a > 1 and b = \"x\""], "route": "one", "because": "{a}"},
                        {"row": 2, "cells": ["a is null"], "route": "two", "values": [{"name": "seen", "value": "0"}]}
                      ],
                      "otherwise": {"route": "three"}
                    }
                    """.trimIndent(),
                )
        }

        "a rule set that uses another names it, and has its own rows only" {
            val text =
                "rules risk(owed: decimal(12,2)) { if owed > 100 then high else low }\n" +
                    "rules r(owed: decimal(12,2)) { k := risk(owed: owed) switch k { " +
                    "case \"high\" : keep because \"{k.because}\"  else : release } }"
            val t = table(text)
            t.bindings!!.single().value shouldBe "risk(owed: owed)"
            t.rows.single().because shouldBe "{k.because}"
        }

        "the number of a row is the one that the decision explains itself with, and the else's is the next" {
            val checked =
                ruleSet(
                    """
                    rules r(a: int, b: text) {
                        switch a; b {
                            mode: first
                            case 1 : {
                                case "x" : one
                                case "y" : two
                            }
                            case > 5; "z" : three
                            case 3        : four
                            else          : five
                        }
                    }
                    """.trimIndent(),
                )
            val t = RuleSetTable.of(checked)
            val sql =
                RuleSetSql.lower(
                    checked,
                    RuleCandidates("orders", listOf("id")),
                    mapOf("a" to RuleInputBinding.Value(":a"), "b" to RuleInputBinding.Value(":b")),
                )
            // What the statement says of a row that did not fire: its number and the cell that failed.
            val told =
                Regex("""\{"row":(\d+),"fired":false,"failed":(\{"column":"\w+","test":"(?:[^"\\]|\\.)*"),"actual":""")
                    .findAll(sql)
                    .map { m ->
                        val failed = Json.parseToJsonElement(m.groupValues[2] + "}").jsonObject
                        Triple(
                            m.groupValues[1].toInt(),
                            failed.getValue("column").jsonPrimitive.content,
                            failed.getValue("test").jsonPrimitive.content,
                        )
                    }.toSet()
            told.shouldNotBeEmpty()
            told.map { it.first }.toSet() shouldBe t.rows.map { it.row }.toSet()
            for ((row, column, test) in told) {
                withClue("row $row, $column") {
                    t.rows.single { it.row == row }.cells[t.columns.indexOf(column)] shouldBe test
                }
            }
            sql shouldContain "ELSE ${t.rows.last().row + 1} END"
        }

        "the schema refuses a form that there is not, and a table without rows" {
            val t = table("rules r(a: int) { if a > 0 then up else down }")
            t.copy(form = "switch").faults().shouldNotBeEmpty()
            t.copy(rows = emptyList()).faults().shouldNotBeEmpty()
        }

        "no place in a file and no remark of the author is in it" {
            val t =
                table("// a secret remark\nrules r(a: int) { /* another */ if a > 0 then up else down }")
            val text = t.json().toString()
            for (word in listOf("remark", "another", "r.ttrp", "line")) (word in text) shouldBe false
        }
    })
