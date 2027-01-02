// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.params

import com.google.protobuf.Message
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.Expression
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.PhysicalType
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult

/** The plan names the type of a parameter for which the caller declares none. */
class FoundParameterTypesSpec :
    StringSpec({
        fun table(name: String) =
            QualifiedName
                .newBuilder()
                .setSchemaCode(SchemaCode.DB)
                .setNamespace("dbo")
                .setName(name)
                .build()
        val item =
            ModelTable(
                table("item"),
                listOf(
                    ModelColumn("id", SurfaceType.INT, nullable = false),
                    ModelColumn("qty", SurfaceType.INT, nullable = true),
                    ModelColumn("price", SurfaceType.FLOAT, nullable = true),
                    ModelColumn(
                        "amt",
                        SurfaceType.FLOAT,
                        nullable = true,
                        PhysicalType(PhysicalType.Kind.DECIMAL, 12, 2),
                    ),
                    ModelColumn("name", SurfaceType.TEXT, nullable = true),
                    ModelColumn("sold", SurfaceType.DATETIME, nullable = true, PhysicalType(PhysicalType.Kind.DATE)),
                    ModelColumn("ts", SurfaceType.DATETIME, nullable = true),
                    ModelColumn("ok", SurfaceType.BOOL, nullable = true),
                ),
                listOf("id"),
                null,
            )
        val note =
            ModelTable(
                table("note"),
                listOf(
                    ModelColumn("item_id", SurfaceType.INT, nullable = true),
                    ModelColumn("val", SurfaceType.INT, nullable = true),
                ),
                emptyList(),
                null,
            )
        val translator = Translator(InMemoryModelHandle(listOf(item, note)))

        fun planOf(
            sql: String,
            declared: String,
        ): PlanNode {
            val params = listOf("p", "q").filter { "{$it}" in sql }.map { SqlParam(it, declared, null) }
            val parsed = translator.parseToRelNode(sql, Language.SQL, parameters = params)
            return withClue(sql) { parsed.shouldBeInstanceOf<ParseResult.Success>() }.plan
        }

        fun plan(
            condition: String,
            declared: String,
        ): PlanNode = planOf("SELECT id FROM item WHERE $condition", declared)

        fun again(plan: PlanNode): PlanNode =
            translator
                .parseToRelNode(String(plan.toByteArray(), Charsets.ISO_8859_1), Language.REL_NODE)
                .shouldBeInstanceOf<ParseResult.Success>()
                .plan

        val binding = ParameterBinding.newBuilder().setName("p").build()

        fun text(
            plan: PlanNode,
            dialect: SqlDialect,
        ): String =
            translator
                .unparseFromRelNode(plan, Language.SQL, dialect, parameters = listOf(binding))
                .shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
                .substringAfter(" WHERE ")

        /** The type at each place of a parameter, in the order of the text. */
        fun types(message: Message): List<String> {
            val at = sortedMapOf<Int, String>()

            fun visit(m: Message) {
                if (m is Expression && m.hasParameter()) at[m.parameter.positionalIndex] = m.resultType
                m.allFields.values.forEach { value ->
                    (value as? List<*> ?: listOf(value)).filterIsInstance<Message>().forEach(::visit)
                }
            }
            visit(message)
            return at.values.toList()
        }

        val none = "unknown:ANY"
        for ((condition, expected) in listOf(
            "qty = {p}" to listOf("unknown:int"),
            "price <= {p}" to listOf("unknown:float"),
            "amt > {p}" to listOf("unknown:float"),
            "sold >= {p}" to listOf("unknown:datetime"),
            "ts BETWEEN {p} AND {q}" to listOf("unknown:datetime", "unknown:datetime"),
            "name = {p}" to listOf("unknown:text"),
            "ok = {p}" to listOf("unknown:bool"),
            "qty IN ({p}, 5)" to listOf("unknown:int"),
            "id IN (SELECT item_id FROM note WHERE val = {p})" to listOf("unknown:int"),
            // A check has no column, also where the same parameter has one beside it.
            "{p} IS NULL" to listOf(none),
            "{p} IS NULL OR qty = {p}" to listOf(none, "unknown:int"),
            "qty = {p} OR {p} IS NULL" to listOf("unknown:int", none),
            // Two types are none, at every place.
            "qty = {p} OR name = {p}" to listOf(none, none),
            // But an empty whole number fits beside one with decimals.
            "qty = {p} OR price = {p}" to listOf("unknown:int", "unknown:int"),
            "qty = {p} OR id IN (SELECT item_id FROM note WHERE val = {p})" to listOf("unknown:int", "unknown:int"),
            "ts = {p} OR sold = {p}" to listOf("unknown:datetime", "unknown:datetime"),
            "qty = {p} OR name = {q}" to listOf("unknown:int", "unknown:text"),
            // The author's cast says what the value becomes, and takes an empty one of any type.
            "qty = CAST({p} AS INT)" to listOf(none),
        )) {
            for (declared in listOf("", "uuid")) {
                "'$declared' is no type, so the column's is in the plan: $condition" {
                    val plan = plan(condition, declared)
                    types(plan) shouldBe expected
                    types(again(plan)) shouldBe expected
                }
            }
        }

        // A limit and an offset have no column beside them. They take no type, and they take none away.
        for ((column, type) in listOf(
            "qty" to "int",
            "price" to "float",
            "amt" to "float",
            "sold" to "datetime",
            "ts" to "datetime",
            "name" to "text",
        )) {
            for (clause in listOf("LIMIT {p}", "OFFSET {p}", "LIMIT 5 OFFSET {p}", "LIMIT {p} OFFSET {p}")) {
                "the column's type is in the plan where the parameter is the limit too: $column, $clause" {
                    val inner = "SELECT id, $column AS c FROM item"
                    assertSoftly {
                        for (sql in listOf(
                            "SELECT id FROM item WHERE $column = {p} ORDER BY id $clause",
                            "SELECT t.id FROM ($inner ORDER BY id $clause) t WHERE t.c = {p}",
                            "SELECT t.id FROM ($inner WHERE $column = {p} ORDER BY id $clause) t",
                            "SELECT t.id FROM ($inner WHERE $column = {p} ORDER BY id $clause) t ORDER BY t.id $clause",
                            "WITH a AS ($inner ORDER BY id $clause) SELECT a.id FROM a JOIN note n ON a.id = n.val WHERE a.c = {p}",
                            "($inner WHERE $column = {p} ORDER BY id $clause) UNION ALL SELECT id, $column FROM item",
                        )) {
                            for (declared in listOf("", "uuid")) {
                                val plan = planOf(sql, declared)
                                withClue(sql) {
                                    types(plan) shouldBe listOf("unknown:$type")
                                    types(again(plan)) shouldBe listOf("unknown:$type")
                                }
                            }
                        }
                    }
                }
            }
        }

        "a declared type wins over the column's" {
            types(plan("qty = {p}", "text")) shouldBe listOf("text")
            types(plan("name = {p}", "int")) shouldBe listOf("int")
            types(plan("{p} IS NULL OR price = {p}", "int")) shouldBe listOf("int", "int")
        }

        "a text that is only found is compared as it is written, a declared one without regard to case" {
            text(plan("name = {p}", ""), SqlDialect.POSTGRESQL) shouldBe "\"name\" = ?"
            text(plan("name <> {p}", "uuid"), SqlDialect.MSSQL) shouldBe "[name] <> ?"
            text(plan("name = {p}", "text"), SqlDialect.POSTGRESQL) shouldBe "LOWER(\"name\") = LOWER(?)"
        }

        "a found type is not written into the text, in a check neither" {
            val optional = plan("{p} IS NULL OR qty = {p}", "")
            for (one in listOf(optional, again(optional))) {
                text(one, SqlDialect.POSTGRESQL) shouldBe "? IS NULL OR \"qty\" = ?"
                text(one, SqlDialect.MSSQL) shouldBe "? IS NULL OR [qty] = ?"
            }
        }
    })
