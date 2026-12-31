// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

/** The last attribute of `sales_txn`. */
private const val REGION = "def attribute region { type: string }"

/** A binding may write the package of the entity or the attribute that it binds; a program reads the same. */
class PackagedBindingSpec :
    StringSpec({
        val er = "erp/er.ttrm"
        val binding = "erp/binding.ttrm"
        val text = "\"".repeat(3)

        /** An entity over a query: the column of `buyer` has another name, and `total` is bound by nothing. */
        val sales =
            """

            def query big_sales { description: "The big ones.", sourceText: ${text}sql
            SELECT t.customer AS who, t.amount AS total FROM er.entity.sales_txn t WHERE t.amount > 100
            $text }
            def entity big_sale {
                attributes: [
                    def attribute buyer { type: string },
                    def attribute total { type: decimal }
                ]
            }
            """.trimIndent() + "\n"
        val salesBinding =
            """

            def er2db_entity big_sale { entity: er.entity.big_sale, target: { query: er.query.big_sales } }
            def er2db_attribute big_sale.buyer { attribute: er.entity.big_sale.buyer, target: { column: db.dbo.big_sales.who } }
            """.trimIndent() + "\n"

        /** The shared model with the entity over a query, and every file of it as [change] writes it. */
        fun models(change: (String, String) -> String = { _, it -> it }): Path {
            val dir = Files.createTempDirectory("packaged-bindings")
            val from = ResolutionFixtures.modelsRoot()
            from.toFile().copyRecursively(dir.toFile(), overwrite = true)
            Files.writeString(dir.resolve(er), Files.readString(dir.resolve(er)) + sales)
            Files.writeString(dir.resolve(binding), Files.readString(dir.resolve(binding)) + salesBinding)
            for (file in listOf(er, binding, "erp/db.ttrm")) {
                Files.writeString(dir.resolve(file), change(file, Files.readString(dir.resolve(file))))
            }
            return dir
        }

        /** What a binding names has [pkg] in front; the project's package is [pkg]. */
        fun packaged(pkg: String) =
            models { file, before ->
                val named = before.replace(Regex("^package erp$", RegexOption.MULTILINE), "package $pkg")
                if (file == binding) {
                    named.replace(Regex("(entity|attribute): er\\."), "$1: $pkg.er.")
                } else {
                    named
                }
            }

        fun check(
            models: Path,
            source: String,
        ) = TtrpChecker(ResolutionFixtures.manifest(), models).check(source, "packaged.ttrp")

        fun load(entity: String) =
            "import erp.er.*\ncontainer c(out result) target polars {\n    result = load($entity)\n}\n"

        val programs =
            mapOf(
                "over tables, with a relation" to ResolutionFixtures.program("hero_er.ttrp"),
                "over a table" to load("sales_txn"),
                "over a query" to load("big_sale"),
                "a column of a query by its attribute" to
                    "import erp.er.*\ncontainer c(out result) target polars {\n    b = load(big_sale)\n" +
                    "    result = filter(b, buyer = 'ACME')\n}\n",
            )

        for (pkg in listOf("erp", "erp.sales")) {
            for ((what, source) in programs) {
                "$what, the package `$pkg` in front" {
                    // the import names the package, or the one that it lies in
                    val plain = check(models(), source)
                    plain.errors.map { it.render() }.shouldBeEmpty()
                    plain.loadSources.values.shouldNotBe(emptyList<LoadSource>())
                    val named = check(packaged(pkg), source)
                    named.errors.map { it.render() }.shouldBeEmpty()
                    named.loadSources shouldBe plain.loadSources
                    named.rewrites shouldBe plain.rewrites
                }
            }
        }

        for (front in listOf("db.dbo.table.", "erp.db.dbo.", "erp.db.dbo.table.")) {
            "over tables, a target with `$front` in front" {
                val named =
                    models { file, before ->
                        if (file == binding) {
                            before.replace(Regex("(table|column): db\\.dbo\\.(?!big_sales)"), "$1: $front")
                        } else {
                            before
                        }
                    }
                Files.readString(named.resolve(binding)) shouldContain "table: ${front}SALES_TXN"
                for (source in listOf(ResolutionFixtures.program("hero_er.ttrp"), load("sales_txn"))) {
                    val (plain, written) = check(models(), source) to check(named, source)
                    written.errors.map { it.render() }.shouldBeEmpty()
                    written.loadSources shouldBe plain.loadSources
                    written.rewrites shouldBe plain.rewrites
                }
            }
        }

        "over a query an attribute has the column it is bound to, and one that no binding names that of its own name" {
            for (models in listOf(models(), packaged("erp"), packaged("erp.sales"))) {
                check(models, load("big_sale"))
                    .loadSources.values
                    .single()
                    .columns
                    .map { it.name to it.physical } shouldBe listOf("buyer" to "who", "total" to "total")
            }
        }

        /** What a program that reads the entity is told when the binding has [new] for [old]. */
        fun said(
            old: String,
            new: String,
        ): List<String> {
            val changed =
                models { file, before ->
                    if (file == binding) {
                        withClue(old) { before.split(old).size shouldBe 2 }
                        before.replace(old, new)
                    } else {
                        before
                    }
                }
            return check(changed, load("big_sale")).errors.map { it.message }
        }

        "an attribute bound to an expression has no column: it is absent, and an error where it is named" {
            val total =
                "def er2db_attribute big_sale.total { attribute: er.entity.big_sale.total, " +
                    "target: { expression: \"total * 1.2\" } }\n"
            val amount =
                "def er2db_attribute sales_txn.expected { attribute: er.entity.sales_txn.expected, " +
                    "target: { expression: \"amount * 1.2\" } }\n"
            val with =
                models { file, before ->
                    when (file) {
                        binding -> before + total + amount
                        er -> before.replace(REGION, "$REGION, def attribute expected { type: decimal }")
                        else -> before
                    }
                }
            for ((entity, attribute) in listOf("big_sale" to "total", "sales_txn" to "expected")) {
                val absent = check(with, load(entity))
                absent.errors.map { it.render() }.shouldBeEmpty()
                absent.loadSources.values
                    .single()
                    .columns
                    .map { it.name }
                    .contains(attribute) shouldBe false
                val other = if (entity == "big_sale") "buyer" else "region"

                fun named(vararg steps: String) =
                    check(
                        with,
                        "import erp.er.*\ncontainer c(out result) target polars {\n" +
                            steps.joinToString("") { "    $it\n" } + "}\n",
                    ).errors
                for (steps in listOf(
                    listOf("b = load($entity)", "result = filter(b, $attribute > 10)"),
                    listOf("b = load($entity)", "result = select(b, $attribute)"),
                    listOf("b = load($entity)", "result = b -> calc { twice = $attribute * 2 }"),
                    listOf("b = load($entity)", "result = b -> aggregate { most = sum($attribute) }"),
                    listOf("b = load($entity)", "result = b -> aggregate { n = count($other)", "group by $attribute }"),
                    listOf("b = load($entity)", "d = filter(b, $other = 'x')", "result = select(d, $attribute)"),
                    listOf("load($entity)", "    -> filter($other = 'x') -> select($attribute) -> result"),
                )) {
                    withClue(steps) {
                        val said = named(*steps.toTypedArray())
                        said.map { it.id.id to it.message } shouldBe
                            listOf(
                                "TTRP-RES-005" to
                                    "attribute `$entity.$attribute` is bound to an expression, which is not carried " +
                                    "out yet; bind it to a column, or leave the binding out where the query has a " +
                                    "column of that name",
                            )
                        said.single().location.line shouldBe 2 + steps.size
                    }
                }
                // what a `calc` has given the name is a column like any other
                named(
                    "b = load($entity)",
                    "d = b -> calc { $attribute = 1.5 }",
                    "result = select(d, $attribute)",
                ).map { it.render() }.shouldBeEmpty()
                named("b = load($entity)", "result = select(b, $other)").map { it.render() }.shouldBeEmpty()

                // a text in SQL reads the entity, alone and beside a port whose columns are not known
                fun written(sql: String) =
                    check(
                        with,
                        "import erp.er.*\ncontainer c(in more, out result) target polars \"\"\"sql\n    $sql\n\"\"\"\n",
                    ).errors.map { it.id.id }
                val from = "FROM er.entity.$entity b"
                for ((columns, rest) in listOf(
                    "b.%s" to from,
                    "%s" to from,
                    "b.$other" to "$from WHERE b.%s > 10",
                    "m.id, b.%s" to "FROM more m JOIN er.entity.$entity b ON b.$other = m.id",
                    "m.id" to "FROM more m JOIN er.entity.$entity b ON b.%s = m.id",
                )) {
                    val sql = "SELECT $columns $rest"
                    withClue(sql) {
                        written(sql.replace("%s", attribute)).distinct() shouldBe listOf("TTRP-RES-005")
                        written(sql.replace("%s", other)).shouldBeEmpty()
                    }
                }
            }
        }

        "of two joined attributes with one name the one that is bound to an expression hides nothing" {
            val with =
                models { file, before ->
                    when (file) {
                        binding ->
                            before + "def er2db_attribute sales_txn.total { attribute: er.entity.sales_txn.total, " +
                                "target: { expression: \"amount * 1.2\" } }\n"
                        er -> before.replace(REGION, "$REGION, def attribute total { type: decimal }")
                        else -> before
                    }
                }
            for ((left, right) in listOf("sales_txn" to "big_sale", "big_sale" to "sales_txn")) {
                val (a, b) = if (left == "sales_txn") "region" to "buyer" else "buyer" to "region"

                fun selected(of: String) =
                    check(
                        with,
                        "import erp.er.*\ncontainer c(out result) target polars {\n    a = load($left)\n" +
                            "    b = load($right)\n    j = join(left: a, right: b, on: left.$a = right.$b)\n" +
                            "    result = select($of, total)\n}\n",
                    ).errors.map { it.id.id }
                withClue("$left, $right") {
                    selected("j").shouldBeEmpty()
                    selected(if (left == "sales_txn") "a" else "b") shouldBe listOf("TTRP-RES-005")
                }
            }
        }

        "a binding that means the entity or the attribute and does not lead to it is an error with the name to write" {
            for (name in listOf("bank.er.entity.big_sale,", "er.entity.Big_Sale,")) {
                said("er.entity.big_sale,", name) shouldBe
                    listOf("the binding 'big_sale' does not lead to the entity 'big_sale'; write `er.entity.big_sale`")
            }
            said("er.entity.big_sale.buyer", "er.entity.big_sale.Buyer") shouldBe
                listOf(
                    "the binding 'big_sale.buyer' does not lead to the attribute 'big_sale.buyer'; " +
                        "write `er.entity.big_sale.buyer`",
                )
        }

        /** An entity over a view, beside the one over a query. */
        val seen =
            mapOf(
                "erp/db.ttrm" to
                    "\ndef view sales_seen { columns: [def column who { type: string }], " +
                    "definitionSql: $text\nSELECT CUSTOMER AS who FROM dbo.SALES_TXN\n$text }\n",
                er to "\ndef entity seen_sale { attributes: [def attribute buyer { type: string }] }\n",
                binding to
                    "\ndef er2db_entity seen_sale { entity: er.entity.seen_sale, " +
                    "target: { view: db.dbo.sales_seen } }\n" +
                    "def er2db_attribute seen_sale.buyer { attribute: er.entity.seen_sale.buyer, " +
                    "target: { column: db.dbo.sales_seen.who } }\n",
            )

        for ((what, entity, target) in listOf(
            Triple("a table", "sales_txn", "table: db.dbo.SALES_TXN }"),
            Triple("a column of a table", "sales_txn", "column: db.dbo.SALES_TXN.REGION }"),
            Triple("a view", "seen_sale", "view: db.dbo.sales_seen }"),
            Triple("a column of a view", "seen_sale", "column: db.dbo.sales_seen.who }"),
            Triple("a query", "big_sale", "query: er.query.big_sales }"),
            Triple("a column of a query", "big_sale", "column: db.dbo.big_sales.who }"),
        )) {
            "$what of another package is an error with both packages, and with its own in front it is read" {
                val name = target.substringAfter(": ").removeSuffix(" }")

                fun read(pkg: String): TtrpChecker.Report {
                    val changed =
                        models { file, before ->
                            val whole = before + seen[file].orEmpty()
                            if (file == binding) {
                                withClue(target) { whole.split(target).size shouldBe 2 }
                                whole.replace(target, target.replace(": ", ": $pkg"))
                            } else {
                                whole
                            }
                        }
                    return check(changed, load(entity))
                }
                val plain = read("")
                plain.errors.map { it.render() }.shouldBeEmpty()
                read("erp.").let {
                    it.errors.map { e -> e.render() }.shouldBeEmpty()
                    it.loadSources shouldBe plain.loadSources
                }
                // a package that the model does not have, and one that it has
                for (pkg in listOf("bank.", "acme.worlds.")) {
                    withClue("$pkg$name") {
                        val error = read(pkg).errors.single()
                        error.id.id shouldBe "TTRP-RES-005"
                        for (part in listOf("$pkg$name", "'erp'", "'$entity")) error.message shouldContain part
                    }
                }
            }
        }

        "an entity with two targets or two filters is an error, and one that is bound twice to the same is none" {
            fun again(target: String) =
                said(
                    "def er2db_entity big_sale",
                    "def er2db_entity again { entity: er.entity.big_sale, $target }\ndef er2db_entity big_sale",
                )
            val twice = listOf("the entity 'big_sale' is bound twice, by 'again' and 'big_sale'; keep one binding")
            again("target: { table: db.dbo.SALES_TXN }") shouldBe twice
            again("target: { query: er.query.big_sales }, whereFilter: { sql: \"total > 1000\" }") shouldBe twice
            again("target: { query: er.query.big_sales }").shouldBeEmpty()
        }

        "an attribute with two targets is an error, and one that is bound twice to the same is none" {
            fun again(column: String) =
                said(
                    "def er2db_attribute big_sale.buyer",
                    "def er2db_attribute again { attribute: erp.er.entity.big_sale.buyer, " +
                        "target: { column: db.dbo.big_sales.$column } }\ndef er2db_attribute big_sale.buyer",
                )
            again("total") shouldBe
                listOf(
                    "the attribute 'big_sale.buyer' is bound twice, by 'again' and 'big_sale.buyer'; keep one binding",
                )
            again("who").shouldBeEmpty()
        }
    })
