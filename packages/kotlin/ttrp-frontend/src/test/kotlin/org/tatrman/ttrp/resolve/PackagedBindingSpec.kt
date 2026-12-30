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
