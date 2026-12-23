# SPDX-License-Identifier: Apache-2.0
"""Smoke test: the generated Python message classes import at their canonical
`org.tatrman.*` module paths and round-trip through protobuf serialization."""

from __future__ import annotations


def test_plannode_roundtrip() -> None:
    from org.tatrman.plan.v1 import plan_pb2

    node = plan_pb2.PlanNode()
    node.scan.object.name = "customer"
    node.scan.object.namespace = "dbo"
    node.scan.object.schema_code = plan_pb2.SchemaCode.DB

    parsed = plan_pb2.PlanNode.FromString(node.SerializeToString())
    assert parsed == node


def test_pipeline_context_roundtrip() -> None:
    from org.tatrman.plan.v1 import context_pb2

    ctx = context_pb2.PipelineContext(correlation_id="corr-1", user_id="u-1")
    ctx.auth_roles.append("analyst")

    parsed = context_pb2.PipelineContext.FromString(ctx.SerializeToString())
    assert parsed == ctx


def test_dfdsl_pipeline_roundtrip() -> None:
    from org.tatrman.dfdsl.v1 import dfdsl_pb2

    pipeline = dfdsl_pb2.Pipeline()
    pipeline.ops.add().select.columns.add().name = "id"
    pipeline.ops.add().limit.n = 10

    parsed = dfdsl_pb2.Pipeline.FromString(pipeline.SerializeToString())
    assert parsed == pipeline


def test_project_expanded_from_roundtrip() -> None:
    """LQ (L-11) - `ProjectNode.expanded_from`, the boundary stamp of an inlined logical query."""
    from org.tatrman.plan.v1 import plan_pb2

    node = plan_pb2.PlanNode()
    node.project.input.scan.object.name = "sale"
    node.project.expanded_from.schema_code = plan_pb2.SchemaCode.ER
    node.project.expanded_from.namespace = "entity"
    node.project.expanded_from.name = "shopper_revenue"

    parsed = plan_pb2.PlanNode.FromString(node.SerializeToString())
    assert parsed == node
    assert parsed.project.HasField("expanded_from")
    assert not plan_pb2.ProjectNode().HasField("expanded_from")


def test_join_condition_required_roundtrip() -> None:
    """ttr-server#232 - `JoinNode.condition_required`, the mark of a bare JOIN the model could not condition."""
    from org.tatrman.plan.v1 import plan_pb2

    node = plan_pb2.PlanNode()
    node.join.left.scan.object.name = "calendar"
    node.join.right.scan.object.name = "product"
    node.join.join_type = plan_pb2.JoinType.INNER
    node.join.condition_required = True

    parsed = plan_pb2.PlanNode.FromString(node.SerializeToString())
    assert parsed == node
    assert parsed.join.condition_required
    assert not plan_pb2.JoinNode().condition_required


def test_procedure_call_roundtrip() -> None:
    """`PlanNode.procedure_call`, with and without `code_out`: the bytes the Kotlin WireRoundTripSpec pins."""
    from org.tatrman.plan.v1 import plan_pb2

    node = plan_pb2.PlanNode()
    call = node.procedure_call
    call.connection = "erp"
    call.procedure = "sales.release_order"
    order = call.args.add(name="p_order")
    order.value.int_value = 42
    order.value.type = "int"
    note = call.args.add(name="p_note")
    note.value.string_value = "O'Brien; ok"
    note.value.type = "text"
    call.outs.add(name="released_at", type="datetime")
    call.outs.add(name="remark", type="text")

    without_code = (
        "9a01760a03657270121373616c65732e72656c656173655f6f726465721a120a07705f6f72646572"
        "1207102a3a03696e741a1d0a06705f6e6f746512130a0b4f27427269656e3b206f6b3a0474657874"
        "22170a0b72656c65617365645f617412086461746574696d65220e0a0672656d61726b1204746578"
        "74"
    )
    with_code = (
        "9a0183010a03657270121373616c65732e72656c656173655f6f726465721a120a07705f6f726465"
        "721207102a3a03696e741a1d0a06705f6e6f746512130a0b4f27427269656e3b206f6b3a04746578"
        "7422170a0b72656c65617365645f617412086461746574696d65220e0a0672656d61726b12047465"
        "78742a0b726573756c745f636f6465"
    )
    for code_out, wire in (("", without_code), ("result_code", with_code)):
        call.code_out = code_out
        assert node.SerializeToString().hex() == wire
        assert plan_pb2.PlanNode.FromString(bytes.fromhex(wire)) == node
    assert plan_pb2.PlanNode.DESCRIPTOR.fields_by_name["procedure_call"].number == 19


