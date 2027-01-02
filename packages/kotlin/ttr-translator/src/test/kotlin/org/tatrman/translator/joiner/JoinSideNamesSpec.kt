// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.joiner

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.EntityMapping
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelAttribute
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelEntity
import org.tatrman.translator.framework.ModelForeignKey
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult

/**
 * A `JOIN` without `ON` that a foreign key completes, where the key `id0` of a table has the name that the second `id`
 * of a join gets. The condition is on the key, also above a select in brackets that gives the two columns new names.
 */
class JoinSideNamesSpec :
    FunSpec({
        fun name(
            schema: SchemaCode,
            namespace: String,
            name: String,
        ) = QualifiedName
            .newBuilder()
            .setSchemaCode(schema)
            .setNamespace(namespace)
            .setName(name)
            .build()

        fun db(name: String) = name(SchemaCode.DB, "dbo", name)

        fun er(name: String) = name(SchemaCode.ER, "entity", name)

        val columns =
            mapOf(
                "item" to listOf("id", "grp", "qty"),
                "sale" to listOf("id", "grp", "qty"),
                "odd" to listOf("id", "id0", "grp", "qty"),
            )
        val model =
            InMemoryModelHandle(
                tables =
                    columns.map { (table, names) ->
                        ModelTable(
                            db(table),
                            names.map { ModelColumn(it, SurfaceType.INT, nullable = it != "id") },
                            primaryKey = listOf("id"),
                        )
                    },
                foreignKeys = listOf(ModelForeignKey(from = listOf(db("sale.grp")), to = listOf(db("odd.id0")))),
                entities =
                    columns.map { (table, names) ->
                        ModelEntity(er(table), names.map { ModelAttribute(it, SurfaceType.INT, true, false) })
                    },
                entityMappings = columns.keys.associate { er(it) to EntityMapping.ToTable(db(it), null) },
                attributeRenames =
                    columns.entries.associate { (table, names) ->
                        er(table) to names.associateWith { it }
                    },
            )
        val translator = Translator(model)

        fun parsed(sql: String) =
            withClue(sql) {
                translator
                    .parseToRelNode(sql, Language.SQL, SchemaCode.DB, sourceSchema = SchemaCode.ER)
                    .shouldBeInstanceOf<ParseResult.Success>()
            }

        fun text(sql: String): String {
            val plan = parsed(sql).also { it.warnings.shouldBeEmpty() }.plan
            return translator
                .unparseFromRelNode(plan, Language.SQL, SqlDialect.POSTGRESQL)
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
        }

        val inner = "SELECT a.id, b.id AS j, b.id0 AS k FROM item a JOIN odd b ON b.grp = a.grp"

        test("the key of a table in the join before") {
            listOf("JOIN" to "INNER JOIN", "LEFT JOIN" to "LEFT JOIN").forEach { (written, expected) ->
                val found =
                    text("SELECT a.id, b.id AS j, b.id0 AS k FROM item a JOIN odd b ON b.grp = a.grp $written sale c")
                found shouldContain "\"odd\".\"id\" AS \"j\", \"odd\".\"id0\" AS \"k\""
                found shouldContain "$expected \"sale\" ON \"odd\".\"id0\" = \"sale\".\"grp\""
            }
        }

        test("the key under its new name") {
            val found = text("SELECT c.id, b.j, b.k FROM sale c JOIN ($inner) b")
            found shouldContain "\"odd\".\"id\" AS \"j\", \"odd\".\"id0\" AS \"k\""
            found shouldContain "ON \"sale\".\"grp\" = \"t\".\"k\""
        }

        test("the key under its new name, over a filter and a second select, on the left") {
            val found =
                text("SELECT c.id, b.v FROM (SELECT x.j, x.k AS v FROM ($inner WHERE a.qty > 0) x) b JOIN sale c")
            found shouldContain "\"odd\".\"id0\" AS \"v\""
            found shouldContain ".\"v\" = \"sale\".\"grp\""
        }

        test("the key beside an inner query of its own") {
            val found =
                text(
                    "SELECT c.id, b.v FROM sale c JOIN (SELECT x.id, o.id AS j, o.id0 AS v " +
                        "FROM (SELECT id, grp FROM item WHERE qty > 0) x JOIN odd o ON o.grp = x.grp) b",
                )
            found shouldContain "\"odd\".\"id0\" AS \"v\""
            found shouldContain ".\"grp\" = \"t"
            found shouldContain "\".\"v\""
        }

        test("a select that does not pass the key on leaves the join without a condition, with a warning") {
            val without = "SELECT a.id, b.id AS j FROM item a JOIN odd b ON b.grp = a.grp"
            parsed("SELECT c.id, b.j FROM sale c JOIN ($without) b")
                .warnings
                .map { it::class } shouldBe listOf(JoinerWarning.NoRelation::class)
        }
    })
