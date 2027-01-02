// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.diagnostics

import org.tatrman.ttr.semantics.RemovedConstructs.Cut
import org.tatrman.ttrp.ast.SourceLocation

/**
 * The single TTR-P diagnostic catalogue (contracts §8): stable ids
 * `TTRP-<AREA>-<NNN>`, each rejected form carrying a suggested alternative. This
 * enum later feeds `ttrp/authoringContext`'s diagnostics table — keep messages
 * self-contained. Stages 1.2/1.3 append their own ids (EQ/FN/AGG/TYP/EXP, WLD/RES/
 * SCH/CFG/MOV, …); the area list is extensible by design.
 */
enum class TtrpDiagnosticId(
    val id: String,
    val suggestedAlternative: String?,
) {
    EQ_001("TTRP-EQ-001", "use `=` — it is the one equality operator; `==` is only a TTR-pandas synonym (S9)"),
    CTL_001(
        "TTRP-CTL-001",
        "`finishes with` (FF) is reserved and not available in v1; use `after` (FS) or `with` (SS) (F-b)",
    ),

    // ---- Stage 2.1 graph-construction ids (CTL-002..006; CTL-001 above is contracts-pinned) ----
    CTL_002(
        "TTRP-CTL-002",
        "the graph must be acyclic (B-T2); break the cycle among the named nodes",
    ),
    CTL_003(
        "TTRP-CTL-003",
        "a data in-port takes exactly one edge (B-T2, no implicit union); use `union(a, b)` to merge",
    ),
    CTL_004(
        "TTRP-CTL-004",
        "cross-container `err` (signal) is not supported in v1 (F-d-i); consume `err` inside the island or rely on " +
            "fail-fast; `rejects` (data) may cross",
    ),
    CTL_005(
        "TTRP-CTL-005",
        "`display` is a sink-only leaf (Q11); read from the node feeding it instead",
    ),
    CTL_006(
        "TTRP-CTL-006",
        "this is a reserved port name (in, out, err, rejects, true, false, else) — rename the declared port (S10)",
    ),
    CTL_007("TTRP-CTL-007", "give each container a name of its own"),
    CTL_008(
        "TTRP-CTL-008",
        "give the output a value in its container, `<output> = …` or in TTR-B `Send that to output <output>.`, or " +
            "take it out of the container's head; the last step is the value of a container's only output, unless it " +
            "fills the rejected rows",
    ),
    CTL_009(
        "TTRP-CTL-009",
        "give the step a name and read it by that name, write its rows to an output, `<output> = …`, or take the " +
            "step away; only the last step needs no name, where there is one output and nothing else gives it a value",
    ),

    // ---- RJ-P1 rejects producer diagnostics (contracts §9). Row codes TTRP-RJ-0xx are
    // string literals sourced from the validity YAMLs (not enum ids); these are the
    // AUTHORING diagnostics. 101/102/105 fire as WARNING, 103/104/106/107/108 as ERROR
    // (severity is set at the call site). 107/108 are the RJ-P5-review fail-closed guards:
    // a wired reject site whose domain (107) or position (108) v1 does not emit faithfully
    // is a compile error, never a silent accept-all guard or dropped stream.
    RJ_101(
        "TTRP-RJ-101",
        "this node can never reject — remove the `rejects` wire (the stream is always empty; R-A2-α)",
    ),
    RJ_102(
        "TTRP-RJ-102",
        "the rejects cluster was moved off this engine because it cannot produce rejects (knob=escalate)",
    ),
    RJ_103(
        "TTRP-RJ-103",
        "the `_ttrp_` column prefix is reserved for synthesized rejects columns — rename this column (RS-5)",
    ),
    RJ_104("TTRP-RJ-104", "a volatile (impure) function cannot appear in a reject-capable position (R-C2-b)"),
    RJ_105("TTRP-RJ-105", "this ON expression spans both inputs — its rejects fall back to the pair schema (R-B3-β)"),
    RJ_106(
        "TTRP-RJ-106",
        "this engine cannot produce rejects; set `[ttrp] rejects-in-sql = escalate` to move the cluster to a " +
            "capable engine, or bind a rejects-capable engine (contracts §3/§4)",
    ),
    RJ_107(
        "TTRP-RJ-107",
        "only `cast(x as int)` (text->int64) and `op.div` produce rejects in v1; this reject-capable type is not " +
            "yet supported — remove the `rejects` wire, or change the target type (contracts §2 v1 roster)",
    ),
    RJ_108(
        "TTRP-RJ-108",
        "reject-capable expressions in a join `on:` do not produce rejects in v1 — move the `cast`/`op.div` into a " +
            "`calc` before the join and wire `rejects` there (contracts §5)",
    ),
    PRS_001("TTRP-PRS-001", null), // generic syntax error (ANTLR-reported)
    PRS_002("TTRP-PRS-002", "TTR-P has no `program` header — identity is the filename; delete this line (S12)"),
    PRS_003("TTRP-PRS-003", "multi-input ops take named inputs only: join(left: …, right: …) (C3-c)"),
    PRS_004("TTRP-PRS-004", "union takes the list form: union(a, b, c) (S11)"),
    PRS_005(
        "TTRP-PRS-005",
        "this name is a reserved port name (in, out, err, rejects, true, false, else) — choose another (S10)",
    ),

    // ---- AU-core-P0 · S0.1 — the recipe block's STRUCTURAL rejects (the walker / TtrpChecks). The
    // semantic recipe checks (routes ↔ wiring, parameters, actions, key lineage) are TTRP-REC-*, S1.1. ----
    PRS_006(
        "TTRP-PRS-006",
        "a recipe value the grammar reads as a name must be one the contract lists: `as of: now`, " +
            "`protocol: always | on_route`, `mode: exclusive | overlapping`, " +
            "`over: day | week | month | rows: N | gap: <duration>` (AU contracts §1)",
    ),
    REC_099(
        "TTRP-REC-099",
        "the time sugar (`latest`, `within`, `working_days`, `age`) compiles with a recipe — move the op into a " +
            "recipe's island, or spell it with the base ops",
    ),

    // ---- AU-core-P1 — the recipe checker (AU contracts §4): roles, wiring, parameters, key lineage, time ----
    ACT_001(
        "TTRP-ACT-001",
        "declare `by: role.<name>` on an approval-required action and resolve it against `def role`",
    ),
    ACT_002("TTRP-ACT-002", "use `startable_by: role.<name>` or a list of declared roles"),
    ACT_003("TTRP-ACT-003", "use a whole, non-negative duration, for example `2 working_days`"),
    ACT_004("TTRP-ACT-004", "write `egress_url:` as a string"),
    REC_000("TTRP-REC-000", "one recipe per file, and no `program` beside it"),
    REC_004("TTRP-REC-004", "project the recipe's `key` from the candidates island"),
    REC_005(
        "TTRP-REC-005",
        "filter the candidates by state, never by key — the program's `port:` selects single candidates (A-2)",
    ),
    REC_010(
        "TTRP-REC-010",
        "declare a `window { by: … over: … }` on the context, or restate it per candidate (keep the key, read " +
            "the other rows from the model, not from the candidates)",
    ),
    REC_011(
        "TTRP-REC-011",
        "align the batch program's schedule with the window's `over:` so a run covers whole windows",
    ),
    REC_012(
        "TTRP-REC-012",
        "restate the recipe per candidate, or run it with `port: none` — a set-level recipe cannot run for one key",
    ),
    REC_020(
        "TTRP-REC-020",
        "add the name to `parameters:` (a `def parameter` of the imports), or run the recipe from a program whose " +
            "port or event supplies it",
    ),
    REC_021("TTRP-REC-021", "import the package that defines the parameter, or drop it from `parameters:`"),
    REC_050(
        "TTRP-REC-050",
        "a snapshot measure does not add up across its snapshot dates — take `latest(by: …, per: …)` first, or " +
            "group by the snapshot date",
    ),
    REC_060("TTRP-REC-060", "islands only read — actions write (D-65); remove the INSERT/UPDATE/DELETE/MERGE"),
    REC_070(
        "TTRP-REC-070",
        "write the decision as a canonical body ending in a `switch`; SQL, foreign code, services and agents " +
            "belong in a `context`",
    ),

    // ---- AU-core-P2 — the recipe compile (review-119 M5): what `ttrp build` refuses, `check` and validate say ----
    REC_080(
        "TTRP-REC-080",
        "the island's output does not compile to a statement the door runs — restate it with what the message " +
            "names (a column the row carries, a whole-WHERE `IN`/`EXISTS`, a `target` island)",
    ),
    REC_100("TTRP-REC-100", "name a rule set of this project that has no error of its own"),
    REC_101(
        "TTRP-REC-101",
        "connect the input: `<input>: <port>` for a set, " +
            "`<input>: <port>.<column>` or `<input>: :<parameter>` for a value",
    ),
    REC_102("TTRP-REC-102", "give each input of the rule set one argument, under its own name"),
    REC_103(
        "TTRP-REC-103",
        "give a set input a port whose rows have the columns of its schema, " +
            "and a value input a column or a parameter of its type",
    ),
    REC_104("TTRP-REC-104", "give the value of the rule set another name than a key column of the recipe"),
    REC_105(
        "TTRP-REC-105",
        "write `query <name> per <column>`: a query that one entity of the model is bound to, " +
            "with each key column of that entity bound to a column of the candidates",
    ),
    REC_106(
        "TTRP-REC-106",
        "write `context <name> given schema <schema>` alone: its rows are handed to the recipe, " +
            "and a rule set reads them",
    ),
    REC_107(
        "TTRP-REC-107",
        "write `context <name>(in <rows>, out <port>) llm <def llm_call> per candidate " +
            "(<parameter>: <rows>.<column>, …)`; " +
            "a rule set reads its answers",
    ),
    REC_108("TTRP-REC-108", "give the rule set a field that is an item of a closed list"),
    REC_109("TTRP-REC-109", "decide on items of closed lists only, or leave `write_may_follow_typing` out"),
    REC_090("TTRP-REC-090", "place the entity on exactly one storage: er2db/hosts, or writable for an unbound entity"),
    PRS_007(
        "TTRP-PRS-007",
        "a recipe's shape: `recipe { }` is top-level only, a `target` role container needs a body, and a wiring " +
            "argument holds one action call or a list of values (AU contracts §1)",
    ),
    PRS_008(
        "TTRP-PRS-008",
        "named arguments belong to the recipe time functions (`age(since: …)`, `working_days(between: …, and: …)`, " +
            "`within(…)`); call every other function positionally, each name once",
    ),
    PRS_009(
        "TTRP-PRS-009",
        "write `calc(name = expression, …)` (or `calc { name = expression }`), and a join's kind once — `kind:` and " +
            "`type:` are one argument",
    ),
    PRS_010(
        "TTRP-PRS-010",
        "write a workflow, a recipe or a rule set once in a project: as `<name>.ttrp` or as `<name>.ttrp.yaml`",
    ),
    PRS_011(
        "TTRP-PRS-011",
        "one row for each value of a column: `aggregate { group by customer, largest = max(amount) }`; the values " +
            "alone: `select(customer) -> distinct()`",
    ),
    PRS_012(
        "TTRP-PRS-012",
        "write `package <name>` once, before everything else in a recipe's document",
    ),
    PRS_013(
        "TTRP-PRS-013",
        "a line that starts with a name continues with `=` or `->`; an import is `import <package>`",
    ),
    PRS_014(
        "TTRP-PRS-014",
        "an operation reads the arguments of its form and no other; conditions are joined with `and`",
    ),
    FRG_001("TTRP-FRG-001", "supported fragment dialects: sql, pandas, ttrb, ttrb-cs (C3-g/C4-f)"),

    // ---- Stage 6.3 bare-fragment programs (FRG) ----
    FRG_002(
        "TTRP-FRG-002",
        "no dialect marker: use the .ttr.sql / .ttr.py extension or a first-line `-- ttr: dialect=…` comment (contracts §1)",
    ),
    FRG_003(
        "TTRP-FRG-003",
        "a bare-fragment program needs [ttrp] bare-target (and bare-shell) — no fallback guessing (P2)",
    ),

    // ---- AG B5 file-backed fragments (FRG) ----
    FRG_004(
        "TTRP-FRG-004",
        "check the path — it is relative to the program file (and the program must be saved to a file)",
    ),
    FRG_005(
        "TTRP-FRG-005",
        "name the fragment file .ttrb / .ttrb-cs / .ttr.sql / .ttr.py, or start it with a `# ttr: dialect=…` line",
    ),
    FRG_006("TTRP-FRG-006", "take them out of the comment; a condition that needs them stands in a flow form"),
    FRG_007("TTRP-FRG-007", "write its full name, with the schema and a dot before it, such as erp.program"),

    // ---- Stage 6.1 TTR-SQL dialect ids (SQL) — messages/suggestions come from the reject
    // table (ttr-sql.rejects.toml); the enum carries the DEFAULT suggestion, overridable per-site.
    SQL_001("TTRP-SQL-001", "TTR-SQL is read-only; writes go through canonical `store` (A3)"),
    SQL_002("TTRP-SQL-002", "use LIMIT n"),
    SQL_003("TTRP-SQL-003", "generic SQL only — remove the hint"),
    SQL_004("TTRP-SQL-004", "use double quotes"),
    SQL_005("TTRP-SQL-005", "use CAST(x AS type)"),
    SQL_006("TTRP-SQL-006", "no subquery expressions; EXISTS/IN in WHERE are the only subquery forms"),
    SQL_007("TTRP-SQL-007", "window functions are v2"),
    SQL_008("TTRP-SQL-008", "TTR-SQL is one query expression"),
    SQL_009("TTRP-SQL-009", "one query expression per fragment"),
    SQL_010("TTRP-SQL-010", "the fragment's final SELECT is the container's default out port"),
    SQL_011("TTRP-SQL-011", "author this in canonical TTR-P (PIVOT is canonical-only in v1)"),
    SQL_012("TTRP-SQL-012", "lift it into a WITH cte — CTE names become SSA labels"),
    SQL_013("TTRP-SQL-013", "spell the ON condition explicitly"),
    SQL_014("TTRP-SQL-014", "add ORDER BY before LIMIT (deterministic results, A4/Q9)"),
    SQL_015("TTRP-SQL-015", null), // generic TTR-SQL syntax error (grammar reject, no curated form)
    SQL_016(
        "TTRP-SQL-016",
        "in a recipe: name it in WITH cte AS (SELECT a + b AS k …) and group by k; instead of a position, its column",
    ),
    SQL_017(
        "TTRP-SQL-017",
        "in a recipe: name it in the SELECT (… AS n) and write ORDER BY n; instead of a position, its column",
    ),
    SQL_019(
        "TTRP-SQL-019",
        "in a recipe: name CASE WHEN n IS NULL THEN 0 ELSE 1 END AS k in the SELECT and write ORDER BY k, n",
    ),
    SQL_020("TTRP-SQL-020", "in a recipe: write LIMIT alone, after an ORDER BY that puts the wanted rows first"),
    SQL_022(
        "TTRP-SQL-022",
        "in a recipe: select each under a name of its own: a.k AS k_a, b.k AS k_b; GROUP BY stays as it is",
    ),
    SQL_023("TTRP-SQL-023", "in a recipe: add the column to GROUP BY, or read it in an aggregate: MIN(…) AS name"),
    SQL_024("TTRP-SQL-024", "in a recipe: add the column to the SELECT"),
    SQL_025("TTRP-SQL-025", "end the first comment before the second one begins"),
    SQL_026("TTRP-SQL-026", "write an ordinary space"),
    SQL_027("TTRP-SQL-027", "write the number with digits and one point; put a space or AS before a name"),
    SQL_028(
        "TTRP-SQL-028",
        "write the name in double quotes, or behind its table: a.user; for the day of today write CAST(now() AS date)",
    ),
    SQL_029(
        "TTRP-SQL-029",
        "leave `only` out; write a table of this name in double quotes",
    ),
    SQL_030(
        "TTRP-SQL-030",
        "write IS NULL or IS NOT NULL; for a name write AS before it",
    ),
    SQL_031(
        "TTRP-SQL-031",
        "write the columns: a.region, or a.* for all of them",
    ),
    SQL_032(
        "TTRP-SQL-032",
        "declare it at the beginning of the program: param wanted: string",
    ),
    SQL_033(
        "TTRP-SQL-033",
        "write a space before the minus, or <> for !=",
    ),
    SQL_034(
        "TTRP-SQL-034",
        "write a SELECT for each total with UNION ALL between them; write a function of this name in double quotes",
    ),

    // ---- Stage 6.2 TTR-pandas dialect ids (PD) — messages from ttr-pandas.rejects.toml ----
    PD_001(
        "TTRP-PD-001",
        "not in the TTR-pandas method roster: select calc filter join aggregate sort union limit load store display",
    ),
    PD_002(
        "TTRP-PD-002",
        "no lambdas — write the expression directly in filter/calc (expressions are grammar, not API)",
    ),
    PD_003("TTRP-PD-003", "use load()/store() — IO beyond load() is canonical-land"),
    PD_004("TTRP-PD-004", "use .filter(amount > 0)"),
    PD_005("TTRP-PD-005", "TTR-pandas has no control flow — statements are assignment + chain"),
    PD_006("TTRP-PD-006", "no index — tables are relational; use filter/select"),
    PD_007("TTRP-PD-007", "write the bare column name"),
    PD_008("TTRP-PD-008", "single default-out in fragments — branch in a canonical container"),
    PD_009("TTRP-PD-009", "add .sort() before .limit() (deterministic results, A4/Q9)"), // S15 mirror
    PD_010("TTRP-PD-010", null), // generic TTR-pandas syntax error (grammar reject, no curated form)
    PD_011("TTRP-PD-011", "in a recipe: name it in .calc(k: a - b) first and write by: k"),
    PD_012("TTRP-PD-012", "in a recipe: write .sort(by: n, dir: desc); empty values stand last"),

    // ---- TTR-B dialect ids (B) — messages + suggested sentences come from the skin's reject table
    // (ttrb/rejects.<lang>.yaml, AG B6); the enum carries the English default suggestion.
    B_001(
        "TTRP-B-001",
        "To ask the host for a change: Set <attribute> of <entity> with key <key> to <value> with reason \"<reason>\".",
    ),
    B_002("TTRP-B-002", "Combine that with <name>. / Store that to <model-ref>."),
    B_003("TTRP-B-003", "Model changes belong in TTR-M; data writes are Store: Store that to <model-ref>."),
    B_004("TTRP-B-004", "Start the sentence with a roster verb, e.g. Keep only the rows where <condition>."),
    B_005("TTRP-B-005", "# a comment"),
    B_006("TTRP-B-006", "Mark the fragment with the sentence's language (`\"\"\"ttrb-cs`) or use this skin's roster."),
    B_007("TTRP-B-007", "Use a listed verbose form or the canonical operator."),
    B_008("TTRP-B-008", "Author the Pivot node in canonical TTR-P."),
    B_101("TTRP-B-101", "Remove the character, or put the text in quotes."),
    B_102("TTRP-B-102", "If <condition>:  — then the block's sentences on the next lines, indented."),
    B_103("TTRP-B-103", "Indent every sentence of a block by the same amount."),
    B_104(
        "TTRP-B-104",
        "Send an e-mail to <recipient> with subject \"<subject>\", template \"<template>\", key <key> [and attachments <a>, <b>].",
    ),
    B_105("TTRP-B-105", "Set <attribute> of <entity> with key <key> to <value> with reason \"<reason>\"."),
    B_106("TTRP-B-106", "Create a manual task for <recipient> \"<title>\" with description \"<description>\"."),
    B_107("TTRP-B-107", "Count the rows of <table> as <name>."),
    B_108("TTRP-B-108", "Attach <table> to the result."),
    B_109("TTRP-B-109", "Choose another name — a keyword cannot name a column, a table or a result."),
    B_110("TTRP-B-110", "Join the conditions with `and` in one block: If <a> and <b>:"),
    B_114("TTRP-B-114", "Put the block condition into the route condition with `and`."),
    B_111("TTRP-B-111", "Send that to output <port>."),
    B_112("TTRP-B-112", "Declare the port in the container header — container <name>(…, out <port>) …"),
    B_113(
        "TTRP-B-113",
        "Name it and use the name — Call that <name>. — continue from it with `that`, or send it to an output.",
    ),

    // ---- Stage 1.2 expression ids (EQ above; FN/AGG/TYP/EXP here) ----
    FN_001(
        "TTRP-FN-001",
        "unknown function — check the spelling against the builtin roster; known aliases suggest their canonical (T5-c)",
    ),
    FN_002(
        "TTRP-FN-002",
        "check the call's arity and argument types against the catalogue signature (T5-c)",
    ),
    AGG_001(
        "TTRP-AGG-001",
        "aggregate functions are only legal inside aggregate(…) / aggregate { … } (B-T5)",
    ),
    EXP_001(
        "TTRP-EXP-001",
        "only input columns are in scope inside op expressions — variables never resolve here (C3-a-iv)",
    ),
    EXP_002("TTRP-EXP-002", "sort takes columns only — name the value first: calc { k = a - b } -> sort(k)"),
    EXP_003(
        "TTRP-EXP-003",
        "in a recipe: say whose it is — in SQL by the alias of its table, elsewhere by left. or right. or its variable",
    ),
    EXP_004("TTRP-EXP-004", "name the value: select(short = a - b)"),
    EXP_005("TTRP-EXP-005", "in a recipe: name a column that this table has, or the table that has the column"),
    EXP_006(
        "TTRP-EXP-006",
        "two columns need two names: n = count(line_id), select(left.customer, asked_by = right.customer), in SQL COUNT(l.line_id) AS n",
    ),
    EXP_007(
        "TTRP-EXP-007",
        "write the text without the blanks at its end; no value that is read has them, so none would be equal to it",
    ),
    EXP_008(
        "TTRP-EXP-008",
        "in a recipe: make one side a decimal, cast(a as decimal(19, 2)) / b, or in TTR-B, which has no cast, " +
            "a * 1.0 / b; for a whole number round that and cast it, cast(round(cast(a as decimal(19, 2)) / b) as int)",
    ),
    EXP_009(
        "TTRP-EXP-009",
        "in a recipe: write the digits as a number, round(x, 2), or give the value its digits first, " +
            "round(cast(x as decimal(19, 4)), n)",
    ),
    EXP_010(
        "TTRP-EXP-010",
        "say the type of the column: with its table in the model or the schema of its file, or here with a cast, " +
            "cast(total as decimal(19, 2)) / 100",
    ),
    TYP_001(
        "TTRP-TYP-001",
        "add an explicit cast(x as <type>) — there is no implicit coercion across type kinds (B-T5/Q9-4)",
    ),
    TYP_002(
        "TTRP-TYP-002",
        "no cast rule for this type pair — this coercion is undefined; there is no legal cast (B-T5)",
    ),
    TYP_003(
        "TTRP-TYP-003",
        "compare a date with a date, such as another column; `is null` finds the empty ones, and without a second " +
            "value they stay empty",
    ),
    TYP_004(
        "TTRP-TYP-004",
        "write a date as \"2026-09-18\", and a timestamp as \"2026-09-18\" or \"2026-09-18 10:30:00\"; " +
            "`cast(x as date)` makes a date of a column with such texts",
    ),

    // ---- Stage 1.3 resolution ids (WLD / RES / SCH / CFG / MOV) ----
    WLD_001(
        "TTRP-WLD-001",
        "select a world: set `world = \"…\"` under [ttrp] in modeler.toml, or pin one with `uses world \"…\"` (contracts §2)",
    ),
    WLD_002(
        "TTRP-WLD-002",
        "check the world qname against the model repo's `def world` declarations (S22)",
    ),
    WLD_003(
        "TTRP-WLD-003",
        "name a `def world` — this qname is a different kind of object (D-d)",
    ),
    WLD_004(
        "TTRP-WLD-004",
        "exactly one storage may declare `staging: true` in a world (D-f); remove the extra one",
    ),
    RES_001(
        "TTRP-RES-001",
        "no object of the expected kind by that name — add an `import`, use the full qname, or check the world (D-b)",
    ),
    RES_002(
        "TTRP-RES-002",
        "the name is exported by more than one import — qualify it with its full qname (C2-d/D-b, no first-wins)",
    ),
    RES_003(
        "TTRP-RES-003",
        "`target` takes an engine instance — use a `def engine` declared in the world (D-b position typing)",
    ),
    RES_004(
        "TTRP-RES-004",
        "name a `def relation` declared between the two joined entities (D-a sub-2)",
    ),
    RES_005(
        "TTRP-RES-005",
        "bind it in the model (er2db) to a table, a query or a column, or reference the db object directly (E-d)",
    ),
    RES_006(
        "TTRP-RES-006",
        "the import path resolves to no package — check the package name against the model repo (D-b)",
    ),
    SCH_001(
        "TTRP-SCH-001",
        "only one schema is allowed at each level — remove the duplicate declaration (D-c same-level conflict)",
    ),
    SCH_002(
        "TTRP-SCH-002",
        "declare a schema: inline `schema: { … }`, a program `def schema`, or on the storage in the world (schema-on-read is banned, T7)",
    ),
    SCH_003(
        "TTRP-SCH-003",
        "use a TTR db-schema type (S23): int/integer, decimal, string/text/char/varchar, bool/boolean, float, double, number, date, timestamp, datetime, object, list",
    ),
    SCH_004(
        "TTRP-SCH-004",
        "give the program's schema another name, or leave it out",
    ),
    CFG_001(
        "TTRP-CFG-001",
        "check the allowed values for this [ttrp] key (contracts §2)",
    ),
    CFG_002(
        "TTRP-CFG-002",
        "unknown [ttrp] key — check the spelling against the contracts §2 key roster",
    ),
    MOV_001(
        "TTRP-MOV-001",
        "`store` takes a storage — use a `def storage` declared in the world (D-b position typing)",
    ),

    // ---- Stage 2.2 world-binding + capability ids (WLD/CAP/MOV; existing 001-004/001 kept) ----
    WLD_005(
        "TTRP-WLD-005",
        "unknown engine type — no shipped capability manifest matches; shipped types: postgres-16, polars, bash (T6)",
    ),
    WLD_006(
        "TTRP-WLD-006",
        "no staging declared: mark one storage `staging: true` in the world, or set `[ttrp] staging` (D-f, contracts §2)",
    ),
    WLD_007(
        "TTRP-WLD-007",
        "no invocation binding for this (data engine, executor) pair — the executor manifest supports: pg, polars, display (F-c)",
    ),
    CAP_001(
        "TTRP-CAP-001",
        "node kind is not native on this engine — Stage 2.3 lowers it or re-places it (informational)",
    ),
    CAP_002(
        "TTRP-CAP-002",
        "function is not in this engine's supported set — Stage 2.3 lowers it or re-places the node (informational)",
    ),
    CAP_003(
        "TTRP-CAP-003",
        "node re-placed to a capable engine (function unsupported); target it explicitly or set `[ttrp] split-policy = error` (T5-b)",
    ),
    CAP_005(
        "TTRP-CAP-005",
        "no engine in the world supports this function — bind it, rewrite it, or add a capable engine (T5-b)",
    ),
    CAP_006(
        "TTRP-CAP-006",
        "on a database write the container in SQL; in a recipe give each table of a union a context of its own",
    ),
    CAP_101(
        "TTRP-CAP-101",
        null,
    ),
    CAP_102(
        "TTRP-CAP-102",
        null,
    ),

    // ---- PL-P2.S1 executor-capability gate (F-4 vocabulary; T6 — the world's executor
    // manifest must declare a feature before a program may use it, else an ordinary
    // capability compile error). CAP-2xx = the F-4 block; the message names the capability. ----
    CAP_201(
        "TTRP-CAP-201",
        "this world's executor does not support runtime `param`s (F-4-i) — deploy to a platform (tatrman) " +
            "executor, or remove the params",
    ),
    CAP_202(
        "TTRP-CAP-202",
        "this world's executor does not support `on failure of` islands (F-4-iv) — deploy to a platform " +
            "(tatrman) executor, or remove the on-failure container",
    ),
    CAP_203(
        "TTRP-CAP-203",
        "this world's executor does not support per-island `retries` (F-4-ii) — deploy to a platform " +
            "(tatrman) executor, or remove the retries attribute",
    ),

    /** D-145: `native` is no executor type any more; the estate's process engine (`process_engine`) replaces it. */
    TGT_006("TTRP-TGT-006", "retired executor type: the process engine replaces `native` (D-145)"),

    // ---- AU-core CG (D-142, grammar 0.22): the orchestration constructs the process engine took over parse for one
    // release and are refused, one id per construct; the suggestion is what models it now (ttr-semantics
    // RemovedConstructs — the one table, shared with the automation validator). ----
    CUT_001("TTRP-CUT-001", Cut.PROCESS.replacement),
    CUT_002("TTRP-CUT-002", Cut.DEPLOYMENT_PROCESS.replacement),
    CUT_003("TTRP-CUT-003", Cut.TRIGGER.replacement),
    CUT_004("TTRP-CUT-004", Cut.NATIVE_TARGET.replacement),
    CUT_005("TTRP-CUT-005", Cut.CONNECTORS.replacement),
    CUT_006("TTRP-CUT-006", Cut.DELIVER.replacement),
    CUT_007("TTRP-CUT-007", Cut.SCHEDULE.replacement),
    CUT_008("TTRP-CUT-008", Cut.ASK_DUE.replacement),
    CUT_009("TTRP-CUT-009", Cut.EVENT_PORT.replacement),
    CUT_010("TTRP-CUT-010", Cut.EVENT_SCHEMA.replacement),
    CUT_011("TTRP-CUT-011", Cut.SINK_DELIVER.replacement),
    CUT_012("TTRP-CUT-012", Cut.SINK_TASK.replacement),
    CUT_013("TTRP-CUT-013", Cut.SINK_START.replacement),
    CUT_014("TTRP-CUT-014", Cut.SINK_EMIT.replacement),
    CUT_015("TTRP-CUT-015", Cut.ON_DUE.replacement),
    CUT_016("TTRP-CUT-016", Cut.ROLE_DELIVERY.replacement),

    // Grammar 0.23: what a workflow and an operation replace, refused the same way.
    CUT_017("TTRP-CUT-017", Cut.SERVICE.replacement),
    CUT_018("TTRP-CUT-018", Cut.CALL_ISLAND.replacement),
    CUT_019("TTRP-CUT-019", Cut.PROGRAM.replacement),
    CUT_020("TTRP-CUT-020", Cut.DEPLOYMENT_PROGRAM.replacement),
    CUT_021("TTRP-CUT-021", Cut.STARTABLE_BY.replacement),
    CUT_022("TTRP-CUT-022", Cut.DEBUG.replacement),
    CUT_023("TTRP-CUT-023", Cut.GRANT_PROGRAM.replacement),
    CUT_024("TTRP-CUT-024", Cut.ACTIONS.replacement),
    CUT_025("TTRP-CUT-025", Cut.TURN_ISLAND.replacement),
    CUT_026("TTRP-CUT-026", Cut.APPROVAL_PROGRAM.replacement),

    CAP_204(
        "TTRP-CAP-204",
        "this world's executor is read-only and does not allow `store` — route the rows to a `display`, " +
            "or deploy to an executor that writes (bash / tatrman)",
    ),
    MOV_002(
        "TTRP-MOV-002",
        "cannot stage between these engines via the staging storage — one side cannot read/write it (T6-e); pick a reachable `via`",
    ),
    MOV_003(
        "TTRP-MOV-003",
        "data leaves an `rls: true` storage — verify this egress is intended, or set `[ttrp] rls-egress = error` (Q8)",
    ),
    MOV_004(
        "TTRP-MOV-004",
        "this engine has no read relation to the loaded storage — load it in a container targeting a capable engine (T6-e)",
    ),
    MOV_005(
        "TTRP-MOV-005",
        "rows go from a container on a database to one on Polars, and from an SQL text to a flow form on the same " +
            "database; read a table with an SQL text on its own database, and write all other steps into one container",
    ),
    MOV_006(
        "TTRP-MOV-006",
        "the program can be right, and the compiler makes nothing that gives these rows; until it does, give the " +
            "output a step of its own in its container, such as a filter",
    ),
    MOV_007(
        "TTRP-MOV-007",
        "lead an arrow to the input, and read a table with an SQL text on its own database; on a database the " +
            "program is right where the input is meant to be the table of that name",
    ),
    MOV_008(
        "TTRP-MOV-008",
        "write `db-schema` under `[schemas.<name>]` in `modeler.toml`; a container with steps reads the table from there",
    ),

    // ---- Stage 5.2 `.ttrl` view-state pair-integrity ids (LAY) ----
    LAY_001(
        "TTRP-LAY-001",
        "layout entries no longer match the graph (SSA chain changed or nodes removed) — reset or re-place them (C1-c-i)",
    ),
    LAY_002(
        "TTRP-LAY-002",
        "the `.ttrl` sidecar failed to parse — fix or delete it; the canvas falls back to auto-layout",
    ),
    LAY_003(
        "TTRP-LAY-003",
        "the `.ttrl` sidecar references a canvas that is not in the graph — remove the stale canvas block",
    ),

    // ---- Stage 5.4 graphical-edit ids (EDIT) ----
    EDIT_001(
        "TTRP-EDIT-001",
        "stale document version — re-pull the graph and replay the edits against the current version (C1-d-iii)",
    ),
    EDIT_002(
        "TTRP-EDIT-002",
        "canvas-edit refusal — a fragment interior / derived container (edit the fragment as text; C2-f, C1-b-iv), " +
            "or a node removal that would orphan live outputs (the refusal names the dependents; FO-A1 §1)",
    ),
    EDIT_003(
        "TTRP-EDIT-003",
        "unknown or unsupported graph-edit op — use the closed β vocabulary (C1-d-i); everything else is a text edit",
    ),
    EDIT_004(
        "TTRP-EDIT-004",
        "invalid edit target (unknown ζ / container, or an occupied single-in port) — no partial edits are applied (C1-d)",
    ),

    // ---- MD dot-path ids (area MD; the resolver's TTRP-MD-001..014 roster, contracts §6) ----
    // Mirrors `org.tatrman.ttr.md.resolve.MdDiagId`: the frontend surfaces a resolver
    // `MdDiagnostic` at the path's source range through these enum seats. The one-line
    // message comes from the resolver's §6 text + per-occurrence detail (S3-A4); the
    // `suggestedAlternative` here is the authoring hint for the actionable rejects.
    MD_001("TTRP-MD-001", null),
    MD_002("TTRP-MD-002", null),
    MD_003("TTRP-MD-003", "the path is ambiguous — pick one of the listed canonical forms, or add a qualifier"),
    MD_004("TTRP-MD-004", "bind the `*`/set/range to an attribute with a qualified pair (e.g. `month.*`)"),
    MD_005("TTRP-MD-005", "a path carries at most one measure (D12) — split into two expressions"),
    MD_006("TTRP-MD-006", "collapse the repeated attribute into a `{a, b}` member set (D15)"),
    MD_007("TTRP-MD-007", "qualify the bare member as `dim.member` — bare members need a live catalog (D18)"),
    MD_008(
        "TTRP-MD-008",
        "collapse the free dimension with an explicit agg token, or compare in a non-scalar position (R17)",
    ),
    MD_009(
        "TTRP-MD-009",
        "pin, restrict, or `dim.*` every grain dimension, and name the measure — the LHS is strict (R19)",
    ),
    MD_010("TTRP-MD-010", "declare an allocation strategy on the binding for the spread dimension (R21)"),
    MD_011("TTRP-MD-011", "check the member against the domain's published catalog (D13)"),
    MD_012(
        "TTRP-MD-012",
        "rename the input column, or qualify the path (`dim.member`), so a drilling MD chain is not shadowed " +
            "by a same-named column — it cannot be that column (R23)",
    ),
    MD_013("TTRP-MD-013", null),
    MD_014("TTRP-MD-014", "shorten the path — the resolver hit its search bound on this input (R8)"),

    // ---- `entry` stdlib surface (contracts §7). EN-P2 seated 001..005/007; EN-P5 seats 006 (call-fn);
    // 008 (Q-8 beyond reservation) is seated by its phase with its fixtures. Messages name the offending
    // column/row/call at the site (RJ_104 pattern) — the static text is the fix hint.
    EN_001(
        "TTRP-EN-001",
        "the batch does not match the target table's md shape — check the named column, its type, or the " +
            "key/values usage for the op (contracts §5)",
    ),
    EN_002(
        "TTRP-EN-002",
        "this verb does not match the target's declared change-semantics (e.g. `effective-date-change` needs " +
            "an scd2 target, `reverse-and-replace` a ledger target) (contracts §4/§9)",
    ),
    EN_003(
        "TTRP-EN-003",
        "the declared change-semantics is missing a required role column (scd2 needs valid-from/valid-to; " +
            "ledger needs reversal-link) — declare it in the md table (contracts §2)",
    ),
    EN_004(
        "TTRP-EN-004",
        "a hard delete is not emittable for a ledger/scd2 target — use `delete-rows` (soft-close for scd2, pure " +
            "reversal for ledger); §12 remains the server gate (contracts §4)",
    ),
    EN_005(
        "TTRP-EN-005",
        "an apply program is pure — no flow constructs (load/store/display) and no foreign call except " +
            "`call-fn(...)` to a `pure`-certified canon-function (contracts §6, P-3)",
    ),
    EN_006(
        "TTRP-EN-006",
        "a `call-fn` is malformed or unresolvable — check the string-literal id, the arg count/types " +
            "against the canon-function signature, and that a registered version satisfies the constraint " +
            "(contracts §6)",
    ),
    EN_007(
        "TTRP-EN-007",
        "the apply program's target table has no md model resolution — check the `<table>` in the program name " +
            "and the imported package (contracts §1)",
    ),

    // MD-015…023 — cubelet statements (S5C, contracts §6/§11). MD-018 (journal role) is wired in S5C-B.
    MD_015("TTRP-MD-015", "fix the `with` clause: every key must be known and match the existing binding (R26/R27)"),
    MD_016("TTRP-MD-016", "drop the measure/agg token — a `-=` deletes by key and ignores values (R29)"),
    MD_017("TTRP-MD-017", "`-=` is not defined on a diff-journaled cubelet — deltas can't be deleted (R29)"),
    MD_018("TTRP-MD-018", "add the technical-column role the journaling mode needs to the backing table (R30)"),
    MD_019(
        "TTRP-MD-019",
        "a write needs a bound target cubelet — a virtual or unbound cubelet has no backing table (§5)",
    ),
    MD_020(
        "TTRP-MD-020",
        "use a bare-identifier target for `:=`/`-=` — cubelet statements need a name, not a slice (R24)",
    ),
    MD_021("TTRP-MD-021", "`+=`/`-=` needs an existing target — create it first with `=`/`:=` (R24)"),
    MD_022(
        "TTRP-MD-022",
        "the script variable shadows a model cubelet of the same name — rename to avoid confusion (R25)",
    ),
    MD_023("TTRP-MD-023", "match the RHS grain/measures to the target cubelet — no silent reshape (R26/R28)"),
    MD_024(
        "TTRP-MD-024",
        "MD write statements are checked but not yet executed by the compile pipeline (S5C deferral)",
    ),

    // ---- PL-P1 ② seam-client ids (platform contracts §21). LCK = ttr.lock / fetch;
    // STA = statistics source; IMP = import-schema. ----
    LCK_001(
        "TTRP-LCK-001",
        "`ttr.lock` is missing or unparseable where a connected binding is configured — run `ttr fetch`",
    ),
    LCK_002(
        "TTRP-LCK-002",
        "`--frozen`: a pinned archive is absent from the cache — run `ttr fetch` and commit the lock diff",
    ),
    LCK_003(
        "TTRP-LCK-003",
        "`--offline`: compiling from cache; staleness is recorded in the compile record",
    ),
    LCK_004(
        "TTRP-LCK-004",
        "the lock pins a platform world whose declared `extends` target contradicts it (K) — reconcile the worlds",
    ),
    STA_001(
        "TTRP-STA-001",
        "stats entry discarded: object schema hash mismatch — the object degrades to the static cost model",
    ),
    IMP_001(
        "TTRP-IMP-001",
        "import-schema qname collision after mangling — add a rename mapping entry (never auto-suffixed)",
    ),

    // ---- PL-P2.S1 runtime params (F-4-i, PARAM) + on-failure islands (F-4-iv, FAIL). Structural
    // checks (TtrpChecks); the executor-capability gate is CAP-2xx above (needs the bound world). ----
    PARAM_001(
        "TTRP-PARAM-001",
        "a runtime param must be a scalar type: string, int, decimal, date, datetime, or bool (F-4-i)",
    ),
    PARAM_002(
        "TTRP-PARAM-002",
        "duplicate param name — each `param` is declared once per program (F-4-i)",
    ),
    PARAM_003(
        "TTRP-PARAM-003",
        "`@run-date` is the only builtin default and applies to a `date`/`datetime` param — use a literal " +
            "default for other types (F-4-i)",
    ),
    FAIL_001(
        "TTRP-FAIL-001",
        "`on failure of` names an unknown island — reference a container declared in this program (F-4-iv)",
    ),
    FAIL_002(
        "TTRP-FAIL-002",
        "an on-failure island cannot depend on itself (directly or transitively) — break the on-failure cycle (F-4-iv)",
    ),
    FAIL_003(
        "TTRP-FAIL-003",
        "`absorbs` is reserved (F-4-iv γ) and unavailable in v1 — a handled failure still ends the run non-success; " +
            "drop `absorbs`",
    ),

    // ---- Action displays (DSP): `display(<name>)` held to a declared row schema (grammar 0.14 `def schema`,
    // in scope through `import <pkg>.*`). 001/002/004/005 are errors, 003 a warning (severity set at the site). ----
    DSP_001(
        "TTRP-DSP-001",
        "the action display's schema requires this column — produce it (e.g. `calc { <col> = … }`) before the " +
            "display, or mark it `optional: true` in the schema",
    ),
    DSP_002(
        "TTRP-DSP-002",
        "the column's type is not assignable to the schema's — assignable is the same type, int → decimal/float, " +
            "or any scalar → text; convert it with `cast(x as <type>)` before the display",
    ),
    DSP_003(
        "TTRP-DSP-003",
        "the column is not in the action display's schema and is dropped from the display's output — `select` " +
            "the schema's columns to silence this",
    ),
    DSP_004(
        "TTRP-DSP-004",
        "only an action display (a declared row schema in an imported package) may take several sources — rename " +
            "the displays, or declare `def schema <name>` in a TTR-M package and import it",
    ),
    DSP_005(
        "TTRP-DSP-005",
        "an action display's column must be a scalar every engine can produce — declare it as text, int, bigint, " +
            "smallint, decimal (precision ≤ 38), float, bool, date, time, datetime or timestamp",
    ),
    DSP_006(
        "TTRP-DSP-006",
        "write the display's name with letters, digits, spaces and `_ - . , ( )`, with no `.` at its beginning and no `..`",
    ),

    // ---- TTRP 0.5 (CN-P2 S2.6, CN-D29): the conceptual-model forms parse anywhere (the grammar stays
    // target-neutral) and only a cn `definition:` / `members:` / `filter:` block reads them. ----
    DOC_001("TTRP-DOC-001", "place a valid container block after its recipe skeleton"),
    DOC_002("TTRP-DOC-002", "give every recipe skeleton and container a unique name"),
    DOC_003("TTRP-DOC-003", "run ttrp build to regenerate the derived artifacts"),
    DOC_004("TTRP-DOC-004", "use ttrp, sql, ttrb, ttrb-cs or python as the fence tag"),
    DOC_005("TTRP-DOC-005", "update the reader to act on the newer annotation type, if needed"),

    // ---- TTRP 0.8: rule sets. One id per reason a rule set is refused. ----
    RUL_001("TTRP-RUL-001", "give each rule set of the project a name of its own"),
    RUL_002("TTRP-RUL-002", "write each input, named value and value of a row once, under a name of its own"),
    RUL_003("TTRP-RUL-003", "name an input, a named value, or `<named value>.<value>` of a rule set it uses"),
    RUL_004(
        "TTRP-RUL-004",
        "write `<input>: <type>` for one value, or `<input>: set of <schema>` with a schema of text, int, decimal, " +
            "float, bool, date, datetime or `closed_list.<name>` columns",
    ),
    RUL_005("TTRP-RUL-005", "break the circle: a named value is computed from earlier ones, never from itself"),
    RUL_006("TTRP-RUL-006", "break the circle: a rule set never uses itself, directly or through another"),
    RUL_007("TTRP-RUL-007", "call a function of the expression language or a rule set of this project"),
    RUL_008("TTRP-RUL-008", "give every input of the rule set by name, each with a value or a set of its type"),
    RUL_009("TTRP-RUL-009", "compare and compute with values of one kind"),
    RUL_010(
        "TTRP-RUL-010",
        "a rule set computes from its declared inputs alone — declare an input for what comes from outside",
    ),
    RUL_011("TTRP-RUL-011", "summarise a set in a named value of its own: `n := count(<set>)`"),
    RUL_012("TTRP-RUL-012", "qualify the column with its set, or rename the input or the named value"),
    RUL_013("TTRP-RUL-013", "write exactly one `switch` or one `if`; a second decision is a rule set of its own"),
    RUL_014("TTRP-RUL-014", "write `mode: exclusive`, `mode: first` or `mode: all`"),
    RUL_015("TTRP-RUL-015", "give a row at most one cell per column, and separate the cells with `;`"),
    RUL_016("TTRP-RUL-016", "give the table `mode: first`, or make a column that compares the two"),
    RUL_017("TTRP-RUL-017", "choose another name"),
    RUL_018("TTRP-RUL-018", "use a rule set as the whole of a named value: `risk := customer_risk(…)`"),
    RUL_019("TTRP-RUL-019", "repair the rule set it uses first; its own document says what is wrong"),
    RUL_020("TTRP-RUL-020", "add a row that takes this case, or an `else`"),
    RUL_021("TTRP-RUL-021", "change one of the two rows so that a case fits only one, or write `mode: first`"),
    RUL_022("TTRP-RUL-022", "move the row up, change its cells or remove it"),
    RUL_023("TTRP-RUL-023", "write the smaller end first: `[1..5]`; a round bracket leaves the end out"),
    RUL_024(
        "TTRP-RUL-024",
        "add an `else`, or make sure the data keeps to one row: another case is refused at run time",
    ),
    WF_001(
        "TTRP-WF-001",
        "give each workflow of the project a name of its own, and its document nothing but workflows",
    ),
    WF_002(
        "TTRP-WF-002",
        "write `request: <schema>` and `result: <schema>` once each, and if you like " +
            "`llm: closed_static_list` or `llm: closed_list_with_params`",
    ),
    WF_003("TTRP-WF-003", "give each step, and each item of a loop, a name of its own"),
    WF_004("TTRP-WF-004", "choose another name: no `request`, no `ttr` in front, no `__` and at most 64 characters"),
    WF_005("TTRP-WF-005", "name a `def operation` that the document's imports bring in"),
    WF_006("TTRP-WF-006", "name a recipe of this project that has no error of its own"),
    WF_007("TTRP-WF-007", "name a workflow of this project that has no error of its own"),
    WF_008("TTRP-WF-008", "give each argument once, under the name the called piece has for it"),
    WF_009("TTRP-WF-009", "write a reference, or give the value a name first: `let <name> := <expression>`"),
    WF_010("TTRP-WF-010", "give a value of the type the called piece declares"),
    WF_011("TTRP-WF-011", "name a field of the request (`request.<field>`) or an output of an earlier step"),
    WF_012("TTRP-WF-012", "read a step of this branch, or one that stands before the `if` or the `switch`"),
    WF_013("TTRP-WF-013", "write the step it reads before it"),
    WF_014("TTRP-WF-014", "read the data again after the loop: no step reads the rounds of a `for each`"),
    WF_015("TTRP-WF-015", "write `for each <item> in <set>` over a set that an earlier step returned"),
    WF_016("TTRP-WF-016", "loop over the bare name of an earlier step that answers a set"),
    WF_017(
        "TTRP-WF-017",
        "write `<step>.<column>` for one value, and the bare name of a step that answers a set for its rows",
    ),
    WF_018("TTRP-WF-018", "end every way through the workflow with one `return { … }` or `fail \"…\"`, outside a loop"),
    WF_019("TTRP-WF-019", "write each `case` once, with a constant of the type of the `switch`"),
    WF_020("TTRP-WF-020", "break the circle: a workflow never runs itself, directly or through another"),
    WF_021("TTRP-WF-021", "let the LLM answer with an item of a closed list, and use that"),
    WF_022(
        "TTRP-WF-022",
        "use items of closed lists only, or write `llm: closed_list_with_params`: the write then waits for an approval",
    ),
    WF_023(
        "TTRP-WF-023",
        "write `write_may_follow_typing: true` in the recipe, once its typing is good enough to write on",
    ),
    WF_024("TTRP-WF-024", "hand the workflow only what its write may depend on, by its own `llm:` and by this one's"),
    WF_025(
        "TTRP-WF-025",
        "let the workflow that holds the write depend on the template itself, so that its own text asks for the approval",
    ),
    WF_026("TTRP-WF-026", "make sure that every user who may ask for it has the right to the write"),
    WF_027("TTRP-WF-027", "name a workflow or a recipe that a document of this project writes"),
    WF_028("TTRP-WF-028", "write `{ timeout: 30 seconds, retry: 2 }` after a `call`, or one of the two"),
    WF_029(
        "TTRP-WF-029",
        "read the set where its step has certainly run: put the two in one branch, or the step before the branch",
    ),
    WF_030(
        "TTRP-WF-030",
        "ask `is not null` before the step, or give a value for that case: `let x := coalesce(…, …)`",
    ),
    WF_031("TTRP-WF-031", "let a deployment of this workflow run as `identity.<n>` or as `author`"),
    WF_032(
        "TTRP-WF-032",
        "compare it with `unknown` alone, or let a recipe ask the call and its rule set read the template's name",
    ),

    // ---- golden cases of recipes, workflows and LLM calls, `tests/*.yaml` with `piece:` ----
    CASE_001(
        "TTRP-CASE-001",
        "a case file is `piece: { kind: …, name: … }` and `cases:`, each case what the service answered for a run, with a name",
    ),
    CASE_002(
        "TTRP-CASE-002",
        "name a piece of this project, and put the file into `tests/` beside the text that defines it",
    ),
    CASE_003(
        "TTRP-CASE-003",
        "write the path of the step, as `per_block[0]/released/release`: rounds are counted from 0, a branch is not written",
    ),
    CASE_004(
        "TTRP-CASE-004",
        "write how the write ended: `Returned`, `Refused`, `NotSent`, `NoAnswer` or `TargetError`, with the fields it has",
    ),
    CASE_005("TTRP-CASE-005", "write the columns, the parameters and the items as the model has them"),
    CASE_006("TTRP-CASE-006", "give one of the files another name: a bundle holds both in one folder"),
    CASE_007("TTRP-CASE-007", "look whether the case still shows what it was made for, and take a new one if not"),
    CN_001(
        "TTRP-CN-001",
        "a conceptual-model form (`exists … involving …`, `count(<Concept> involving …)`, `this`, `in <call>`, " +
            "`at_or_before` / `before` / `contains` / `ended_before` / `overlaps`) belongs in a cn " +
            "`definition:` — in a TTR-P program write the join, the filter or the comparison it stands for",
    ),
    ;

    companion object {
        /** The `TTRP-CUT-nnn` id of a removed construct (D-142). */
        fun of(cut: Cut): TtrpDiagnosticId = entries.single { it.id == "TTRP-${cut.ref}" }

        /** Guards against id-string collisions across the catalogue (Stage 1.3 DONE bar). */
        fun assertNoDuplicateIds() {
            val dupes = entries.groupBy { it.id }.filterValues { it.size > 1 }.keys
            require(dupes.isEmpty()) { "duplicate TtrpDiagnosticId id-strings: $dupes" }
        }
    }
}

enum class Severity { ERROR, WARNING, INFO }

data class TtrpDiagnostic(
    val id: TtrpDiagnosticId,
    val severity: Severity,
    val message: String,
    val location: SourceLocation,
    val suggestedAlternative: String? = id.suggestedAlternative,
) {
    /** One-line render: `FILE:LINE:COL <ID> <message>` (CLI/T1.3.7 format). */
    fun render(): String = "${location.file}:${location.line}:${location.column} ${id.id} $message"
}
