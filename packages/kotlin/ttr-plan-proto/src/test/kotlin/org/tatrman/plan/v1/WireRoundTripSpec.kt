// SPDX-License-Identifier: Apache-2.0
package org.tatrman.plan.v1

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.tatrman.dfdsl.v1.FromOp
import org.tatrman.dfdsl.v1.LimitOp
import org.tatrman.dfdsl.v1.Operation
import org.tatrman.dfdsl.v1.Pipeline
import java.util.HexFormat

/**
 * Wire round-trip + FQCN-stability guard for the transferred proto formats
 * (contracts §2). This is the safety net for the ownership transfer: the
 * generated classes must serialize/parse losslessly AND keep their exact
 * `org.tatrman.plan.v1.*` FQCNs so kantheon consumers compile unchanged (TR-3).
 */
class WireRoundTripSpec :
    FunSpec({
        test("PlanNode (scan → filter) round-trips through protobuf") {
            val scan =
                PlanNode
                    .newBuilder()
                    .setScan(
                        ScanNode
                            .newBuilder()
                            .setObject(
                                QualifiedName
                                    .newBuilder()
                                    .setSchemaCode(SchemaCode.DB)
                                    .setNamespace("dbo")
                                    .setName("customer"),
                            ).addOutputColumns(ColumnRef.newBuilder().setName("id")),
                    ).build()
            val root =
                PlanNode
                    .newBuilder()
                    .setFilter(
                        FilterNode
                            .newBuilder()
                            .setInput(scan)
                            .setCondition(
                                Expression.newBuilder().setFunction(
                                    FunctionCall
                                        .newBuilder()
                                        .setOperation("gt")
                                        .addOperands(
                                            Expression
                                                .newBuilder()
                                                .setColumnRef(ColumnRef.newBuilder().setName("id")),
                                        ).addOperands(
                                            Expression
                                                .newBuilder()
                                                .setLiteral(Literal.newBuilder().setIntValue(10).setType("int")),
                                        ),
                                ),
                            ),
                    ).build()

            PlanNode.parseFrom(root.toByteArray()) shouldBe root
        }

        test("RowWrites INSERT, guarded UPDATE and DELETE round-trip with stable field numbers") {
            val key = Expression.newBuilder().setParameter(ParameterRef.newBuilder().setName("k")).build()

            fun column(name: String) =
                Expression.newBuilder().setColumnRef(ColumnRef.newBuilder().setName(name)).build()

            fun call(
                op: String,
                vararg args: Expression,
            ) = Expression
                .newBuilder()
                .setFunction(
                    FunctionCall.newBuilder().setOperation(op).addAllOperands(args.toList()),
                ).build()
            val placed = Expression.newBuilder().setLiteral(Literal.newBuilder().setStringValue("placed")).build()
            val target =
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(
                        SchemaCode.ER,
                    ).setNamespace("entity")
                    .setName("order")
                    .build()
            val root =
                PlanNode
                    .newBuilder()
                    .setRowWrites(
                        RowWrites
                            .newBuilder()
                            .addRows(
                                RowWrite
                                    .newBuilder()
                                    .setTarget(target)
                                    .setOp(RowWriteOp.INSERT)
                                    .setIfAbsent(true)
                                    .addValues(ColumnValue.newBuilder().setName("order_number").setValue(key)),
                            ).addRows(
                                RowWrite
                                    .newBuilder()
                                    .setTarget(target)
                                    .setOp(RowWriteOp.UPDATE)
                                    .addValues(ColumnValue.newBuilder().setName("state").setValue(placed))
                                    .setWhere(
                                        call(
                                            "and",
                                            call("eq", column("order_number"), key),
                                            call("in", column("state"), placed),
                                        ),
                                    ).addReadBefore("so_state")
                                    .addPriorKeys("state"),
                            ).addRows(
                                RowWrite
                                    .newBuilder()
                                    .setTarget(target)
                                    .setOp(RowWriteOp.DELETE)
                                    .setWhere(call("eq", column("order_number"), key)),
                            ),
                    ).build()
            PlanNode.parseFrom(root.toByteArray()) shouldBe root
            PlanNode.getDescriptor().findFieldByName("row_writes").number shouldBe 18
            RowWrite.getDescriptor().fields.map { it.number } shouldBe (1..7).toList()
            ColumnValue.getDescriptor().fields.map { it.number } shouldBe listOf(1, 2)
        }

        // The same bytes are pinned in the Python package's test_roundtrip.py.
        test("ProcedureCall round-trips byte for byte, with and without code_out") {
            val call =
                ProcedureCall
                    .newBuilder()
                    .setConnection("erp")
                    .setProcedure("sales.release_order")
                    .addArgs(
                        ProcedureArg
                            .newBuilder()
                            .setName("p_order")
                            .setValue(Literal.newBuilder().setIntValue(42).setType("int")),
                    ).addArgs(
                        ProcedureArg
                            .newBuilder()
                            .setName("p_note")
                            .setValue(Literal.newBuilder().setStringValue("O'Brien; ok").setType("text")),
                    ).addOuts(ProcedureOut.newBuilder().setName("released_at").setType("datetime"))
                    .addOuts(ProcedureOut.newBuilder().setName("remark").setType("text"))
            val withoutCode =
                "9a01760a03657270121373616c65732e72656c656173655f6f726465721a120a07705f6f72646572" +
                    "1207102a3a03696e741a1d0a06705f6e6f746512130a0b4f27427269656e3b206f6b3a0474657874" +
                    "22170a0b72656c65617365645f617412086461746574696d65220e0a0672656d61726b1204746578" +
                    "74"
            val withCode =
                "9a0183010a03657270121373616c65732e72656c656173655f6f726465721a120a07705f6f726465" +
                    "721207102a3a03696e741a1d0a06705f6e6f746512130a0b4f27427269656e3b206f6b3a04746578" +
                    "7422170a0b72656c65617365645f617412086461746574696d65220e0a0672656d61726b12047465" +
                    "78742a0b726573756c745f636f6465"
            for ((codeOut, wire) in listOf("" to withoutCode, "result_code" to withCode)) {
                val root = PlanNode.newBuilder().setProcedureCall(call.setCodeOut(codeOut)).build()
                HexFormat.of().formatHex(root.toByteArray()) shouldBe wire
                PlanNode.parseFrom(root.toByteArray()) shouldBe root
            }
            PlanNode.getDescriptor().findFieldByName("procedure_call").number shouldBe 19
        }

        test("the bytes of a scan and of a row write written before ProcedureCall existed are unchanged") {
            val scan = "0a190a110801120364626f1a08637573746f6d6572120412026964"
            val rowWrite =
                "9201380a360a140801120364626f1a0b73616c65735f6f7264657210011a1c0a08736f5f73746174" +
                    "6512100a0e0a06706c616365643a0474657874"
            for ((wire, case) in listOf(scan to PlanNode.NodeCase.SCAN, rowWrite to PlanNode.NodeCase.ROW_WRITES)) {
                val plan = PlanNode.parseFrom(HexFormat.of().parseHex(wire))
                plan.nodeCase shouldBe case
                HexFormat.of().formatHex(plan.toByteArray()) shouldBe wire
            }
        }

        test("PipelineContext with a parameter round-trips") {
            val ctx =
                PipelineContext
                    .newBuilder()
                    .setCorrelationId("corr-1")
                    .setUserId("u-1")
                    .addParameters(
                        ParameterBinding
                            .newBuilder()
                            .setName("limit")
                            .setType("int")
                            .setValue(Value.newBuilder().setIntValue(100)),
                    ).addAuthRoles("analyst")
                    .build()

            PipelineContext.parseFrom(ctx.toByteArray()) shouldBe ctx
        }

        test("dfdsl Pipeline with two operations round-trips") {
            val pipeline =
                Pipeline
                    .newBuilder()
                    .addOps(Operation.newBuilder().setFrom(FromOp.newBuilder().setQueryRef("q1").setAlias("a")))
                    .addOps(Operation.newBuilder().setLimit(LimitOp.newBuilder().setN(10)))
                    .build()

            Pipeline.parseFrom(pipeline.toByteArray()) shouldBe pipeline
        }

        test("FQCN stability: generated class is exactly org.tatrman.plan.v1.PlanNode") {
            PlanNode::class.qualifiedName shouldBe "org.tatrman.plan.v1.PlanNode"
        }

        test("StoreNode (write plan, MD writeback) round-trips through protobuf") {
            val store =
                PlanNode
                    .newBuilder()
                    .setStore(
                        StoreNode
                            .newBuilder()
                            .setTarget(
                                QualifiedName
                                    .newBuilder()
                                    .setSchemaCode(SchemaCode.DB)
                                    .setNamespace("dbo")
                                    .setName("f_plan"),
                            ).setInput(
                                PlanNode.newBuilder().setValues(
                                    ValuesNode
                                        .newBuilder()
                                        .addOutputColumns(ColumnRef.newBuilder().setName("amount"))
                                        .addRows(
                                            Row.newBuilder().addCells(
                                                Literal.newBuilder().setFloatValue(1.0).setType("float"),
                                            ),
                                        ),
                                ),
                            ).setMode(WriteMode.INVALIDATE)
                            .addAllGrainKeyColumns(listOf("customer_name", "month_num", "measure_code"))
                            .setMeasureColumn("amount")
                            .setMerge(MergeMode.ASSIGN)
                            .setValidColumn("is_current"),
                    ).build()

            PlanNode.parseFrom(store.toByteArray()) shouldBe store
        }

        test("StoreNode spread fields (R21 proportional) round-trip through protobuf") {
            val store =
                PlanNode
                    .newBuilder()
                    .setStore(
                        StoreNode
                            .newBuilder()
                            .setTarget(QualifiedName.newBuilder().setSchemaCode(SchemaCode.DB).setName("f_sales"))
                            .setMode(WriteMode.OVERWRITE)
                            .addAllGrainKeyColumns(listOf("customer_name"))
                            .setMeasureColumn("net")
                            .setSpread(SpreadStrategy.SPREAD_PROPORTIONAL)
                            .addAllSpreadColumns(listOf("sale_date")),
                    ).build()

            PlanNode.parseFrom(store.toByteArray()) shouldBe store
        }

        test("FQCN stability: the write vocabulary keeps its org.tatrman.plan.v1.* FQCNs") {
            StoreNode::class.qualifiedName shouldBe "org.tatrman.plan.v1.StoreNode"
            WriteMode::class.qualifiedName shouldBe "org.tatrman.plan.v1.WriteMode"
            MergeMode::class.qualifiedName shouldBe "org.tatrman.plan.v1.MergeMode"
            SpreadStrategy::class.qualifiedName shouldBe "org.tatrman.plan.v1.SpreadStrategy"
        }
    })
