// SPDX-License-Identifier: Apache-2.0
package org.tatrman.concept

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.TranslateResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.ttr.metadata.LoadOptions
import org.tatrman.ttr.metadata.LoadResult
import org.tatrman.ttr.metadata.MetadataLoader
import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LocalFsStorage
import java.nio.file.Files

class ExplicitTableNamespaceSpec :
    FunSpec({
        test("strict load translates an explicitly mapped nondefault table and renamed attributes") {
            val model = model(load("hartland", "db.hartland.business"))
            val result = translate(model, "business_probe").shouldBeInstanceOf<TranslateResult.Success>()
            val scan = scan(result.plan)
            scan.table shouldBe dbTable("hartland")
            val columns = scan.outputColumnsList.associate { it.alias to it.name }
            columns shouldBe mapOf("short_code" to "code", "display_name" to "name")
            result.output shouldContain "FROM \"business\""
            result.output shouldContain "\"code\""
            result.output shouldContain "\"name\""
            result.output shouldNotContain "\"hartland\"."
            result.output shouldNotContain "\"db\"."
        }

        test("explicit bindings distinguish same-named tables and obtain columns from their own namespace") {
            for ((namespace, columnType) in listOf("hartland" to "text", "dbo" to "int")) {
                val model = model(load(namespace, "db.$namespace.business", includeOther = true))
                val handle = ErModelHandle(model)
                handle.namespaces(SchemaCode.DB) shouldBe setOf("dbo", "hartland")
                handle.tables(SchemaCode.DB, "dbo").keys shouldBe setOf(dbTable("dbo"))
                handle.tables(SchemaCode.DB, "hartland").keys shouldBe setOf(dbTable("hartland"))
                val translated = translate(model, "business_probe").shouldBeInstanceOf<TranslateResult.Success>()
                val scan = scan(translated.plan)
                scan.table shouldBe dbTable(namespace)
                scan.outputColumnsList.single { it.name == "name" }.type shouldBe columnType
            }
        }

        test("missing mappings do not translate an entity by accident") {
            val model = model(load("dbo", "db.dbo.business"))
            val result = translate(model, "unmapped_probe").shouldBeInstanceOf<TranslateResult.Failure>()
            result.code shouldBe "entity_unmapped"
        }

        test("missing explicit namespaces cannot fall through to a table with the same name") {
            for ((declared, missing) in listOf("dbo" to "absent", "hartland" to "dbo")) {
                val model = model(load(declared, "db.$missing.business"))
                val result = translate(model, "business_probe").shouldBeInstanceOf<TranslateResult.Failure>()
                result.code shouldBe "entity_unmapped"
            }
        }

        test("implicit same-name mappings keep their default handle and existing foreign-key lookup") {
            for (namespace in listOf("dbo", "hartland")) {
                val model = model(load(namespace, "db.$namespace.business"))
                val result = translate(model, "business", "code", "name").shouldBeInstanceOf<TranslateResult.Success>()
                scan(result.plan).table shouldBe dbTable("dbo")
                val expectedNamespaces = listOf("dbo", namespace).toSet()
                val keys = ErModelHandle(model).foreignKeys()
                keys.map { it.from.single().namespace to it.to.single().namespace }.toSet() shouldBe
                    expectedNamespaces.flatMap { from -> expectedNamespaces.map { to -> from to to } }.toSet()
            }
        }

        test("explicit view and saved-query mappings keep their existing translation paths") {
            val model =
                model(
                    loadFiles(
                        mapOf(
                            "db.ttrm" to
                                """
                                model db
                                def table business { columns: [def column code { type: text }] }
                                def view business_view {
                                    columns: [def column code { type: text }], definitionSql: "SELECT code FROM business"
                                }
                                """.trimIndent(),
                            "er.ttrm" to
                                """
                                model er
                                def entity business { attributes: [def attribute code { type: text }] }
                                def entity view_probe {
                                    binding: { target: { view: db.dbo.business_view } },
                                    attributes: [def attribute code { type: text }]
                                }
                                def query saved_business { sourceText: "SELECT code FROM business" }
                                def entity query_probe {
                                    binding: { target: { query: er.query.saved_business } },
                                    attributes: [def attribute code { type: text }]
                                }
                                """.trimIndent(),
                        ),
                    ),
                )
            val translator = Translator(ErModelHandle(model))
            for ((entity, target) in listOf("view_probe" to "business_view", "query_probe" to "business")) {
                val result =
                    translator
                        .parseToRelNode(
                            "SELECT code FROM er.entity.$entity",
                            Language.SQL,
                            targetSchema = SchemaCode.DB,
                            sourceSchema = SchemaCode.ER,
                        ).shouldBeInstanceOf<ParseResult.Success>()
                scan(result.plan).table shouldBe dbTable("dbo", target)
            }
        }
    })

