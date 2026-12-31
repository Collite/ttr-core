// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.LoadResult
import org.tatrman.ttr.metadata.MetadataLoader
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/** A binding may write its target in quotes, as the source readers do, and leads to the same table and column. */
class QuotedBindingTargetSpec :
    StringSpec({
        fun load(root: Path): LoadResult = MetadataLoader(FileBasedSource("s", 100, LocalFsStorage("s", root))).load()

        fun shop(
            table: String,
            column: String,
        ): LoadResult {
            val root = Files.createTempDirectory("quoted-binding-target")
            try {
                root.resolve("db.ttrm").writeText(
                    """
                    package shop
                    model db schema dbo

                    def table t_sale { columns: [def column o_note { type: text }] }
                    """.trimIndent(),
                )
                root.resolve("er.ttrm").writeText(
                    """
                    package shop
                    model er

                    def entity sale { attributes: [def attribute note { type: text }] }
                    """.trimIndent(),
                )
                root.resolve("binding.ttrm").writeText(
                    """
                    package shop
                    model binding

                    def er2db_entity sale_map { entity: er.entity.sale, target: { table: $table } }
                    def er2db_attribute note_map { attribute: er.entity.sale.note, target: { column: $column } }
                    """.trimIndent(),
                )
                return load(root)
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        /** What each entity leads to, by the name that the model has for it. */
        fun LoadResult.tables(): Map<String, String> {
            val model = model.shouldNotBeNull()
            val names = EntityBindings(model)
            return model.mappings.filterIsInstance<Er2DbEntityMapping>().associate {
                it.entity.dotted() to names.target((it.target as MappingTarget.Table).qname).dotted()
            }
        }

        fun LoadResult.columns(): Map<String, String> {
            val model = model.shouldNotBeNull()
            val names = EntityBindings(model)
            return model.mappings.filterIsInstance<Er2DbAttributeMapping>().associate {
                it.attribute.dotted() to names.target((it.target as AttributeMappingTarget.Column).qname).dotted()
            }
        }

        "a column in quotes is the column" {
            val loaded = shop(table = "shop.db.dbo.t_sale", column = "\"shop.db.dbo.t_sale.o_note\"")
            loaded.errors.shouldBeEmpty()
            loaded.columns() shouldBe mapOf("er.entity.sale.note" to "db.dbo.t_sale.o_note")
        }

        "a table in quotes is the table, with its kind too" {
            for (table in listOf("shop.db.dbo.t_sale", "shop.db.dbo.table.t_sale")) {
                withClue(table) {
                    val loaded = shop(table = "\"$table\"", column = "shop.db.dbo.t_sale.o_note")
                    loaded.errors.shouldBeEmpty()
                    loaded.tables() shouldBe mapOf("er.entity.sale" to "db.dbo.t_sale")
                }
            }
        }

        "every attribute of a model that was read in from PowerDesigner leads to its column" {
            load(Path.of("../../../tests/conformance/readers/pdm/model")).columns() shouldBe
                mapOf(
                    "er.entity.Customer.id" to "db.dbo.customers.id",
                    "er.entity.Customer.email" to "db.dbo.customers.email",
                    "er.entity.Order.order_no" to "db.dbo.orders.order_no",
                    "er.entity.Order.customer_id" to "db.dbo.orders.customer_id",
                    "er.entity.Order.total" to "db.dbo.orders.total",
                )
        }
    })
