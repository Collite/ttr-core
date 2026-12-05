// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.source

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.model.Binding
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.LocalizedText
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.model.TableChangeSemantics
import org.tatrman.ttr.semantics.semanticsblock.ResolvedEntitySemantics
import java.nio.file.Files

/**
 * SB S1.1 T3 (SB-C7): `DbTable` and `FileBasedSource` grew a parameter each; the 0.22.18 JVM constructors, and their
 * default-argument bridges, still exist for binaries built against them, and give an unbound table and a source
 * without bindings (the review-388 F5 precedent, [LayoutFileRefCompatibilitySpec]).
 */
class SchemaBindingsCompatibilitySpec :
    StringSpec({
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val tableTypes =
            arrayOf(
                String::class.java,
                QualifiedName::class.java,
                String::class.java,
                LocalizedText::class.java,
                List::class.java,
                String::class.java,
                Binding::class.java,
                List::class.java,
                List::class.java,
                String::class.java,
                String::class.java,
                TableChangeSemantics::class.java,
                ResolvedEntitySemantics::class.java,
            )
        val qname = QualifiedName(SchemaCode.DB, "dbo", "Studium")

        "the 0.22.18 thirteen-argument DbTable JVM constructor builds an unbound table" {
            val table =
                DbTable::class.java
                    .getConstructor(*tableTypes)
                    .newInstance(
                        "id",
                        qname,
                        "",
                        LocalizedText.EMPTY,
                        emptyList<String>(),
                        "db.ttrm",
                        Binding.BoundReal,
                        emptyList<Any>(),
                        emptyList<String>(),
                        null,
                        "canon",
                        null,
                        null,
                    )
            table.managementMode shouldBe "canon"
            table.database shouldBe null
            table.dbSchema shouldBe null
        }

        "the 0.22.18 DbTable default-argument bridge keeps the old defaults" {
            val defaults = (1 shl 13) - 1 - 0b11
            val table =
                DbTable::class.java
                    .getConstructor(*tableTypes, Int::class.javaPrimitiveType, marker)
                    .newInstance("id", qname, *arrayOfNulls<Any>(11), defaults, null)
            table shouldBe DbTable("id", qname)
            table.database shouldBe null
            table.dbSchema shouldBe null
        }

        "the 0.22.18 FileBasedSource JVM constructor and its bridge load without bindings" {
            val root = Files.createTempDirectory("sb-compat")
            Files.writeString(
                root.resolve("db.ttrm"),
                "model db schema dbo\ndef table Studium { columns: [ def column id { type: int, isKey: true } ] }\n",
            )
            val types =
                arrayOf(
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    ModelStorage::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
            val storage = LocalFsStorage("compat", root)
            val explicit =
                FileBasedSource::class.java
                    .getConstructor(*types)
                    .newInstance("compat", 100, storage, null, false, false)
            val bridged =
                FileBasedSource::class.java
                    .getConstructor(*types, Int::class.javaPrimitiveType, marker)
                    .newInstance("compat", 100, storage, null, false, false, 0b111000, null)
            listOf(explicit, bridged).forEach { source ->
                val snapshot = source.load()
                snapshot.tables.values.single().let {
                    it.database shouldBe null
                    it.dbSchema shouldBe null
                }
                snapshot.mdHopIssues shouldBe emptyList()
            }
        }
    })
