// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.DbView
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files

/** The digits of a table's or a view's column, as [AttributeTypeBoundsSpec] has those of an attribute. */
class ColumnTypeBoundsSpec :
    StringSpec({
        "a column keeps the bounds that the model says, and the name of its type stays alone" {
            val root = Files.createTempDirectory("column-type-bounds")
            try {
                val columns =
                    """
                    def column id { type: int },
                    def column amount { type: { type: numeric, length: 12, precision: 2 } },
                    def column integral { type: { type: decimal, length: 8, precision: 0 } },
                    def column code { type: { type: text, length: 40 } },
                    def column bare { type: decimal }
                    """.trimIndent()
                Files.writeString(
                    root.resolve("db.ttrm"),
                    "model db schema dbo\ndef table t { columns: [ $columns ] }\n" +
                        "def view v { columns: [ $columns ], definitionSql: \"SELECT * FROM t\" }\n",
                )
                val result = MetadataLoader(FileBasedSource("bounds", 100, LocalFsStorage("bounds", root))).load()
                result.errors shouldBe emptyList()
                val objects = result.model!!.objectByQname().values
                val wanted =
                    listOf(
                        Triple("int", null, null),
                        Triple("numeric", 12, 2),
                        Triple("decimal", 8, 0),
                        Triple("text", 40, null),
                        Triple("decimal", null, null),
                    )
                for (of in listOf(
                    objects.filterIsInstance<DbTable>().single().columns,
                    objects.filterIsInstance<DbView>().single().columns,
                )) {
                    of.map { Triple(it.dataType, it.length, it.precision) } shouldBe wanted
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    })
