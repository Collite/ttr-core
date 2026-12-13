# Rejects diagnostics (`RJ`)

The documented, stable `TTRP-RJ-*` ids. `RejectDiagnosticsTableSpec` checks this table both ways: every
`TTRP-RJ-1xx` id of `TtrpDiagnosticId` and every `code:` of `src/main/resources/ttrp/validity/*.yaml` appears
here, and every `TTRP-RJ-NNN` here is one of them.

Two families (RJ-P6). **Authoring/rewrite diagnostics** — surfaced during compilation, each with a suggested alternative (`TtrpDiagnosticId`, `ttrp-frontend/.../diagnostics/Diagnostics.kt`):

| Id | When | Suggested alternative |
|---|---|---|
| `TTRP-RJ-101` | `rejects` wired on a node that can never reject (dead wire) | remove the `rejects` wire (the stream is always empty; R-A2-α) |
| `TTRP-RJ-102` | reject cluster moved off its engine (knob=escalate) | the rejects cluster was moved off this engine because it cannot produce rejects (knob=escalate) |
| `TTRP-RJ-103` | a user column uses the reserved `_ttrp_` prefix | the `_ttrp_` column prefix is reserved for synthesized rejects columns — rename this column (RS-5) |
| `TTRP-RJ-104` | a volatile (impure) function in a reject-capable position | a volatile (impure) function cannot appear in a reject-capable position (R-C2-b) |
| `TTRP-RJ-105` | (reserved) an ON expression spans both join inputs — superseded in v1 by RJ-108 (join-ON rejects are fail-closed, not a pair-schema fallback) | this ON expression spans both inputs — its rejects fall back to the pair schema (R-B3-β) |
| `TTRP-RJ-106` | the placed engine cannot produce rejects (knob=produce/error) | this engine cannot produce rejects; set `[ttrp] rejects-in-sql = escalate` (or move the site to a capable engine) |
| `TTRP-RJ-107` | `rejects` wired on a reject-capable cast whose type v1 does not emit faithfully (only `text->int64` + `op.div` are supported) | remove the `rejects` wire, or change the target type — bool/date/decimal/float/timestamp casts are fail-closed in v1 (RJ-P5 review, B1) |
| `TTRP-RJ-108` | a reject-capable expression appears in a join `on:` with a wired `rejects` port | move the `cast`/`op.div` into a `calc` before the join and wire `rejects` there — join-ON rejects are fail-closed in v1 (RJ-P5 review, B2) |

**Row reject-codes** — the per-row `_ttrp_reject_code` a reject producer emits into the erroneous-rows stream, one per catalogue-defined validity site (the `code:` field of each `ttrp/validity/*.yaml`):

| Code | Reject-capable site |
|---|---|
| `TTRP-RJ-001` | `cast text→int64` |
| `TTRP-RJ-002` | `cast text→decimal(18,4)` |
| `TTRP-RJ-003` | `cast text→float64` |
| `TTRP-RJ-004` | `cast text→date` |
| `TTRP-RJ-005` | `cast text→timestamp` |
| `TTRP-RJ-006` | `cast text→bool` |
| `TTRP-RJ-007` | `op.div numeric,numeric→numeric` (zero denominator) |
| `TTRP-RJ-008` | `fn.to_date` (unparseable) |
| `TTRP-RJ-009` | `fn.to_timestamp` (unparseable) |
