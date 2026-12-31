// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.parser

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.PackageDecl
import org.tatrman.ttrp.ast.SchemaDecl

/** The line `package <name>` of a recipe, where it may stand, what the word still is, and words that say nothing. */
class PackageLineSpec :
    StringSpec({
        val recipe =
            "recipe {\n    key: customer.customer_id\n" +
                "    candidates c(out rows) target erp { rows = load(er.entity.customer) }\n" +
                "    decision d(in c) { c -> switch { yes: true } }\n}\n"

        fun found(
            text: String,
            file: String = "x.ttrp",
        ) = TtrpParser.parseString(text, file).diagnostics.map {
            "${it.location.line}:${it.location.column} ${it.id.id.removePrefix("TTRP-")} ${it.message}"
        }

        fun line(text: String) =
            TtrpParser.parseString(text, "x.ttrp").let { p ->
                withClue(p.diagnostics.joinToString("\n") { it.render() }) { p.diagnostics.shouldBeEmpty() }
                (p.document.statements.first() as PackageDecl).qname.text
            }

        "the line stands first, also behind comments" {
            val head = "package hartland.automation\nuses world \"hartland.worlds.demo\"\nimport hartland.*\n"
            line(head + recipe) shouldBe "hartland.automation"
            line("// a comment\n\npackage hartland // and another\n$recipe") shouldBe "hartland"
            line("package package.recipe\n$recipe") shouldBe "package.recipe"
        }

        "after another line, a second time or inside a block it is refused" {
            found("import hartland.*\npackage a.b\n$recipe") shouldBe
                listOf("2:0 PRS-012 the line `package a.b` stands after another line")
            found("package a\npackage b.c\n$recipe") shouldBe listOf("2:0 PRS-012 a second line `package b.c`")
            found("package a\n$recipe\npackage a\n") shouldBe listOf("8:0 PRS-012 a second line `package a`")
            found(recipe.replace("{ rows = load", "{ package a.b rows = load")) shouldBe
                listOf("3:40 PRS-012 the line `package a.b` stands inside a block")
        }

        "what is no recipe has no package" {
            val rules = "rules r(a: int) {\n    if a > 0 then yes else no\n}\n"
            found("package a.b\n$rules") shouldBe
                listOf("1:0 PRS-012 the line `package a.b` belongs to a recipe, and a rule set has no package")
            found("package a.b\nx = load(er.entity.customer)\nx -> display(\"x\")\n") shouldBe
                listOf("1:0 PRS-012 the line `package a.b` belongs to a recipe, and a program has no package")
            val steps = "workflow w {\n    request: r\n    result: s\n    return { a: request.a }\n}\n"
            found("package a.b\n$steps") shouldBe
                listOf("1:0 PRS-012 the line `package a.b` belongs to a recipe, and a workflow has no package")
            val yaml = "package: a.b\nrules r:\n  if:\n    - {if: 1 = 1, then: go}\n  else: {then: stop}\n"
            found(yaml, "x.ttrp.yaml") shouldBe
                listOf("1:0 PRS-012 the line `package a.b` belongs to a recipe, and a rule set has no package")
        }

        "the head of a Markdown page, whose recipe stands in another block, may have it" {
            found("package a.b\nuses world \"hartland.worlds.demo\"\nimport hartland.*\n").shouldBeEmpty()
            found("import hartland.*\npackage a.b\n") shouldBe
                listOf("2:0 PRS-012 the line `package a.b` stands after another line")
        }

        "the word stays a name" {
            val program =
                "def schema parcel { package: text, weight: int }\n" +
                    "package = load(er.entity.parcel)\n" +
                    "package -> filter(package = \"small\") -> display(\"small\")\n" +
                    "container packages(in package, out rows) target erp { rows = package -> sort(package) }\n" +
                    "package -> packages\n" +
                    "packages.rows -> store(package)\n"
            val parsed = TtrpParser.parseString(program, "x.ttrp")
            withClue(parsed.diagnostics.joinToString("\n") { it.render() }) { parsed.diagnostics.shouldBeEmpty() }
            val (schema, bound, chain) = parsed.document.statements
            (schema as SchemaDecl).columns.map { it.name } shouldBe listOf("package", "weight")
            (bound as Assignment).target shouldBe "package"
            (chain as ChainStmt).chain.elements.size shouldBe 3
        }

        "a word at the top that nothing goes into or comes out of is refused, once for a line" {
            found("imports hartland.model\n$recipe") shouldBe
                listOf("1:0 PRS-013 `imports hartland.model` stands alone and does nothing")
            found("$recipe\nowner finance\nready\n") shouldBe
                listOf(
                    "7:0 PRS-013 `owner finance` stands alone and does nothing",
                    "8:0 PRS-013 `ready` stands alone and does nothing",
                )
            found("x = load(er.entity.customer)\nx\nx -> display(\"x\")\n") shouldBe
                listOf("2:0 PRS-013 `x` stands alone and does nothing")
        }

        val nameless = "1:0 PRS-012 `package` has no name behind it"

        "the word without a name is refused, and so is a name behind a statement" {
            found("package\n$recipe") shouldBe listOf(nameless)
            found("package\nimport hartland.*\n$recipe") shouldBe listOf(nameless)
            found("package = load(er.entity.customer) y\npackage -> display(\"x\")\n") shouldBe
                listOf("1:35 PRS-013 `y` stands alone and does nothing")
        }

        "before a statement on the next line the word is what it was: a name alone" {
            for (next in listOf("x -> display(\"x\")", "x after y", "x = load(er.entity.customer)")) {
                withClue(next) { found("package\n$next\n") shouldBe listOf(nameless) }
            }
        }

        "nobody who has written a recipe with a mistake in it is told that it is none" {
            for (broken in listOf("recipe release {\n    as of: now\n}\n", "recipe\n    key: order.order_number\n")) {
                val ids = found("package a.b\n$broken").map { it.split(' ')[1] }
                withClue(broken) { ids.toSet() shouldBe setOf("PRS-001") }
            }
            // This one reads as a call of an operation `recipe` with a setting.
            found("package a.b\nrecipe {\n    key = order.order_number\n}\n") shouldBe
                listOf("3:4 PRS-014 `recipe` does not read this")
        }

        "the last word of a block is its result, and what a syntax error leaves over is not told twice" {
            found("container c(out rows) target erp { a = load(er.entity.customer) a }\n").shouldBeEmpty()
            found("x ->\n").map { it.substringAfter(' ').substringBefore(' ') } shouldBe listOf("PRS-001")
        }
    })
