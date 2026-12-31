// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
            relations: Map<String?, String>,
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
                for ((pkg, body) in relations) {
                    val whole = if (body.startsWith("model ")) body else "model db schema dbo\n\n$body"
                    text("db_${pkg ?: "none"}", pkg, whole)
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
            val entity =
                when (val t = model.mappings.filterIsInstance<Er2DbEntityMapping>().single().target) {
                    is MappingTarget.Table -> t.qname
                    is MappingTarget.View -> t.qname
                    is MappingTarget.SqlQuery -> t.qname
                }
            val attribute = model.mappings.filterIsInstance<Er2DbAttributeMapping>().single().target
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
                        if (pkg.isNotEmpty()) loaded.errors.shouldBeEmpty()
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
            val two = mapOf("stock" to table, "zoo" to table.replace("o_note", "z_note"))
            val kept = shop(two, "table: zoo.db.dbo.t_sale", "zoo.db.dbo.t_sale.z_note")
            kept.led() shouldBe ("db.dbo.t_sale" to "db.dbo.t_sale.z_note")
            kept.check()
            val other = shop(two, "table: stock.db.dbo.t_sale", "stock.db.dbo.t_sale.o_note")
            other.led() shouldBe ("stock.db.dbo.t_sale" to "stock.db.dbo.t_sale.o_note")
            val said = shouldThrow<IllegalArgumentException> { other.check() }.message
            for (part in listOf("'sale_map'", "stock.db.dbo.t_sale", "'zoo'")) said shouldContain part
        }

        "a target that no package declares is not a question of packages" {
            val loaded = shop(mapOf("stock" to table), "table: stock.db.dbo.t_sales", "stock.db.dbo.t_sales.o_note")
            loaded.led() shouldBe ("stock.db.dbo.t_sales" to "stock.db.dbo.t_sales.o_note")
            loaded.check()
        }
    })
