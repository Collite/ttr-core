// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttr.metadata.LoadResult
import org.tatrman.ttr.metadata.MetadataLoader
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files
import kotlin.io.path.writeText

/** A binding's target that is written with a package leads to what that package declares, and to nothing else. */
class BindingTargetPackageSpec :
    StringSpec({
        val table = "def table t_sale { columns: [def column o_note { type: text }] }"
        val view =
            "def view v_sale { columns: [def column o_note { type: text }], " +
                "definitionSql: \"\"\"\nSELECT o_note FROM t_sale\n\"\"\" }"

        /** The entity `sale` of the package `shop`, bound to [target] and [column]; the [relations] of each package. */
        fun shop(
            relations: Map<out String?, String>,
            target: String,
            column: String,
        ): LoadResult {
            val root = Files.createTempDirectory("binding-target-package")

            fun text(
                file: String,
                pkg: String?,
                body: String,
            ) = root.resolve("$file.ttrm").writeText(pkg?.let { "package $it\n" }.orEmpty() + body + "\n")
            try {
                // The files are read in the order of their names.
                relations.entries.forEachIndexed { i, (pkg, body) ->
                    text("a$i", pkg, if (body.startsWith("model ")) body else "model db schema dbo\n\n$body")
                }
                text("er", "shop", "model er\n\ndef entity sale { attributes: [def attribute note { type: text }] }")
                text(
                    "binding",
                    "shop",
                    "model binding\n\ndef er2db_entity sale_map { entity: er.entity.sale, target: { $target } }\n" +
                        "def er2db_attribute note_map { attribute: er.entity.sale.note, target: { column: $column } }",
                )
                return MetadataLoader(FileBasedSource("s", 100, LocalFsStorage("s", root))).load()
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        fun QualifiedName.whole() = if (`package`.isEmpty()) dotted() else "${`package`}.${dotted()}"

        /** What the entity and its attribute lead to, by the names that the model has. */
        fun LoadResult.led(): Pair<String, String> {
            val model = model.shouldNotBeNull()
            val names = EntityBindings(model)
            val mappings = model.mappings
            val entity =
                when (val t = mappings.filterIsInstance<Er2DbEntityMapping>().single().target) {
                    is MappingTarget.Table -> t.qname
                    is MappingTarget.View -> t.qname
                    is MappingTarget.SqlQuery -> t.qname
                }
            val attribute = mappings.filterIsInstance<Er2DbAttributeMapping>().single().target
            return names.target(entity).whole() to
                names.target((attribute as AttributeMappingTarget.Column).qname).whole()
        }

        fun LoadResult.sale(): Entity =
            model
                .shouldNotBeNull()
                .schemas.values
                .filterIsInstance<ErSchema>()
                .flatMap { it.entities.values }
                .single()

        fun LoadResult.check() = EntityBindings(model.shouldNotBeNull()).check(sale())

        for ((kind, body, name) in listOf(
            Triple("table", table, "t_sale"),
            Triple("view", view, "v_sale"),
        )) {
            "the package of a $kind is that of the text that declares it, not that of the binding" {
                for (front in listOf("", "$kind.", "stock.", "stock.$kind.")) {
                    val pkg = if (front.startsWith("stock.")) "stock." else ""
                    val written = "${pkg}db.dbo.${front.removePrefix(pkg)}$name"
                    withClue(written) {
                        val loaded = shop(mapOf("stock" to body), "$kind: $written", "$written.o_note")
                        // All files of the case lie in one folder, whatever their package.
                        val errors = loaded.errors.filter { it.category != LoadIssue.Category.PACKAGE_MISMATCH }
                        if (pkg.isNotEmpty()) errors.shouldBeEmpty()
                        loaded.led() shouldBe ("db.dbo.$name" to "db.dbo.$name.o_note")
                        loaded.check()
                    }
                }
            }

            "a $kind with another package in front leads nowhere, and the error names both packages" {
                // that of the binding, one that the model does not have, and one that lies around the right one
                for (pkg in listOf("shop", "bank", "stock.west")) {
                    for (front in listOf("$pkg.db.dbo.", "$pkg.db.dbo.$kind.")) {
                        withClue("$front$name") {
                            val both = shop(mapOf("stock" to body), "$kind: $front$name", "$front$name.o_note")
                            both.led() shouldBe ("$front$name" to "$front$name.o_note")
                            val ofBoth = shouldThrow<IllegalArgumentException> { both.check() }.message
                            for (part in listOf("'sale_map'", "$front$name", "'stock'")) ofBoth shouldContain part

                            val column = shop(mapOf("stock" to body), "$kind: db.dbo.$name", "$front$name.o_note")
                            val ofColumn = shouldThrow<IllegalArgumentException> { column.check() }.message
                            for (part in listOf("'note_map'", "$front$name.o_note", "'stock'")) {
                                ofColumn shouldContain part
                            }
                        }
                    }
                }
            }
        }

        "a query is found by its package too, and not by its last name alone" {
            val query = "model er\n\ndef query big { sourceText: \"\"\"sql\nSELECT 'x' AS o_note\n\"\"\" }"

            fun bound(target: String) = shop(mapOf("stock" to query), "query: $target", "db.dbo.big.o_note")

            fun LoadResult.queries(): List<String> {
                val names = EntityBindings(model.shouldNotBeNull())
                return names.queriesOf(sale()).map { it.qname.dotted() }
            }
            for (front in listOf("", "stock.")) {
                withClue(front) {
                    val loaded = bound("${front}er.query.big")
                    loaded.queries() shouldBe listOf("er.query.big")
                    loaded.check()
                }
            }
            for (pkg in listOf("shop", "bank", "stock.west")) {
                withClue(pkg) {
                    val loaded = bound("$pkg.er.query.big")
                    loaded.queries().shouldBeEmpty()
                    val said = shouldThrow<IllegalArgumentException> { loaded.check() }.message
                    for (part in listOf("'sale_map'", "$pkg.er.query.big", "'stock'")) said shouldContain part
                }
            }
        }

        "a relation whose text names no package is meant with any package in front, as before" {
            for (front in listOf("", "shop.", "stock.")) {
                val loaded =
                    shop(mapOf(null to table), "table: ${front}db.dbo.t_sale", "${front}db.dbo.table.t_sale.o_note")
                withClue(front) {
                    loaded.led() shouldBe ("db.dbo.t_sale" to "db.dbo.t_sale.o_note")
                    loaded.check()
                }
            }
        }

        // The model keeps one table of a name, that of the text that is read last.
        "of two packages with a table of one name the one that the model keeps is meant, and the other is an error" {
            val columns = mapOf("stock" to "o_note", "zoo" to "z_note")
            for ((lost, kept) in listOf("stock" to "zoo", "zoo" to "stock")) {
                withClue("$kept is read last") {
                    val two = listOf(lost, kept).associateWith { table.replace("o_note", columns.getValue(it)) }

                    fun bound(pkg: String) =
                        shop(two, "table: $pkg.db.dbo.t_sale", "$pkg.db.dbo.t_sale.${columns.getValue(pkg)}")
                    bound(kept).led() shouldBe ("db.dbo.t_sale" to "db.dbo.t_sale.${columns.getValue(kept)}")
                    bound(kept).check()
                    bound(lost).led() shouldBe
                        ("$lost.db.dbo.t_sale" to "$lost.db.dbo.t_sale.${columns.getValue(lost)}")
                    // The table is where the binding says. The error has to say why it is not found all the same.
                    val said = shouldThrow<IllegalArgumentException> { bound(lost).check() }.message
                    for (part in listOf("'sale_map'", "$lost.db.dbo.t_sale", "both packages", "'$lost'")) {
                        said shouldContain part
                    }
                    said shouldContain "keeps that of '$kept'"
                }
            }
        }

        "a table without a package is not meant with the package of another table of its name" {
            for ((order, right) in listOf(listOf(null, "stock") to true, listOf("stock", null) to false)) {
                withClue(order) {
                    val target = "table: stock.db.dbo.t_sale"
                    val loaded = shop(order.associateWith { table }, target, "db.dbo.t_sale.o_note")
                    if (right) {
                        loaded.led().first shouldBe "db.dbo.t_sale"
                        loaded.check()
                    } else {
                        loaded.led().first shouldBe "stock.db.dbo.t_sale"
                        val said = shouldThrow<IllegalArgumentException> { loaded.check() }.message
                        for (part in listOf("'sale_map'", "stock.db.dbo.t_sale", "without a package")) {
                            said shouldContain part
                        }
                    }
                }
            }
        }

        "a target that no package declares is not a question of packages" {
            val loaded = shop(mapOf("stock" to table), "table: stock.db.dbo.t_sales", "stock.db.dbo.t_sales.o_note")
            loaded.led() shouldBe ("stock.db.dbo.t_sales" to "stock.db.dbo.t_sales.o_note")
            loaded.check()
        }
    })