def test_plans_from_before_procedure_call_keep_their_bytes() -> None:
    from org.tatrman.plan.v1 import plan_pb2

    scan = "0a190a110801120364626f1a08637573746f6d6572120412026964"
    row_write = (
        "9201380a360a140801120364626f1a0b73616c65735f6f7264657210011a1c0a08736f5f73746174"
        "6512100a0e0a06706c616365643a0474657874"
    )
    for wire, case in ((scan, "scan"), (row_write, "row_writes")):
        plan = plan_pb2.PlanNode.FromString(bytes.fromhex(wire))
        assert plan.WhichOneof("node") == case
        assert plan.SerializeToString().hex() == wire


def test_cn_frames_roundtrip() -> None:
    """CN-P3 S3.1 - the frozen cn frames import and round-trip (refs, `statement.v1`, `assertion.v1`)."""
    from org.tatrman.assertion.v1 import assertion_pb2
    from org.tatrman.concept.v1 import refs_pb2
    from org.tatrman.statement.v1 import statement_pb2

    s = statement_pb2.Statement(ask=statement_pb2.ASK_VALUE, locale="cs")
    s.measures.add().qname = "cn.revenue"
    s.time.period_code = "2026-01"
    s.as_of.CopyFrom(refs_pb2.Instant(value="2026-10-22", granularity=refs_pb2.DAY))
    assert statement_pb2.Statement.FromString(s.SerializeToString()) == s

    a = assertion_pb2.Assertion()
    a.concept.qname = "cn.Transfer"
    a.identity.new = True
    p = a.participants.add(label="from")
    p.member.resolved_value = "501"
    assert assertion_pb2.Assertion.FromString(a.SerializeToString()) == a


def test_cn_frames_canonical_json_matches_the_kotlin_samples() -> None:
    """The JSON samples ttr-concept prints canonically (Kotlin JsonFormat) parse in Python to the same message."""
    import json
    from pathlib import Path

    from google.protobuf import json_format

    from org.tatrman.assertion.v1 import assertion_pb2
    from org.tatrman.statement.v1 import statement_pb2

    frames = (
        Path(__file__).resolve().parents[3]
        / "kotlin"
        / "ttr-concept"
        / "src"
        / "test"
        / "resources"
        / "frames"
    )
    samples = sorted(frames.glob("*.json"))
    assert samples, frames
    for f in samples:
        message = (
            statement_pb2.Statement()
            if f.name.startswith("statement")
            else assertion_pb2.Assertion()
        )
        json_format.Parse(f.read_text(), message)
        assert json_format.MessageToDict(message) == json.loads(f.read_text()), f.name


def test_assertion_concept_keeps_wire_field_one() -> None:
    from org.tatrman.assertion.v1 import assertion_pb2

    # Old `event` field 1 containing ConceptRef.qname field 1 (cn.Transfer).
    legacy = bytes.fromhex("0a0d0a0b636e2e5472616e73666572")
    parsed = assertion_pb2.Assertion.FromString(legacy)
    assert parsed.concept.qname == "cn.Transfer"
    assert parsed.SerializeToString() == legacy
    assert assertion_pb2.Assertion.DESCRIPTOR.fields_by_name["concept"].number == 1


def test_assertion_event_json_key_is_gone() -> None:
    # review-175 F8 (⚑B): the field-1 rename is BREAKING for JSON — no `event` alias; the strict parser refuses it.
    import pytest
    from google.protobuf import json_format

    from org.tatrman.assertion.v1 import assertion_pb2

    old = '{ "event": { "qname": "cn.Transfer" }, "identity": { "new": true } }'
    with pytest.raises(json_format.ParseError, match="event"):
        json_format.Parse(old, assertion_pb2.Assertion())


def test_translator_enums_import_and_roundtrip() -> None:
    """`translate.v1` (`translator.proto`) ships in the wheel: a consumer generating a `.proto` that imports it (the
    query door's `RunRequest.source_language`) needs its descriptor, and the values must match the jar's."""
    from org.tatrman.translate.v1 import translator_pb2

    assert translator_pb2.DESCRIPTOR.name == "org/tatrman/translate/v1/translator.proto"
    assert translator_pb2.Language.Value("SQL") == 1
    assert translator_pb2.Language.Value("REL_NODE") == 4
    assert translator_pb2.SqlDialect.Value("POSTGRESQL") == 2
    assert translator_pb2.SqlDialect.Value("DUCKDB") == 4


def test_translate_v1_merges_with_a_consumers_modules() -> None:
    """`translate.v1` is shared with ttr-server's generated `translate_pb2`: both levels must be PEP 420 namespace
    packages, or a consumer's module beside `translator_pb2` cannot be imported."""
    import org.tatrman.translate
    import org.tatrman.translate.v1

    for package in (org.tatrman.translate, org.tatrman.translate.v1):
        assert getattr(package, "__file__", None) is None, f"{package.__name__} is a regular package"
