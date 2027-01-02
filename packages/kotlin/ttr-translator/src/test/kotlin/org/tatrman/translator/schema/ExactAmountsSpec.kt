// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.schema

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.ParameterBinding
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.Value
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.EntityMapping
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.ModelAttribute
import org.tatrman.translator.framework.ModelColumn
import org.tatrman.translator.framework.ModelEntity
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.ModelSavedQuery
import org.tatrman.translator.framework.ModelTable
import org.tatrman.translator.framework.PhysicalType
import org.tatrman.translator.framework.SavedQueryBody
import org.tatrman.translator.framework.SurfaceType
import org.tatrman.translator.orchestrator.ParseResult
import org.tatrman.translator.orchestrator.Translator
import org.tatrman.translator.orchestrator.UnparseResult
import org.tatrman.translator.params.SqlParam

/**
 * An amount that the database keeps as a decimal stays one in a question over an entity.
 *
 * The attribute says only [SurfaceType.FLOAT], so `COALESCE(amount, 0)` became a sum of floats: 0.1 + 0.2 is
 * 0.30000000000000004. With [ModelAttribute.physicalType] the text is the one of the same question over the table. Each
 * plan is read back from its bytes first, as a service reads it.
 */
class ExactAmountsSpec :
    StringSpec({
        fun name(
            code: SchemaCode,
            namespace: String,
            name: String,
        ): QualifiedName =
            QualifiedName
                .newBuilder()
                .setSchemaCode(code)
                .setNamespace(namespace)
                .setName(name)
                .build()

        val table = name(SchemaCode.DB, "dbo", "sale")
        val entity = name(SchemaCode.ER, "entity", "sale")

        /**
         * The same columns as a table and as an entity. [amount] is the type of `amount` and `paid`, [fine] the one of
         * `fine`; a null hands over nothing. `rate` is a float in the database as well.
         */
        fun model(
            amount: PhysicalType?,
            fine: PhysicalType? = amount,
            attribute: PhysicalType? = amount,
            fineAttribute: PhysicalType? = fine,
            renamed: Boolean = false,
            queries: Map<String, PlanNode> = emptyMap(),
        ): ModelHandle {
            fun of(name: String) = if (renamed) "the_$name" else name
            return InMemoryModelHandle(
                tables =
                    listOf(
                        ModelTable(
                            table,
                            listOf(
                                ModelColumn("id", SurfaceType.INT, nullable = false),
                                ModelColumn("quantity", SurfaceType.INT),
                                ModelColumn("amount", SurfaceType.FLOAT, physicalType = amount),
                                ModelColumn("paid", SurfaceType.FLOAT, physicalType = amount),
                                ModelColumn("fine", SurfaceType.FLOAT, physicalType = fine),
                                ModelColumn("rate", SurfaceType.FLOAT),
                                ModelColumn("label", SurfaceType.TEXT),
                            ),
                            primaryKey = listOf("id"),
                        ),
                    ),
                entities =
                    listOf(
                        ModelEntity(
                            entity,
                            listOf(
                                ModelAttribute(of("id"), SurfaceType.INT, nullable = false, isKey = true),
                                ModelAttribute(of("quantity"), SurfaceType.INT),
                                ModelAttribute(of("amount"), SurfaceType.FLOAT, physicalType = attribute),
                                ModelAttribute(of("paid"), SurfaceType.FLOAT, physicalType = attribute),
                                ModelAttribute(of("fine"), SurfaceType.FLOAT, physicalType = fineAttribute),
                                ModelAttribute(of("rate"), SurfaceType.FLOAT),
                                ModelAttribute(of("label"), SurfaceType.TEXT),
                            ),
                        ),
                    ) +
                        queries.keys.map {
                            ModelEntity(
                                name(SchemaCode.ER, "entity", it),
                                listOf(
                                    ModelAttribute("quantity", SurfaceType.INT),
                                    ModelAttribute("amount", SurfaceType.FLOAT, physicalType = attribute),
                                ),
                            )
                        },
                entityMappings =
                    queries.keys.associate {
                        name(SchemaCode.ER, "entity", it) to EntityMapping.ToQuery(name(SchemaCode.OBJ, "query", it))
                    } + (entity to EntityMapping.ToTable(table)),
                savedQueries = queries.keys.map { ModelSavedQuery(name(SchemaCode.OBJ, "query", it)) },
                savedQueryBodies =
                    queries.entries.associate { (query, body) ->
                        name(SchemaCode.OBJ, "query", query) to SavedQueryBody(body, emptyList(), emptyList())
                    },
                attributeRenames =
                    if (renamed) {
                        mapOf(
                            entity to
                                listOf("id", "quantity", "amount", "paid", "fine", "rate", "label")
                                    .associateBy { of(it) },
                        )
                    } else {
                        emptyMap()
                    },
            )
        }

        fun decimal(
            digits: Int? = null,
            scale: Int? = null,
        ) = PhysicalType(PhysicalType.Kind.DECIMAL, digits, scale)

        fun binding(p: SqlParam): ParameterBinding =
            ParameterBinding
                .newBuilder()
                .setName(p.name)
                .setType(p.type)
                .setValue(Value.newBuilder().setStringValue(p.value.toString()))
                .build()

        /** The text of [question], where `@` is the table or the entity. */
        fun ModelHandle.text(
            question: String,
            over: QualifiedName,
            dialect: SqlDialect,
            parameters: List<SqlParam> = emptyList(),
            expand: Boolean = false,
        ): String {
            val translator = Translator(this)
            val parsed =
                translator.parseToRelNode(
                    question.replace("@", if (over == entity) "er.entity.sale" else "db.dbo.sale"),
                    Language.SQL,
                    targetSchema = SchemaCode.DB,
                    sourceSchema = over.schemaCode,
                    parameters = parameters,
                    expandLogicalBodies = expand,
                )
            val plan = withClue(question) { parsed.shouldBeInstanceOf<ParseResult.Success>().plan }
            return translator
                .unparseFromRelNode(
                    PlanNode.parseFrom(plan.toByteArray()),
                    Language.SQL,
                    dialect,
                    parameters = parameters.map(::binding),
                ).shouldBeInstanceOf<UnparseResult.Success>()
                .output
                .replace(Regex("\\s+"), " ")
        }

        /** Entities over queries: `total` over the table, `logical` over the entity, `twice` over the query of `total`. */
        fun stacked(amount: PhysicalType?): ModelHandle =
            listOf(
                Triple("total", SchemaCode.DB, "SELECT quantity, SUM(COALESCE(amount, 0)) AS amount FROM db.dbo.sale"),
                Triple(
                    "logical",
                    SchemaCode.ER,
                    "SELECT quantity, SUM(COALESCE(amount, 0)) AS amount FROM er.entity.sale",
                ),
                Triple(
                    "twice",
                    SchemaCode.DB,
                    "SELECT quantity, MAX(COALESCE(amount, 0)) AS amount FROM obj.query.total",
                ),
            ).fold(emptyMap<String, PlanNode>()) { queries, (query, lane, sql) ->
                val body =
                    Translator(model(amount, queries = queries))
                        .parseToRelNode(
                            "$sql GROUP BY quantity",
                            Language.SQL,
                            targetSchema = lane,
                            sourceSchema = lane,
                        )
                queries + (query to body.shouldBeInstanceOf<ParseResult.Success>().plan)
            }.let { model(amount, queries = it) }

        val dialects = listOf(SqlDialect.POSTGRESQL, SqlDialect.MSSQL, SqlDialect.DUCKDB)
        val questions =
            listOf(
                "SELECT SUM(COALESCE(amount, 0)) AS r FROM @ s",
                "SELECT COALESCE(SUM(amount), 0) AS r FROM @ s",
                "SELECT id, CASE WHEN quantity > 1 THEN amount ELSE quantity END AS r FROM @ s",
                "SELECT quantity, SUM(CASE WHEN rate > 1 THEN amount ELSE 0 END) AS r FROM @ s GROUP BY quantity",
                // Windows.
                "SELECT id, COALESCE(SUM(amount) OVER (PARTITION BY quantity), 0) AS r FROM @ s",
                "SELECT id, CASE WHEN quantity > 1 THEN SUM(amount) OVER () ELSE amount END AS r FROM @ s",
                "SELECT id, SUM(amount) OVER () AS r FROM @ s UNION ALL SELECT id, amount FROM @ t",
                // Averages.
                "SELECT AVG(amount) AS r FROM @ s",
                "SELECT COALESCE(AVG(amount), 0) AS r FROM @ s",
                "SELECT id, AVG(amount) OVER (PARTITION BY quantity) AS r FROM @ s",
                // More decimals beside the column, and a product with more digits than a decimal without digits has.
                "SELECT id, COALESCE(amount, 0.123456789012) AS r FROM @ s",
                "SELECT id, COALESCE(amount, fine) AS r FROM @ s",
                "SELECT id, COALESCE(quantity * amount, 0) AS r FROM @ s",
                "SELECT SUM(COALESCE(fine, 0)) AS r FROM @ s",
                "SELECT id, COALESCE(amount, 0) / 3 AS r FROM @ s",
                // Comparisons, groups and lists.
                "SELECT id FROM @ s WHERE COALESCE(amount, 0) = paid",
                "SELECT COALESCE(amount, 0) AS r, COUNT(*) AS n FROM @ s GROUP BY COALESCE(amount, 0)",
                "SELECT quantity FROM @ s GROUP BY quantity HAVING SUM(COALESCE(amount, 0)) = SUM(amount)",
                "SELECT id FROM @ s WHERE COALESCE(amount, 0) IN (SELECT paid FROM @ t)",
            )

        listOf(
            "without digits" to model(decimal(), decimal()),
            "(38, 10)" to model(decimal(38, 10), decimal(38, 10)),
            "its own digits" to model(decimal(24, 4), decimal(30, 18)),
        ).forEach { (digits, typed) ->
            "a question over the entity has the text of the table, the decimal $digits" {
                assertSoftly {
                    for (question in questions) {
                        for (dialect in dialects) {
                            withClue("$dialect: $question") {
                                typed.text(question, entity, dialect) shouldBe typed.text(question, table, dialect)
                            }
                        }
                    }
                }
            }

            "no cast is written from the type, the decimal $digits" {
                assertSoftly {
                    for (question in questions) {
                        for (dialect in dialects) {
                            val text = typed.text(question, entity, dialect)
                            withClue("$dialect: $question\n$text") { text shouldNotContain "CAST(" }
                        }
                    }
                }
            }
        }

        "an attribute with another name than its column" {
            val typed = model(decimal(38, 10), renamed = true)
            assertSoftly {
                for (dialect in dialects) {
                    for (question in listOf(
                        "SELECT SUM(COALESCE(the_amount, 0)) AS r FROM @ s",
                        "SELECT the_id, CASE WHEN the_quantity > 1 THEN the_amount ELSE the_quantity END AS r FROM @ s",
                    )) {
                        val text = typed.text(question, entity, dialect)
                        withClue("$dialect: $text") { text shouldNotContain "CAST(" }
                    }
                }
            }
        }

        val own = model(decimal(24, 4), decimal(30, 18))
        val untyped = model(null)

        fun union(vararg columns: String) = columns.joinToString(" UNION ALL ") { "SELECT id, $it AS r FROM @ s" }

        "an empty column beside an amount in a union is a decimal" {
            val smallest = "CAST(NULL AS DECIMAL(1, 0))"
            val none = "WHERE 1 = 0"
            val halves =
                listOf(
                    union("NULL", "amount") to 1,
                    union("amount", "NULL") to 1,
                    union("NULL", "amount").replace("UNION ALL", "UNION") to 1,
                    "SELECT id, NULL AS r FROM @ s UNION ALL SELECT id, SUM(fine) FROM @ t GROUP BY id" to 1,
                    "SELECT id, NULL AS r, NULL AS q FROM @ s UNION ALL SELECT id, amount, fine FROM @ t" to 2,
                    union("NULL", "amount", "fine") to 1,
                    union("NULL", "NULL", "fine") to 2,
                    union("NULL", "12.5", "fine") to 1,
                    union("NULL", "quantity", "fine") to 1,
                    union("fine", "NULL", "quantity") to 1,
                    // A half without rows: with the digits of the model it would cut the other half.
                    "SELECT id, amount AS r FROM @ s $none UNION ALL SELECT id, fine FROM @ t" to 1,
                    "SELECT id, fine AS r FROM @ s UNION ALL SELECT id, amount FROM @ t $none" to 1,
                    "SELECT id, SUM(amount) AS r FROM @ s $none GROUP BY id UNION ALL SELECT id, fine FROM @ t" to 1,
                )
            assertSoftly {
                for ((question, times) in halves) {
                    for (dialect in dialects) {
                        for (over in listOf(entity, table)) {
                            val text = own.text(question, over, dialect)
                            withClue("$dialect: $question\n$text") {
                                text.split(smallest).size - 1 shouldBe times
                                // The types of a row that never comes are not in the answer.
                                text.replace(Regex("\\(VALUES .*?\\)\\) AS"), "") shouldNotContain "CAST(NULL AS DOUBLE"
                            }
                        }
                    }
                }
            }
        }

        "an empty column beside anything else stays as it was" {
            for (question in listOf(
                union("NULL", "NULL"),
                union("NULL", "label"),
                union("NULL", "quantity"),
                union("NULL", "rate"),
                union("NULL", "12.5"),
                "SELECT id, CAST(NULL AS DECIMAL(10, 2)) AS r FROM @ s",
            )) {
                for (dialect in dialects) {
                    withClue("$dialect: $question") {
                        own.text(question, entity, dialect) shouldBe untyped.text(question, entity, dialect)
                    }
                }
            }
        }

        "an entity over a saved query, a logical query and a query that reads another one" {
            for (query in listOf("total", "logical", "twice")) {
                for (expand in listOf(false, true)) {
                    for (dialect in dialects) {
                        val question = "SELECT SUM(COALESCE(amount, 0)) AS r FROM er.entity.$query"
                        val typed = stacked(decimal(38, 10)).text(question, entity, dialect, expand = expand)
                        val before = stacked(null).text(question, entity, dialect, expand = expand)
                        withClue("$dialect, $query, expand $expand:\n$typed\n$before") {
                            typed shouldNotContain "CAST("
                            before shouldContain "CAST("
                        }
                    }
                }
            }
        }

        "a parameter beside an amount" {
            fun texts(
                question: String,
                type: String,
            ) = listOf(2.5, 100.10)
                .map { own.text(question, entity, SqlDialect.POSTGRESQL, listOf(SqlParam("p", type, it))) }
                .toSet()
                .single()
            val filled = """CASE WHEN "amount" IS NOT NULL THEN"""
            // A comparison: no cast around the column, whatever the type of the parameter.
            for (type in listOf("float", "decimal", "")) {
                texts("SELECT id FROM @ s WHERE amount = {p}", type) shouldBe
                    """SELECT "id" FROM "sale" WHERE "amount" = ?"""
                texts("SELECT quantity FROM @ s GROUP BY quantity HAVING SUM(COALESCE(amount, 0)) = {p}", type) shouldBe
                    """SELECT "quantity" FROM "sale" GROUP BY "quantity" HAVING SUM($filled "amount" ELSE 0 END) = ?"""
            }
            // Two values that make one column: a float beside a decimal is a float, a decimal stays one.
            val either = "SELECT COALESCE(amount, {p}) AS r FROM @ s"
            texts(either, "float") shouldBe
                """SELECT $filled CAST("amount" AS DOUBLE PRECISION) ELSE ? END AS "r" FROM "sale""""
            texts(either, "decimal") shouldBe
                """SELECT $filled "amount" ELSE ? END AS "r" FROM "sale""""
            texts(either, "") shouldBe
                """SELECT $filled "amount" ELSE CAST(CAST(? AS VARCHAR) AS NUMERIC) END AS "r" FROM "sale""""
        }

        "a number written as a text is a decimal beside an amount" {
            own.text("SELECT id FROM @ s WHERE amount = '0.1'", entity, SqlDialect.DUCKDB) shouldBe
                """SELECT "id" FROM "sale" WHERE "amount" = 0.1000000000000000000"""
        }

        "attribute and column disagree: the attribute decides" {
            val question = "SELECT SUM(COALESCE(amount, 0)) AS r FROM @ s"
            val floatOverDecimal = model(decimal(24, 4), attribute = null, fineAttribute = null)
            val decimalOverFloat = model(null, attribute = decimal(24, 4), fineAttribute = null)
            floatOverDecimal.text(question, entity, SqlDialect.POSTGRESQL) shouldContain
                """THEN CAST("amount" AS DOUBLE PRECISION) ELSE 0.0 END"""
            decimalOverFloat.text(question, entity, SqlDialect.POSTGRESQL) shouldBe
                """SELECT SUM(CASE WHEN "amount" IS NOT NULL THEN "amount" ELSE 0 END) AS "r" FROM "sale""""
        }

        "who hands over nothing gets the text of today" {
            // Written by the version before [ModelAttribute.physicalType], a line for each question.
            val today = ExactAmountsSpec::class.java.getResource("/schema/exact-amounts-today.txt")!!.readText()
            val asked = questions + union("NULL", "amount")
            assertSoftly {
                today.trim().lines() shouldBe asked.map { untyped.text(it, entity, SqlDialect.POSTGRESQL) }
            }
        }
    })
