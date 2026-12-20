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
import org.tatrman.plan.v1.StoreNode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.plan.v1.WriteMode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.joiner.JoinerPlanWalker
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.TranslateResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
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
            val missing =
                listOf(
                    "dbo" to "db.absent.business",
                    "hartland" to "db.dbo.business",
                    "hartland" to "business",
                )
            for ((declared, target) in missing) {
                val model = model(load(declared, target))
                val result = translate(model, "business_probe").shouldBeInstanceOf<TranslateResult.Failure>()
                result.code shouldBe "entity_unmapped"
            }
            val shortTarget = model(load("dbo", "business"))
            val result = translate(shortTarget, "business_probe").shouldBeInstanceOf<TranslateResult.Success>()
            scan(result.plan).table shouldBe dbTable("dbo")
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

class TableNamespaceReviewSpec :
    FunSpec({
        test("a projected cross-alias self-join requires ON and a conditioned join keeps both handles") {
            val bare =
                """
                SELECT a.parent_id, b.id FROM (SELECT p.parent_id FROM er.entity.parent_probe p) a
                JOIN (SELECT x.id FROM er.entity.business x) b
                """.trimIndent()
            val translator = reviewTranslator()
            val refusal = translateStatement(translator, bare).shouldBeInstanceOf<TranslateResult.Failure>()
            refusal.code shouldBe "join_unconditioned"
            refusal.message shouldContain "appears more than once"

            val conditioned = translateStatement(translator, "$bare ON a.parent_id = b.id")
            val result = conditioned.shouldBeInstanceOf<TranslateResult.Success>()
            scanNames(result.plan) shouldBe listOf(dbTable("hartland"), dbTable("dbo"))
            Regex("FROM \"business\"").findAll(result.output).count() shouldBe 2
            result.output shouldNotContain "\"hartland\"."
        }

        test("genuine foreign keys still join distinct tables across a legacy alias") {
            val result =
                translateStatement(
                    reviewTranslator(),
                    "SELECT s.business_id, b.id FROM er.entity.shop_probe s JOIN er.entity.business b",
                ).shouldBeInstanceOf<TranslateResult.Success>()
            scanNames(result.plan) shouldBe listOf(dbTable("hartland", "shop"), dbTable("dbo"))
            result.output shouldContain " ON "
        }

        test("a postgres statement cannot collapse distinct same-name tables, even in a set operation or subquery") {
            val translator = reviewTranslator(distinctDbo = true)
            val join =
                "SELECT l.parent_id, r.id FROM er.entity.parent_probe l JOIN er.entity.business r ON l.parent_id = r.id"
            val union =
                "SELECT parent_id FROM er.entity.parent_probe UNION ALL SELECT id FROM er.entity.business"
            val subquery =
                "SELECT parent_id FROM er.entity.parent_probe WHERE parent_id IN (SELECT id FROM er.entity.business)"
            for (sql in listOf(join, union, subquery)) {
                val refusal = translateStatement(translator, sql).shouldBeInstanceOf<TranslateResult.Failure>()
                withClue(sql) {
                    refusal.code shouldBe "sql_unparse_failed"
                    refusal.message shouldContain "hartland.business"
                    refusal.message shouldContain "dbo.business"
                    refusal.message shouldContain "unqualified table"
                }
            }

            val plan = translateStatement(translator, join, language = Language.REL_NODE)
            plan.shouldBeInstanceOf<TranslateResult.Success>()
            scanNames(plan.plan) shouldBe listOf(dbTable("hartland"), dbTable("dbo"))
            val mssql = translateStatement(translator, join, dialect = SqlDialect.MSSQL)
            mssql.shouldBeInstanceOf<TranslateResult.Success>()
            mssql.output shouldContain "[hartland].[business]"
            mssql.output shouldContain "[dbo].[business]"
        }

        test("a postgres store compares its target with tables read by its source") {
            for (distinctDbo in listOf(false, true)) {
                val translator = reviewTranslator(distinctDbo)
                val read =
                    translateStatement(
                        translator,
                        "SELECT parent_id FROM er.entity.parent_probe",
                        language = Language.REL_NODE,
                    ).shouldBeInstanceOf<TranslateResult.Success>()
                val store =
                    StoreNode
                        .newBuilder()
                        .setInput(read.plan)
                        .setTarget(dbTable("dbo"))
                        .setMode(WriteMode.REPLACE)
                val plan = PlanNode.newBuilder().setStore(store).build()
                val result = translator.unparseFromRelNode(plan, Language.SQL, SqlDialect.POSTGRESQL)
                if (distinctDbo) {
                    result.shouldBeInstanceOf<UnparseResult.Failure>().message shouldContain "unqualified table"
                } else {
                    result.shouldBeInstanceOf<UnparseResult.Success>().output shouldContain "INSERT INTO business"
                }
            }
        }
    })

private fun reviewTranslator(distinctDbo: Boolean = false): Translator {
    val files =
        mutableMapOf(
            "hartland.ttrm" to
                """
                model db schema hartland
                def table business {
                    columns: [def column id { type: text }, def column parent_id { type: text }]
                }
                def table shop { columns: [def column business_id { type: text }] }
                def fk business_parent { from: [db.hartland.business.parent_id], to: [db.hartland.business.id] }
                def fk shop_business { from: [db.hartland.shop.business_id], to: [db.hartland.business.id] }
                """.trimIndent(),
            "er.ttrm" to
                """
                model er
                def entity business { attributes: [def attribute id { type: text }] }
                def entity parent_probe { attributes: [def attribute parent_id { type: text }] }
                def entity shop_probe { attributes: [def attribute business_id { type: text }] }
                """.trimIndent(),
            "binding.ttrm" to
                """
                model binding
                def er2db_entity parent_mapping { entity: er.entity.parent_probe, target: { table: db.hartland.business } }
                def er2db_entity shop_mapping { entity: er.entity.shop_probe, target: { table: db.hartland.shop } }
                """.trimIndent(),
        )
    if (distinctDbo) {
        files["dbo.ttrm"] = "model db schema dbo\ndef table business { columns: [def column id { type: text }] }"
    }
    return Translator(ErModelHandle(model(loadFiles(files))))
}

private fun translateStatement(
    translator: Translator,
    sql: String,
    dialect: SqlDialect = SqlDialect.POSTGRESQL,
    language: Language = Language.SQL,
): TranslateResult =
    translator.translate(
        sql,
        Language.SQL,
        language,
        targetSchema = SchemaCode.DB,
        targetDialect = dialect,
        sourceSchema = SchemaCode.ER,
        refuseUnconditionedBareJoins = true,
    )

private fun scanNames(plan: PlanNode): List<QualifiedName> =
    buildList {
        JoinerPlanWalker.forEachNode(plan) { node ->
            if (node.hasTableScan()) add(node.tableScan.table)
        }
    }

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
