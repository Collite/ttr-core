// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.metadata.world

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import org.tatrman.ttr.metadata.LoadResult
import org.tatrman.ttr.metadata.MetadataLoader
import org.tatrman.ttr.metadata.export.DefinitionGraph
import org.tatrman.ttr.metadata.export.DefinitionSet
import org.tatrman.ttr.metadata.export.Edge
import org.tatrman.ttr.metadata.model.AttributeMappingTarget
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Er2DbAttributeMapping
import org.tatrman.ttr.metadata.model.Er2DbEntityMapping
import org.tatrman.ttr.metadata.model.ErSchema
import org.tatrman.ttr.metadata.model.MappingTarget
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import org.tatrman.ttr.metadata.source.ModelSource
import org.tatrman.ttr.metadata.source.YamlFileSource
import org.tatrman.ttr.yaml.CanonicalYaml
import java.nio.file.Files
import java.nio.file.Path

private val PACKAGE = Regex("^package:? \"?([a-z.]+)", RegexOption.MULTILINE)

/**
 * A binding may write its target in quotes, as the source readers and the dialect profiles do. It is the same name as
 * without them; a text that is no name is an error where it stands.
 */
class QuotedBindingTargetSpec :
    StringSpec({
        fun load(
            root: Path,
            yaml: Boolean = false,
        ): LoadResult {
            val storage = LocalFsStorage("s", root)
            val source: ModelSource =
                if (yaml) YamlFileSource("s", 100, storage) else FileBasedSource("s", 100, storage)
            return MetadataLoader(source).load()
        }

        fun form(yaml: Boolean) = if (yaml) "YAML" else "TTR"

        /**
         * The shop's files by their names, in TTR or as YAML. [target] is the whole target of the entity, or that of
         * its attribute for a `column:`; the binding has a `def` of its own or stands [inside] the entity.
         */
        fun shop(
            target: String,
            inside: Boolean = false,
            yaml: Boolean = false,
        ): Map<String, String> {
            val column = target.startsWith("column:")
            val ofEntity = if (column) "table: db.dbo.t_sale" else target
            val ofAttribute = if (column) target else "column: db.dbo.t_sale.o_note"

            fun within(of: String) = if (inside) "binding: { target: { $of } }," else ""
            val files =
                mutableMapOf(
                    "db.ttrm" to
                        """
                        package shop.model
                        model db schema dbo

                        def table t_sale { columns: [def column o_note { type: text }] }
                        def view v_sale { columns: [def column o_note { type: text }] }
                        """,
                    "er.ttrm" to
                        """
                        package shop.model
                        model er

                        def entity sale {
                            ${within(ofEntity)}
                            attributes: [def attribute note { ${within(ofAttribute)} type: text }]
                        }
                        def query sale_q { language: SQL, sourceText: "select 'x' as o_note" }
                        """,
                )
            if (!inside) {
                files["binding.ttrm"] =
                    """
                    package shop.model
                    model binding

                    def er2db_entity sale_map {
                        entity: er.entity.sale,
                        target: { $ofEntity }
                    }
                    def er2db_attribute note_map {
                        attribute: er.entity.sale.note,
                        target: { $ofAttribute }
                    }
                    """
            }
            return files.entries.associate { (name, text) ->
                val ttr = text.trimIndent() + "\n"
                if (yaml) {
                    name.replace(".ttrm", ".yaml") to CanonicalYaml.write(CanonicalYaml.fromTtr(ttr, name))
                } else {
                    name to ttr
                }
            }
        }

        fun load(files: Map<String, String>): LoadResult {
            val root = Files.createTempDirectory("quoted-binding-target")
            try {
                files.forEach { (name, text) ->
                    // in the folder of its package, or the load refuses it
                    val declared = PACKAGE.find(text).shouldNotBeNull().groupValues[1]
                    val file = root.resolve(declared.replace('.', '/')).resolve(name)
                    Files.createDirectories(file.parent)
                    Files.writeString(file, text)
                }
                return load(root, yaml = files.keys.any { it.endsWith(".yaml") })
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        fun LoadResult.sale(): Entity =
            model
                .shouldNotBeNull()
                .schemas.values
                .filterIsInstance<ErSchema>()
                .flatMap { it.entities.values }
                .single()

        /** The target as the model holds it, of the entity or, for a `column`, of its attribute. */
        fun LoadResult.held(word: String): Any {
            val bindings = EntityBindings(model.shouldNotBeNull())
            val sale = sale()
            return if (word == "column") {
                bindings.of(sale.attributes.single()).single().target
            } else {
                bindings.of(sale).single().target
            }
        }

        /** What the target leads to, by the name that the model has for it. */
        fun LoadResult.leads(word: String): String {
            val bindings = EntityBindings(model.shouldNotBeNull())
            return when (val target = held(word)) {
                is AttributeMappingTarget.Column -> bindings.target(target.qname).dotted()
                is MappingTarget.Table -> bindings.target(target.qname).dotted()
                is MappingTarget.View -> bindings.target(target.qname).dotted()
                is MappingTarget.SqlQuery -> bindings.queriesOf(sale()).joinToString { it.qname.dotted() }
                else -> "$target"
            }
        }

        /** The word of the target, what it leads to, and the ways to write that: with the kind, the package, both. */
        val ways =
            listOf(
                Triple(
                    "table",
                    "db.dbo.t_sale",
                    listOf(
                        "db.dbo.t_sale",
                        "db.dbo.table.t_sale",
                        "shop.model.db.dbo.t_sale",
                        "shop.model.db.dbo.table.t_sale",
                    ),
                ),
                Triple(
                    "view",
                    "db.dbo.v_sale",
                    listOf(
                        "db.dbo.v_sale",
                        "db.dbo.view.v_sale",
                        "shop.model.db.dbo.v_sale",
                        "shop.model.db.dbo.view.v_sale",
                    ),
                ),
                Triple(
                    "query",
                    "er.query.sale_q",
                    listOf("sale_q", "query.sale_q", "er.query.sale_q", "shop.model.er.query.sale_q"),
                ),
                Triple(
                    "column",
                    "db.dbo.t_sale.o_note",
                    listOf(
                        "db.dbo.t_sale.o_note",
                        "db.dbo.table.t_sale.o_note",
                        "shop.model.db.dbo.t_sale.o_note",
                        "shop.model.db.dbo.table.t_sale.o_note",
                    ),
                ),
            )
        for ((word, name, written) in ways) {
            for (inside in listOf(false, true)) {
                for (yaml in listOf(false, true)) {
                    val place = if (inside) "inside the entity" else "in a def of its own"
                    "a $word in quotes is the $word, $place, ${form(yaml)}" {
                        for (way in written) {
                            withClue(way) {
                                val plain = load(shop("$word: $way", inside, yaml))
                                plain.errors.shouldBeEmpty()
                                plain.leads(word) shouldBe name
                                val quoted = load(shop("$word: \"$way\"", inside, yaml))
                                quoted.errors.shouldBeEmpty()
                                quoted.leads(word) shouldBe name
                                quoted.held(word) shouldBe plain.held(word)
                            }
                        }
                    }
                }
            }
        }

        "the name of a column alone is that of the entity's table, in quotes too" {
            for (yaml in listOf(false, true)) {
                withClue(form(yaml)) {
                    load(shop("column: o_note", inside = true, yaml = yaml)).leads("column") shouldBe
                        "db.dbo.t_sale.o_note"
                    load(shop("column: \"o_note\"", inside = true, yaml = yaml)).leads("column") shouldBe
                        "db.dbo.t_sale.o_note"
                }
            }
        }

        "a list of columns inside the entity takes a name in quotes after the word `column`" {
            fun listed(target: String): LoadResult =
                load(
                    mapOf(
                        "db.ttrm" to
                            "package shop.model\nmodel db schema dbo\n" +
                            "def table t_sale { columns: [def column o_note { type: text }] }\n",
                        "er.ttrm" to
                            "package shop.model\nmodel er\ndef entity sale {\n" +
                            "    binding: {\n        target: { table: db.dbo.t_sale },\n" +
                            "        columns: { note: { target: $target } }\n    },\n" +
                            "    attributes: [def attribute note { type: text }]\n}\n",
                    ),
                )
            val whole = "db.dbo.t_sale.o_note"
            val quoted = listOf("{ column: \"o_note\" }", "{ column: \"$whole\" }")
            for (target in listOf("o_note", whole, "{ column: o_note }") + quoted) {
                withClue(target) {
                    val loaded = listed(target)
                    loaded.errors.shouldBeEmpty()
                    loaded.leads("column") shouldBe whole
                }
            }
            listed("{ column: \"o note\" }").errors.single().let {
                it.line shouldBe 6
                it.message shouldContain "o note"
            }
        }

        "a table of a package that begins with a schema's name is found, in quotes or not" {
            for (quote in listOf("", "\"")) {
                withClue(quote) {
                    val files =
                        shop("table: ${quote}db.retail.db.dbo.t_sale$quote").mapValues { (_, text) ->
                            text.replace("package shop.model", "package db.retail")
                        }
                    val loaded = load(files)
                    loaded.errors.shouldBeEmpty()
                    loaded.leads("table") shouldBe "db.dbo.t_sale"
                }
            }
        }

        "the export has the same edges for a name in quotes" {
            fun edges(quote: String): List<Edge> =
                listOf("table: ${quote}db.dbo.t_sale$quote", "column: ${quote}db.dbo.t_sale.o_note$quote").flatMap {
                    val loaded = load(shop(it))
                    val definitions = DefinitionSet.from(loaded.files, loaded.model, "0.23", "test")
                    DefinitionGraph.build(definitions).edges.filter { edge -> edge.kind == "er2db" }
                }
            edges("").map { it.to }.toSet() shouldBe setOf("db.dbo.t_sale", "db.dbo.t_sale.o_note")
            edges("\"") shouldBe edges("")
        }

        "a name that leads nowhere is held as it is written, and the load says nothing of it, in quotes or not" {
            for ((word, name) in listOf(
                "table" to "db.dbo.nowhere",
                "table" to "db.dbo.t_sale.more",
                "view" to "db.dbo.nowhere",
                "query" to "nowhere",
                "column" to "db.dbo.t_sale.nowhere",
                // a part too many
                "column" to "db.dbo.t_sale.o_note.more",
            )) {
                for (yaml in listOf(false, true)) {
                    withClue("$word: $name, ${form(yaml)}") {
                        val plain = load(shop("$word: $name", yaml = yaml))
                        val quoted = load(shop("$word: \"$name\"", yaml = yaml))
                        plain.errors.shouldBeEmpty()
                        quoted.errors.shouldBeEmpty()
                        quoted.held(word) shouldBe plain.held(word)
                    }
                }
            }
        }

        // An empty part, a blank, a sign or a digit in front: nobody can write such a name without the quotes either.
        val noNames =
            listOf("db..t_sale", "db.dbo.t_sale.", ".t_sale", "db.dbo.t sale", "db.dbo.t-sale", "db.dbo.2nd")

        "what is no name is an error of the file without quotes" {
            for (text in noNames) {
                withClue(text) { load(shop("table: $text")).errors.shouldNotBeEmpty() }
            }
        }

        for (yaml in listOf(false, true)) {
            "a text that is no name is one error, at its line and with the text, ${form(yaml)}" {
                val words = listOf("table", "view", "query", "column")
                for ((word, inside) in words.flatMap { listOf(it to false, it to true) }) {
                    for (text in noNames + "") {
                        val target = "$word: \"$text\""
                        withClue("$target, inside: $inside") {
                            val files = shop(target, inside, yaml)
                            val (name, content) = files.entries.single { target in it.value }
                            val loaded = load(files)
                            loaded.errors.single().let {
                                it.file.shouldNotBeNull() shouldEndWith name
                                it.line shouldBe content.lines().indexOfFirst { line -> target in line } + 1
                                it.message shouldContain text
                            }
                            // It is there and leads nowhere: without one the column of the attribute's own name counts.
                            "${loaded.held(word)}" shouldContain "<$text>"
                        }
                    }
                }
            }
        }

        "a value that is no text and no name is an error at its line" {
            for (value in listOf("5", "true", "[db.dbo.t_sale]")) {
                withClue(value) {
                    val files = shop("table: $value")
                    val loaded = load(files)
                    loaded.errors.single().line shouldBe
                        files.getValue("binding.ttrm").lines().indexOfFirst { "table: $value" in it } + 1
                    "${loaded.held("table")}" shouldContain (if ("[" in value) "<no name>" else "<$value>")
                }
            }
        }

        fun LoadResult.tables(): Map<String, String> {
            val bindings = EntityBindings(model.shouldNotBeNull())
            return model
                .shouldNotBeNull()
                .mappings
                .filterIsInstance<Er2DbEntityMapping>()
                .associate {
                    it.entity.dotted() to bindings.target((it.target as MappingTarget.Table).qname).dotted()
                }
        }

        fun LoadResult.columns(): Map<String, String> {
            val bindings = EntityBindings(model.shouldNotBeNull())
            return model
                .shouldNotBeNull()
                .mappings
                .filterIsInstance<Er2DbAttributeMapping>()
                .associate {
                    it.attribute.dotted() to
                        bindings.target((it.target as AttributeMappingTarget.Column).qname).dotted()
                }
        }

        "every entity and attribute of a model that was read in from PowerDesigner leads to its table and column" {
            val loaded = load(Path.of("../../../tests/conformance/readers/pdm/model"))
            loaded.tables() shouldBe
                mapOf("er.entity.Customer" to "db.dbo.customers", "er.entity.Order" to "db.dbo.orders")
            loaded.columns() shouldBe
                mapOf(
                    "er.entity.Customer.id" to "db.dbo.customers.id",
                    "er.entity.Customer.email" to "db.dbo.customers.email",
                    "er.entity.Order.order_no" to "db.dbo.orders.order_no",
                    "er.entity.Order.customer_id" to "db.dbo.orders.customer_id",
                    "er.entity.Order.total" to "db.dbo.orders.total",
                )
        }

        "what a dialect's profile wrote in YAML keeps its names" {
            val expected = Path.of("../ttr-profile/src/test/resources/demo-cs/expected")
            load(expected.resolve("08-values"), yaml = true).columns()["er.entity.Objednavka.cislo"] shouldBe
                "db.dbo.OBJEDNAVKY.CISLO"
            load(expected.resolve("07-fanout"), yaml = true).tables().values.toSet() shouldBe
                setOf("db.dbo.ODBERATELE", "db.dbo.DODAVKY", "db.dbo.SKLADY")
        }
    })