private fun load(
    namespace: String,
    target: String,
    includeOther: Boolean = false,
): LoadResult {
    val files =
        mutableMapOf(
            "er.ttrm" to
                """
                model er
                def entity business_probe {
                    attributes: [def attribute short_code { type: text }, def attribute display_name { type: text }]
                }
                def entity unmapped_probe {
                    attributes: [def attribute short_code { type: text }, def attribute display_name { type: text }]
                }
                def entity business {
                    attributes: [def attribute code { type: text }, def attribute name { type: text }]
                }
                """.trimIndent(),
            "binding.ttrm" to
                """
                model binding
                def er2db_entity business_mapping { entity: er.entity.business_probe, target: { table: $target } }
                def er2db_attribute short_code_mapping {
                    attribute: er.entity.business_probe.short_code, target: { column: $target.code }
                }
                def er2db_attribute display_name_mapping {
                    attribute: er.entity.business_probe.display_name, target: { column: $target.name }
                }
                """.trimIndent(),
        )
    for (schema in if (includeOther) listOf("dbo", "hartland") else listOf(namespace)) {
        val nameType = if (includeOther && schema == "dbo") "int" else "text"
        files["$schema.ttrm"] =
            """
            model db schema $schema
            def table business {
                columns: [def column code { type: text }, def column name { type: $nameType }]
            }
            def fk business_parent { from: [db.$schema.business.code], to: [db.$schema.business.name] }
            """.trimIndent()
    }
    return loadFiles(files)
}

private fun loadFiles(files: Map<String, String>): LoadResult {
    val root = Files.createTempDirectory("explicit-table")
    try {
        files.forEach { (name, text) -> Files.writeString(root.resolve(name), text) }
        val source = FileBasedSource("test", 100, LocalFsStorage("test", root))
        return MetadataLoader(source).load(LoadOptions(strict = true))
    } finally {
        root.toFile().deleteRecursively()
    }
}

private fun model(loaded: LoadResult): Model {
    val report = checkNotNull(loaded.report)
    withClue(report.issues) {
        report.ok shouldBe true
        report.droppedFiles shouldBe emptyList()
    }
    return checkNotNull(loaded.model)
}

private fun translate(
    model: Model,
    entity: String,
    code: String = "short_code",
    name: String = "display_name",
): TranslateResult =
    Translator(ErModelHandle(model)).translate(
        "SELECT p.$code, p.$name FROM er.entity.$entity p WHERE p.$code = 'KAVA'",
        Language.SQL,
        Language.SQL,
        targetSchema = SchemaCode.DB,
        targetDialect = SqlDialect.POSTGRESQL,
        sourceSchema = SchemaCode.ER,
    )

private fun dbTable(
    namespace: String,
    name: String = "business",
): QualifiedName =
    QualifiedName
        .newBuilder()
        .setSchemaCode(SchemaCode.DB)
        .setNamespace(namespace)
        .setName(name)
        .build()

private fun scan(plan: PlanNode): TableScanNode =
    when (plan.nodeCase) {
        PlanNode.NodeCase.PROJECT -> scan(plan.project.input)
        PlanNode.NodeCase.FILTER -> scan(plan.filter.input)
        PlanNode.NodeCase.TABLE_SCAN -> plan.tableScan
        else -> error("Expected a table scan, got ${plan.nodeCase}")
    }
