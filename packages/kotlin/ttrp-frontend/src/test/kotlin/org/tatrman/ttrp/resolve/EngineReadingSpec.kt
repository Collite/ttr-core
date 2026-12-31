// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.FragmentDecomposition
import org.tatrman.ttrp.project.TtrpManifest
import java.nio.file.Files
import java.nio.file.Path

/** What a text may say depends on the engine that its container names: a database runs it, a Polars script is made. */
class EngineReadingSpec :
    StringSpec({
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .flatMap { sequenceOf(it.resolve(DISPLAY), it.resolve("packages/kotlin/ttrp-frontend/$DISPLAY")) }
                .first { Files.isDirectory(it) }
        val checker = TtrpChecker(TtrpManifest(world = "shop.worlds.local", manifestDir = root))

        fun check(
            target: String,
            language: String,
            text: String,
        ) = checker.check(
            "raw = load(files.orders, schema: orders_csv)\n\n" +
                "container review(in o, out found) target $target \"\"\"$language\n$text\n\"\"\"\n\n" +
                "raw -> review.o\nreview.found -> display(found)\n",
            "engine.ttrp",
        )

        fun reading(report: TtrpChecker.Report): FragmentDecomposition =
            report.document.statements
                .filterIsInstance<ContainerDecl>()
                .single()
                .let { (it.body as FragmentBody).decomposition!! }

        val refused =
            mapOf(
                "TTRP-SQL-016" to "SELECT COUNT(a.order_id) AS n FROM o a GROUP BY a.status + 1",
                "TTRP-SQL-017" to "SELECT a.order_id FROM o a ORDER BY 1",
                "TTRP-SQL-019" to "SELECT a.order_id FROM o a ORDER BY a.order_id NULLS FIRST",
                "TTRP-SQL-020" to "SELECT a.order_id FROM o a ORDER BY a.order_id LIMIT 2 OFFSET 1",
                "TTRP-SQL-023" to "SELECT a.email, COUNT(a.order_id) AS n FROM o a GROUP BY a.status",
                "TTRP-SQL-024" to "SELECT a.order_id FROM o a ORDER BY a.email",
            )

        for ((id, text) in refused) {
            "$id is said of a program on Polars, by its name, and not of one on a database" {
                val found = check("pl", "sql", text).errors
                withClue(found) {
                    found.map { it.id.id } shouldContain id
                    val said = found.first { it.id.id == id }
                    ("a recipe" in said.message || "a recipe" in said.suggestedAlternative.orEmpty()) shouldBe false
                    ("a Polars program" in said.message + said.suggestedAlternative) shouldBe true
                }
                check("pg", "sql", text).diagnostics.map { it.id.id } shouldNotContain id
            }
        }

        "a sort downwards is in the steps of a program on Polars, and a database's text keeps its reading" {
            for ((language, text) in listOf(
                "sql" to "SELECT a.order_id FROM o a ORDER BY a.order_id DESC",
                "pandas" to "o.sort(by: order_id, dir: desc).select(order_id)",
            )) {
                val polars = check("pl", language, text)
                polars.errors shouldBe emptyList()
                reading(polars).compiled shouldBe true
                ("descending=true" in reading(polars).statements.toString()) shouldBe true
                val database = reading(check("pg", language, text))
                database.compiled shouldBe false
                ("descending=true" in database.statements.toString()) shouldBe false
            }
        }

        "what a text says wrong on every engine is said once" {
            val text = "SELECT a.order_id FROM o a LIMIT 2"
            for (target in listOf("pl", "pg")) {
                check(target, "sql", text).errors.map { it.id.id } shouldBe listOf("TTRP-SQL-014")
            }
        }

        "an argument that a method of TTR-pandas does not read is an error on Polars" {
            for (text in listOf(
                "o.select(order_id, twice: order_id * 2)",
                "o.sort(by: order_id).limit(2, offset: 1)",
                "o.sort(by: order_id).limit(count: 2)",
                "o.sort(by: order_id).limit()",
                "o.join(right: o, kind: left, on: left.order_id == right.status)",
                "o.join(right: o, type: outer, on: left.order_id == right.status)",
            )) {
                withClue(text) { check("pl", "pandas", text).errors.map { it.id.id } shouldContain "TTRP-PD-010" }
            }
        }
    }) {
    private companion object {
        const val DISPLAY = "src/test/resources/display"
    }
}
