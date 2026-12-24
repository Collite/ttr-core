// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.CellTest
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.project.TtrpManifest
import org.tatrman.ttrp.resolve.TtrpChecker
import java.nio.file.Files
import java.nio.file.Path

/** Rule sets in the front half: the short forms are flat rows, names resolve across documents, every refusal is named. */
class RuleSetCheckerSpec :
    StringSpec({

        fun library(vararg texts: String): RuleLibrary {
            val documents =
                texts.mapIndexed { i, t ->
                    val parsed = TtrpParser.parseString(t, "doc$i.ttrp")
                    withClue(
                        parsed.diagnostics.joinToString("\n") { it.render() },
                    ) { parsed.diagnostics.shouldBeEmpty() }
                    parsed.document
                }
            return RuleSetChecker().check(documents)
        }

        fun sound(vararg texts: String): Map<String, CheckedRuleSet> {
            val lib = library(*texts)
            withClue(lib.diagnostics.joinToString("\n") { it.render() }) { lib.diagnostics.shouldBeEmpty() }
            return lib.ruleSets
        }

        fun decl(text: String): RulesDecl =
            TtrpParser
                .parseString(text, "x.ttrp")
                .also { p ->
                    withClue(p.diagnostics.joinToString("\n") { it.render() }) { p.diagnostics.shouldBeEmpty() }
                }.document.statements
                .filterIsInstance<RulesDecl>()
                .single()

        fun rows(text: String): List<String> =
            (decl(text).decisions.single() as RuleTable).rows.map { row ->
                row.cells.joinToString(
                    "; ",
                ) { c -> if (c.tests.isEmpty()) "-" else c.tests.joinToString(", ") { RuleText.test(it) } } +
                    " : " + row.outcome.route
            }

        // ---- refusals ----

        val refused =
            Path.of(requireNotNull(RuleSetCheckerSpec::class.java.getResource("/rules/refused")).toURI())
        val fixtures = Files.list(refused).use { l -> l.sorted().toList() }

        for (file in fixtures) {
            "refused: ${file.fileName}" {
                val text = Files.readString(file)
                val expected = requireNotNull(Regex("// (?:refused|reported): (\\S+)").find(text)).groupValues[1]
                val parsed = TtrpParser.parseString(text, file.toString())
                val lib = RuleSetChecker().check(listOf(parsed.document))
                val found = parsed.diagnostics + lib.diagnostics
                withClue(found.joinToString("\n") { it.render() }) {
                    found.map { it.id.id }.toSet() shouldBe setOf(expected)
                    val severity = if ("// reported: " in text) Severity.WARNING else Severity.ERROR
                    found.all { it.severity == severity && it.suggestedAlternative != null } shouldBe true
                }
            }
        }

        "every reason to refuse a rule set has a fixture" {
            // 019 takes two documents: "across two documents" below.
            val covered =
                fixtures
                    .map { it.fileName.toString() }
                    .filterNot { it.startsWith("prs-") }
                    .map { "TTRP-RUL-" + it.take(3) }
                    .toSet() + TtrpDiagnosticId.RUL_019.id
            TtrpDiagnosticId.entries
                .map { it.id }
                .filter { it.startsWith("TTRP-RUL-") }
                .toSet() shouldBe covered
        }

        "a problem in a used rule set is reported where it is, and the document that uses it says so" {
            val lib =
                library(
                    "rules a(x: int) { if y > 0 then yes else no }",
                    "rules b(x: int) { i := a(x: x)  if i = \"yes\" then yes else no }",
                )
            lib.diagnosticsOf("doc0.ttrp").map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.RUL_003)
            lib.diagnosticsOf("doc1.ttrp").map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.RUL_019)
            lib.ruleSets.keys.shouldBeEmpty()
        }

        "a circle names its members" {
            library(
                "rules r(a: int) { x := y  y := z  z := x  if x > 0 then yes else no }",
            ).diagnostics.single().message shouldBe
                "`x` uses `y` uses `z` uses `x`"
        }

        // ---- the short forms ----

        "a nested case, left-out cells and named cells are flat rows" {
            rows(
                """
                rules r(a: int, b: text, c: bool) {
                    switch a; b; c {
                        case 1 : {
                            case "x"       : one
                            case "y"; true : two
                            case c false   : three
                        }
                        case 2           : four
                        case b "z", null : five
                        case -; -; true  : six
                    }
                }
                """.trimIndent(),
            ) shouldContainExactly
                listOf(
                    "1; \"x\"; - : one",
                    "1; \"y\"; true : two",
                    "1; -; false : three",
                    "2; -; - : four",
                    "-; \"z\", null; - : five",
                    "-; -; true : six",
                )
        }

        "a case two levels deep goes on from the last column" {
            rows(
                "rules r(a: int, b: int, c: int) { switch a; b; c { case 1 : { case 2 : { case 3 : deep } } } }",
            ) shouldContainExactly
                listOf("1; 2; 3 : deep")
        }

        "the cells: comparisons, ranges with open and closed ends, lists, not, negative numbers" {
            rows(
                "rules r(a: int, b: int) { switch a { " +
                    "case <= -3 : a  case [1..5) : b  case (5..b] : c  case 2, 3, > 9 : d  " +
                    "case not(1, null) : e  case <> 4 : f } }",
            ) shouldContainExactly
                listOf("<= -3 : a", "[1..5) : b", "(5..b] : c", "2, 3, > 9 : d", "not(1, null) : e", "<> 4 : f")
        }

        "a bare null is the missing value, never an equality" {
            val cell =
                (
                    decl(
                        "rules r(a: int) { switch a { case null : x } }",
                    ).decisions.single() as RuleTable
                ).rows[0].cells[0]
            (cell.tests.single() is CellTest.Missing) shouldBe true
        }

        "if … then … else is an expression everywhere and folds to case when" {
            val e = TtrpParser.parseExpression("if a > 1 then 'x' else if a > 0 then 'y' else 'z'", "e").expression
            (e is CaseWhen) shouldBe true
        }

        "the new words stay names" {
            val doc = TtrpParser.parseString("rules = if -> filter(rules > 1)", "x.ttrp")
            withClue(doc.diagnostics.joinToString { it.render() }) { doc.diagnostics.shouldBeEmpty() }
        }

        "a value named by a temporal word follows an expression" {
            decl("rules r(a: int) { x := a  before := a + 1  if x > before then yes else no }").bindings.map {
                it.name
            } shouldContainExactly
                listOf("x", "before")
        }

        // ---- a named piece of a project ----

        val inner =
            "rules risk(owed: decimal(12,2)) { " +
                "if owed > 100 then high because \"{owed}\" set limit := 50 else low }"

        "a rule set finds another across documents, with its route, its reason and its values" {
            val sets =
                sound(
                    "rules order(owed: decimal(12,2)) { r := risk(owed: owed)  " +
                        "if r = \"high\" and r.limit > 10 then keep because \"{r.because}\" else release }",
                    inner,
                )
            sets.getValue("order").uses shouldBe setOf("risk")
            sets.getValue("risk").values shouldBe mapOf("limit" to RuleType.INT)
        }

        "named values are put in the order of their use" {
            sound("rules r(a: int) { x := y + 1  y := a  if x > 0 then yes else no }").getValue("r").bindings.map {
                it.name
            } shouldBe
                listOf("y", "x")
        }

        "the fingerprint holds the text and every rule set it uses, and no layout" {
            val outer =
                "rules order(owed: decimal(12,2)) { " +
                    "r := risk(owed: owed) if r = \"high\" then keep else release }"
            val spaced =
                "// a comment\nrules order(\n  owed: decimal(12, 2)\n) {\n  r := risk(owed: owed)\n" +
                    "  if r = \"high\" then keep\n  else release\n}"
            val print = sound(outer, inner).getValue("order").fingerprint
            print shouldContain Regex("^sha256:[0-9a-f]{64}$")
            sound(spaced, inner).getValue("order").fingerprint shouldBe print
            sound(outer, inner.replace("100", "101")).getValue("order").fingerprint shouldNotBe print
            sound(outer.replace("keep", "hold"), inner).getValue("order").fingerprint shouldNotBe print
        }

        "a schema's change changes the fingerprint" {
            val text =
                "def schema item { amount: int }\n" +
                    "rules r(s: set of item) { n := sum(s.amount)  if n > 0 then yes else no }"
            sound(text).getValue("r").fingerprint shouldNotBe
                sound(text.replace("amount: int", "amount: decimal(12,2)")).getValue("r").fingerprint
        }

        // ---- the document check ----

        "a document of rule sets needs no world, and sees the rule sets beside it" {
            val dir = Files.createTempDirectory("rules")
            try {
                Files.writeString(dir.resolve("risk.ttrp"), inner)
                val text =
                    "rules order(owed: decimal(12,2)) { " +
                        "r := risk(owed: owed)  if r = \"high\" then keep else release }"
                val file = dir.resolve("order.ttrp").also { Files.writeString(it, "not even TTR-P") }
                val report =
                    TtrpChecker(
                        TtrpManifest(manifestDir = dir),
                        dir.resolve("models"),
                    ).check(text, file.toString())
                withClue(report.diagnostics.joinToString("\n") { it.render() }) { report.diagnostics.shouldBeEmpty() }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        for (
        (what, a, b) in listOf(
            Triple(
                "a circle: RUL-006 RUL-006",
                "rules one(x: int) { o := two(x: x)  if o = \"yes\" then yes else no }",
                "rules two(x: int) { o := one(x: x)  if o = \"yes\" then yes else no }",
            ),
            Triple(
                "a name given twice: RUL-001 RUL-001",
                "rules same(x: int) { if x > 0 then yes else no }",
                "rules same(x: int) { if x > 1 then yes else no }",
            ),
            Triple(
                "an error of the rule set it uses: RUL-019 RUL-003",
                "rules one(x: int) { o := two(x: x)  if o = \"yes\" then yes else no }",
                "rules two(x: int) { if y > 0 then yes else no }",
            ),
        )
        ) {
            "across two documents, each says its part of $what" {
                val dir = Files.createTempDirectory("rules")
                try {
                    val files = listOf("a.ttrp" to a, "b.ttrp" to b).map { (name, text) -> dir.resolve(name) to text }
                    files.forEach { (file, text) -> Files.writeString(file, text) }
                    val found =
                        files.map { (file, text) ->
                            TtrpChecker(TtrpManifest(manifestDir = dir), dir.resolve("models"))
                                .check(text, file.toString())
                                .diagnostics
                                .joinToString { it.id.id.removePrefix("TTRP-") }
                        }
                    found.joinToString(" ") shouldBe what.substringAfter(": ")
                } finally {
                    dir.toFile().deleteRecursively()
                }
            }
        }

        "a circle of three in two documents is said once in each, and once by a document that uses it" {
            fun link(
                name: String,
                next: String,
            ) = "rules $name(x: int) { o := $next(x: x)  if o = \"yes\" then yes else no }"
            val lib =
                library(link("outside", "one"), link("one", "two") + "\n" + link("two", "three"), link("three", "one"))
            lib.diagnosticsOf("doc0.ttrp").map { it.id } shouldContainExactly listOf(TtrpDiagnosticId.RUL_019)
            lib.diagnosticsOf("doc1.ttrp").single().message shouldBe "`two` uses `three` uses `one` uses `two`"
            lib.diagnosticsOf("doc2.ttrp").single().message shouldBe "`three` uses `one` uses `two` uses `three`"
        }

        "a set of a row schema of the model, and a closed list the model has or has not" {
            val dir = Files.createTempDirectory("rules")
            try {
                val model = Files.createDirectories(dir.resolve("models/shop/desk"))
                Files.writeString(
                    model.resolve("schemas.ttrm"),
                    "package shop.desk\ndef schema remark { columns: [ def column line { type: int } ] }\n",
                )
                Files.writeString(
                    model.resolve("lists.ttrm"),
                    "package shop.desk\nmodel automation\n" +
                        "def closed_list remark_types { items: { hold: { description: \"asks to wait\" } } }\n",
                )

                fun ids(
                    column: String,
                    list: String,
                    import: String = "import shop.desk.*\n",
                ): List<TtrpDiagnosticId> {
                    val text =
                        import + "rules r(remarks: set of remark, kind: closed_list.$list) {\n" +
                            "  n := max(remarks.$column)\n  if n > 1 and kind = \"hold\" then keep else release\n}\n"
                    val file = dir.resolve("order.ttrp")
                    return TtrpChecker(TtrpManifest(manifestDir = dir), dir.resolve("models"))
                        .check(text, file.toString())
                        .diagnostics
                        .map { it.id }
                }
                ids("line", "remark_types").shouldBeEmpty()
                ids("lines", "remark_types") shouldContainExactly listOf(TtrpDiagnosticId.RUL_003)
                ids("line", "remark_kinds") shouldContainExactly listOf(TtrpDiagnosticId.RUL_004)

                // A closed list has its items and `unknown`, so a table over it can be complete without an `else`.
                fun table(vararg cells: String) =
                    TtrpChecker(TtrpManifest(manifestDir = dir), dir.resolve("models"))
                        .check(
                            cells.withIndex().joinToString(
                                "\n",
                                "rules r(kind: closed_list.remark_types) {\n switch kind {\n",
                                "\n }\n}\n",
                            ) { (i, cell) -> "case $cell : r$i" },
                            dir.resolve("list.ttrp").toString(),
                        ).diagnostics
                        .map { it.message }
                table("\"hold\"", "\"unknown\"").shouldBeEmpty()
                table("\"hold\"") shouldContainExactly listOf("no row of `r` takes kind = \"unknown\"")
                table("not(\"holds\")", "\"holds\"") shouldContainExactly
                    listOf("row 2 of `r` can never fire: no value passes its cells")
                ids("line", "remark_types", import = "") shouldContainExactly listOf(TtrpDiagnosticId.RUL_004)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        "a lone document never makes the checker walk below its directory" {
            val dir = Files.createTempDirectory("rules")
            try {
                Files.createDirectories(dir.resolve("deep"))
                Files.writeString(dir.resolve("deep/risk.ttrp"), inner)
                RuleProject.sources(dir).shouldBeEmpty()
                Files.writeString(dir.resolve("modeler.toml"), "")
                RuleProject.sources(dir).size shouldBe 1
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
