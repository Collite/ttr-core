// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.source.BuiltinStockSource
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.ModelSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * SB-ttr-core-P1 · S1.1 T1 (SB-C1, C2, C7, C8): `[schemas.<handle>]` of a source's `modeler.toml`, read by the library
 * and given to the source it belongs to; each db table takes the binding of its own namespace.
 */
class SchemaBindingsSpec :
    StringSpec({
        fun checkout(
            manifest: String?,
            vararg files: Pair<String, String>,
        ): Path {
            val root = Files.createTempDirectory("schema-bindings")
            manifest?.let { Files.writeString(root.resolve("modeler.toml"), it.trimIndent() + "\n") }
            val model = Files.createDirectories(root.resolve("model"))
            files.forEach { (name, text) -> Files.writeString(model.resolve(name), text.trimIndent() + "\n") }
            return root
        }

        fun source(
            id: String,
            root: Path,
            priority: Int = 100,
            bindings: Map<String, SchemaBinding>? = null,
        ): ModelSource {
            val storage = LocalFsStorage(id, root.resolve("model"))
            return if (bindings == null) {
                FileBasedSource(id, priority, storage)
            } else {
                FileBasedSource(id, priority, storage, schemaBindings = bindings)
            }
        }

        fun load(vararg sources: ModelSource): LoadResult =
            MetadataLoader(listOf(BuiltinStockSource(), *sources)).load(LoadOptions(strict = true))

        fun LoadResult.tables(): Map<String, DbTable> =
            requireNotNull(model)
                .objectByQname()
                .values
                .filterIsInstance<DbTable>()
                .associateBy { it.qname.dotted() }

        val university =
            """
            [project]
            name = "university"

            [schemas.dbo]
            database  = "Univerzita"
            db-schema = "Virtualni_Univerzita"
            dialect   = "tsql"
            """
        val studium =
            "db.ttrm" to
                """
                model db schema dbo
                def table Studium { columns: [ def column id { type: int, isKey: true } ] }
                """
        // Directive-less: its table lands in `db.dbo` by kind (Source.kt `schemaNamespaceForKind`).
        val predmet = "predmet.ttrm" to "def table Predmet { columns: [ def column id { type: int, isKey: true } ] }"

        "(1) a source bound [schemas.dbo] db-schema = Virtualni_Univerzita gives its db.dbo tables that address" {
            val root = checkout(university, studium, predmet)
            val (bindings, issues) = SchemaBindings.read(root.resolve("modeler.toml"))
            issues.shouldBeEmpty()
            bindings.keys shouldBe setOf("dbo")

            val result = load(source("uni", root, bindings = bindings))
            result.errors.shouldBeEmpty()
            val tables = result.tables()
            tables.keys shouldBe setOf("db.dbo.Studium", "db.dbo.Predmet")
            tables.values.forEach { table ->
                table.dbSchema shouldBe "Virtualni_Univerzita"
                table.database shouldBe "Univerzita"
            }
        }

        "(2) two sources bind one handle to two db-schemas, and each table keeps its own source's" {
            val hartland =
                checkout(
                    """
                    [schemas.dbo]
                    database  = "hartland"
                    db-schema = "public"
                    dialect   = "postgres"
                    """,
                    "db.ttrm" to
                        """
                        model db schema dbo
                        def table store_sales { columns: [ def column id { type: int, isKey: true } ] }
                        """,
                )
            val uni = checkout(university, studium)
            val result =
                load(
                    source("hartland", hartland, 100, SchemaBindings.read(hartland.resolve("modeler.toml")).first),
                    source("uni", uni, 200, SchemaBindings.read(uni.resolve("modeler.toml")).first),
                )
            result.errors.shouldBeEmpty()
            val tables = result.tables()
            tables.getValue("db.dbo.store_sales").let {
                it.dbSchema shouldBe "public"
                it.database shouldBe "hartland"
            }
            tables.getValue("db.dbo.Studium").let {
                it.dbSchema shouldBe "Virtualni_Univerzita"
                it.database shouldBe "Univerzita"
            }
        }

        "(3) no bindings, or a manifest without [schemas.<handle>], leave every table unbound and the load identical" {
            val legacy =
                """
                [project]
                name = "legacy"

                [schemas]
                declared = ["db", "er"]
                namespaces = { db = "dbo" }

                [packages]
                layout = "off"
                """
            val root = checkout(legacy, studium, predmet)
            val (bindings, issues) = SchemaBindings.read(root.resolve("modeler.toml"))
            bindings.shouldBeEmpty()
            issues.shouldBeEmpty()
            // A missing manifest is no binding either, not an error.
            SchemaBindings.read(root.resolve("absent/modeler.toml")) shouldBe
                (emptyMap<String, SchemaBinding>() to emptyList())

            val before = load(source("uni", root))
            val after = load(source("uni", root, bindings = bindings))
            after.tables() shouldBe before.tables()
            after.issues shouldBe before.issues
            after.report shouldBe before.report
            after.tables().values.forEach { table ->
                table.dbSchema shouldBe null
                table.database shouldBe null
            }
        }

        "(4a) dialect = \"mssql\" is read as tsql with one warning on its line" {
            val root =
                checkout(
                    """
                    [schemas.dbo]
                    database  = "Univerzita"
                    db-schema = "Virtualni_Univerzita"
                    dialect   = "mssql"
                    """,
                )
            val manifest = root.resolve("modeler.toml")
            val (bindings, issues) = SchemaBindings.read(manifest)
            bindings.getValue("dbo") shouldBe SchemaBinding("dbo", "Univerzita", "Virtualni_Univerzita", "tsql")
            issues.single().let {
                it.file shouldBe manifest.toString()
                it.line shouldBe 4
                it.code shouldBe "manifest-schema-dialect"
                it.severity shouldBe LoadIssue.Severity.WARNING
                it.message shouldContain "mssql"
            }
        }

        "(4b) a malformed [schemas] is a manifest-invalid error, as PackagesManifest reports one" {
            val broken = checkout("[schemas.dbo]\ndb-schema = \n").resolve("modeler.toml")
            val (none, parse) = SchemaBindings.read(broken)
            none.shouldBeEmpty()
            parse shouldBe PackagesManifest.read(broken).second
            parse.single().let {
                it.code shouldBe "manifest-invalid"
                it.severity shouldBe LoadIssue.Severity.ERROR
                it.line shouldBe 2
            }

            // Well-formed TOML, wrong shape: the binding is dropped (its handle stays unbound) and the key is the error.
            val typed =
                checkout("[schemas.dbo]\ndatabase = \"WH\"\ndb-schema = 3\n\n[schemas.sales]\ndb-schema = \"sales\"\n")
                    .resolve("modeler.toml")
            val (bindings, issues) = SchemaBindings.read(typed)
            bindings.keys shouldBe setOf("sales")
            issues.single().let {
                it.file shouldBe typed.toString()
                it.line shouldBe 3
                it.code shouldBe "manifest-invalid"
                it.severity shouldBe LoadIssue.Severity.ERROR
                it.message shouldContain "[schemas.dbo]"
            }
        }

        "(5) a namespace with no binding while another has one stays unbound, one notice per source" {
            val files =
                arrayOf(
                    studium,
                    "stg.ttrm" to
                        """
                        model db schema stg
                        def table Import_A { columns: [ def column id { type: int, isKey: true } ] }
                        def table Import_B { columns: [ def column id { type: int, isKey: true } ] }
                        """,
                )
            val first = checkout(university, *files)
            val second =
                checkout(
                    university,
                    "other.ttrm" to
                        """
                        model db schema stg
                        def table Import_C { columns: [ def column id { type: int, isKey: true } ] }
                        """,
                )
            val bindings = SchemaBindings.read(first.resolve("modeler.toml")).first

            val one = load(source("uni", first, bindings = bindings))
            one.errors.shouldBeEmpty()
            one.tables().let { tables ->
                tables.getValue("db.dbo.Studium").dbSchema shouldBe "Virtualni_Univerzita"
                listOf("db.stg.Import_A", "db.stg.Import_B").forEach {
                    tables.getValue(it).dbSchema shouldBe null
                    tables.getValue(it).database shouldBe null
                }
            }
            val notices = one.issues.filter { it.severity == LoadIssue.Severity.INFO }
            notices shouldHaveSize 1
            notices.single().message shouldContain "'stg'"
            requireNotNull(one.report).issues.filter { it.severity == LoadIssue.Severity.INFO } shouldHaveSize 1

            val two = load(source("uni", first, 100, bindings), source("uni2", second, 200, bindings))
            two.issues.filter { it.severity == LoadIssue.Severity.INFO } shouldHaveSize 2
        }

        // review-563 F2: a blank value is absent, and a binding that gives no db-schema leaves its tables unbound,
        // with the notice, as no binding does.
        listOf(
            "(6a) db-schema and dialect empty" to "[schemas.dbo]\ndb-schema = \"\"\ndialect = \"\"\n",
            "(6b) database and db-schema blank" to "[schemas.dbo]\ndatabase = \"  \"\ndb-schema = \"  \"\n",
            "(6c) a misspelt key, db_schema" to "[schemas.dbo]\ndb_schema = \"Sales\"\n",
        ).forEach { (name, manifest) ->
            "$name: the binding reads as absent, the table stays unbound, one notice" {
                val root = checkout(manifest, studium)
                val (bindings, issues) = SchemaBindings.read(root.resolve("modeler.toml"))
                issues.shouldBeEmpty()
                bindings shouldBe mapOf("dbo" to SchemaBinding("dbo", null, null, "tsql"))

                val result = load(source("uni", root, bindings = bindings))
                result.errors.shouldBeEmpty()
                result.tables().getValue("db.dbo.Studium").let {
                    it.dbSchema shouldBe null
                    it.database shouldBe null
                }
                val notices = result.issues.filter { it.severity == LoadIssue.Severity.INFO }
                notices shouldHaveSize 1
                notices.single().message shouldContain "'dbo'"
            }
        }
    })
