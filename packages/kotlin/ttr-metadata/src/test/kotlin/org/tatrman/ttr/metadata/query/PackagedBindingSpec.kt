// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.query

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.ttr.metadata.graph.ModelGraph
import org.tatrman.ttr.metadata.model.ModelDescriptor
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.reconcile.ModelReconciler
import org.tatrman.ttr.metadata.registry.RegistrySnapshot
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.Reference
import org.tatrman.ttr.metadata.source.YamlFileSource
import org.tatrman.ttr.yaml.CanonicalYaml
import java.nio.file.Files
import java.time.Instant

/** A binding may write the package of what it binds in front, `shop.er.entity.order`; the lookup finds it. */
class PackagedBindingSpec :
    StringSpec({
        fun files(
            pkg: String,
            front: String,
        ) = mapOf(
            "db.ttrm" to
                """
                package $pkg
                model db schema dbo

                def table t_order { columns: [def column o_id { type: int }, def column o_note { type: text }] }
                """,
            "er.ttrm" to
                """
                package $pkg
                model er

                def entity order {
                    attributes: [def attribute id { type: int }, def attribute note { type: text }, def attribute kept { type: text }]
                }
                """,
            "binding.ttrm" to
                """
                package $pkg
                model binding

                def er2db_entity order_map { entity: ${front}er.entity.order, target: { table: db.dbo.t_order } }
                def er2db_attribute order_id { attribute: ${front}er.entity.order.id, target: { column: db.dbo.t_order.o_id } }
                def er2db_attribute order_note { attribute: ${front}er.entity.order.note, target: { column: db.dbo.t_order.o_note } }
                """,
        ).mapValues { it.value.trimIndent() + "\n" }

        fun query(
            files: Map<String, String>,
            yaml: Boolean,
        ): MetadataQuery {
            val root = Files.createTempDirectory("packaged-bindings")
            for ((file, text) in files) {
                val to = root.resolve(if (yaml) file.replace(".ttrm", ".yaml") else file)
                Files.writeString(to, if (yaml) CanonicalYaml.write(CanonicalYaml.fromTtr(text, file)) else text)
            }
            val storage = LocalFsStorage(id = "shop", rootPath = root)
            val source = if (yaml) YamlFileSource("shop", 100, storage) else FileBasedSource("shop", 100, storage)
            val model = ModelReconciler(ModelDescriptor(id = "d", name = "d")).reconcile(listOf(source.load())).model
            return MetadataQuery(RegistrySnapshot(model, ModelGraph.build(model), Instant.EPOCH, emptyList()))
        }

        fun er(
            name: String,
            pkg: String = "",
        ) = QualifiedName(SchemaCode.ER, "entity", name, pkg)

        for (pkg in listOf("shop", "shop.model", "shop.sales.model")) {
            for (yaml in listOf(false, true)) {
                "the package $pkg, ${if (yaml) "YAML" else "TTR"}" {
                    val q = query(files(pkg, "$pkg."), yaml)
                    // a relation names its attributes with the package too
                    for (asked in listOf("", pkg)) {
                        withClue("asked with '$asked'") {
                            q.erToDb(er("order", asked)).dbQname?.dotted() shouldBe "db.dbo.t_order"
                            val note = q.erToDb(er("order.note", asked))
                            note.dbQname?.dotted() shouldBe "db.dbo.t_order.o_note"
                            note.missing shouldBe null
                            note.chain.map { it.dbQname.name } shouldBe listOf("t_order", "t_order.o_note")
                        }
                    }
                    q.erToDb(er("order.kept")).dbQname shouldBe null
                    q
                        .erToDb(er("order.kept"))
                        .missing
                        ?.erQname
                        ?.name shouldBe "order.kept"
                }
            }
        }

        "without a package in front the answer is the same, the chain and what is missing too" {
            val plain = query(files("shop", ""), false)
            val named = query(files("shop", "shop."), false)
            for (name in listOf("order", "order.id", "order.note", "order.kept", "nothing")) {
                val (a, b) = plain.erToDb(er(name)) to named.erToDb(er(name))
                b.dbQname shouldBe a.dbQname
                b.missing shouldBe a.missing
                b.chain.map { it.dbQname } shouldBe a.chain.map { it.dbQname }
            }
        }

        "the package of a name, of one part or of several" {
            fun read(path: String) = Reference.toQname(path, "er", "entity")

            for (pkg in listOf("shop", "shop.model", "shop.sales.model", "plant.automation", "plant.cn")) {
                withClue(pkg) {
                    read("$pkg.er.entity.order") shouldBe er("order", pkg)
                    read("$pkg.er.entity.order.note") shouldBe er("order.note", pkg)
                    read("$pkg.db.dbo.t_order.o_id") shouldBe
                        QualifiedName(SchemaCode.DB, "dbo", "t_order.o_id", pkg)
                }
            }
        }

        "a name that has a schema today is read as before" {
            for (
            (path, name) in
            mapOf(
                "order" to er("order"),
                "order.note" to QualifiedName(SchemaCode.ER, "order", "note"),
                "er.entity.order" to er("order"),
                "er.entity.order.note" to er("order.note"),
                // an entity and an attribute whose names are those of a schema
                "er.entity.db.note.x" to er("db.note.x"),
                "er.entity.order.db.dbo.x" to er("order.db.dbo.x"),
                "cnc.cnc.role.master" to QualifiedName(SchemaCode.CNC, "role", "master", "cnc"),
                "shop.db.dbo.t_order.o_id" to QualifiedName(SchemaCode.DB, "dbo", "t_order.o_id", "shop"),
            )
            ) {
                withClue(path) { Reference.toQname(path, "er", "entity") shouldBe name }
            }
        }
    })
