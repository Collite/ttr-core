// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.tatrman.plan.v1.*
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translator.framework.InMemoryModelHandle
import org.tatrman.translator.framework.TranslatorFramework
import org.tatrman.translator.wire.PlanNodeDecoder

/** `PlanNode.procedure_call`: passes as it came, stands alone, and has no text form. */
class ProcedureCallSpec :
    FunSpec({
        val model = InMemoryModelHandle(tables = emptyList())
        val translator = Translator(model)
        val call =
            PlanNode
                .newBuilder()
                .setProcedureCall(
                    ProcedureCall
                        .newBuilder()
                        .setConnection("erp")
                        .setProcedure("sales.release_order")
                        .addArgs(
                            ProcedureArg
                                .newBuilder()
                                .setName("p_note")
                                .setValue(Literal.newBuilder().setStringValue("žluťoučký; '\"").setType("text")),
                        ).addOuts(ProcedureOut.newBuilder().setName("released_at").setType("datetime"))
                        .setCodeOut("result_code"),
                ).build()
        val values = PlanNode.newBuilder().setValues(ValuesNode.getDefaultInstance()).build()
        val subquery =
            Expression
                .newBuilder()
                .setSubquery(SubqueryExpression.newBuilder().setSubquery(call))
                .build()
        val inFunction =
            Expression
                .newBuilder()
                .setFunction(FunctionCall.newBuilder().setOperation("not").addOperands(subquery))
                .build()

        fun node(build: PlanNode.Builder.() -> Unit) = PlanNode.newBuilder().apply(build).build()
        val nested =
            mapOf(
                "project" to node { projectBuilder.input = call },
                "filter" to node { filterBuilder.input = call },
                "filter condition" to
                    node {
                        filterBuilder.input = values
                        filterBuilder.condition = inFunction
                    },
                "join side" to
                    node {
                        joinBuilder.left = values
                        joinBuilder.right = call
                    },
                "aggregate" to node { aggregateBuilder.input = call },
                "sort" to node { sortBuilder.input = call },
                "limit" to node { limitOffsetBuilder.input = call },
                "subquery" to node { subqueryBuilder.subquery = call },
                "union branch" to node { unionBuilder.addInputs(values).addInputs(call) },
                "store input" to node { storeBuilder.input = call },
                "row write value" to
                    node {
                        rowWritesBuilder
                            .addRowsBuilder()
                            .addValuesBuilder()
                            .setName("state")
                            .value = subquery
                    },
                "two levels down" to node { sortBuilder.input = node { filterBuilder.input = call } },
            )

        fun wire(plan: PlanNode) = plan.toByteArray().toString(Charsets.ISO_8859_1)

        test("the parse half returns the node as it came, whatever the target schema") {
            for (target in listOf(SchemaCode.DB, SchemaCode.ER, SchemaCode.SCHEMA_CODE_UNSPECIFIED)) {
                val parsed = translator.parseToRelNode(wire(call), Language.REL_NODE, target)
                parsed shouldBe ParseResult.Success(plan = call)
            }
        }

        test("REL_NODE to REL_NODE gives the same bytes") {
            translator
                .translate(wire(call), Language.REL_NODE, Language.REL_NODE)
                .shouldBeInstanceOf<TranslateResult.Success>()
                .output shouldBe wire(call)
        }

        test("a nested procedure call is refused by the parse half, wherever it stands") {
            for ((place, plan) in nested) {
                for (target in listOf(SchemaCode.DB, SchemaCode.ER)) {
                    withClue("$place, $target") {
                        translator
                            .parseToRelNode(wire(plan), Language.REL_NODE, target)
                            .shouldBeInstanceOf<ParseResult.Failure>()
                            .code shouldBe "procedure_call_nested"
                    }
                }
            }
        }

        test("a nested procedure call is refused by the unparse half, wherever it stands and into every language") {
            val languages =
                listOf(Language.SQL, Language.TRANSFORMATION_DSL, Language.DATAFRAME_DSL, Language.REL_NODE)
            for ((place, plan) in nested) {
                for (language in languages) {
                    withClue("$place, $language") {
                        translator
                            .unparseFromRelNode(plan, language, SqlDialect.POSTGRESQL)
                            .shouldBeInstanceOf<UnparseResult.Failure>()
                            .code shouldBe "procedure_call_nested"
                    }
                }
            }
        }

        test("a query reference of a TransDSL source cannot bring one in") {
            translator
                .parseToRelNode("{}", Language.TRANSFORMATION_DSL, queryRefs = mapOf("orders" to call))
                .shouldBeInstanceOf<ParseResult.Failure>()
                .code shouldBe "procedure_call_nested"
        }

        test("it has no text form: every dialect of SQL and both DSLs refuse it") {
            val dialects = SqlDialect.entries.filter { it != SqlDialect.UNRECOGNIZED }
            for (dialect in dialects) {
                withClue(dialect) {
                    val refusal =
                        translator
                            .translate(
                                wire(call),
                                Language.REL_NODE,
                                Language.SQL,
                                targetDialect = dialect,
                            ).shouldBeInstanceOf<TranslateResult.Failure>()
                    refusal.code shouldBe "procedure_call_no_text"
                    refusal.message shouldContain "sales.release_order"
                }
            }
            for (language in listOf(Language.TRANSFORMATION_DSL, Language.DATAFRAME_DSL)) {
                translator
                    .unparseFromRelNode(call, language, SqlDialect.POSTGRESQL)
                    .shouldBeInstanceOf<UnparseResult.Failure>()
                    .code shouldBe "procedure_call_no_text"
            }
        }

        test("the decoder, called directly, names the reason") {
            shouldThrow<UnsupportedOperationException> {
                PlanNodeDecoder.decode(call, TranslatorFramework(model))
            }.message shouldContain "procedure call has no RelNode form"
        }
    })
