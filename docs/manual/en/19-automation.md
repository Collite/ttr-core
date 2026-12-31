# Automation

[Recipes](18-recipes.md) decide; the **automation model** says what a decision may *do*, who may run it, and where it
runs. It is TTR-M, reviewed like the rest of the model: a parameter value, an action or a grant changes by a pull request.

Two places hold it:

| where | what |
|---|---|
| a `model automation` file (e.g. `hartland/automation/automation.ttrm`) | `def parameter` · `def action` · `def operation` · `def llm_call` · `def closed_list` · `def template_list` · `def role` · `def approval` · `def schema` |
| the world (`model world`, inside `def world <name> { … }`) | `def identity` · `def client` · `def grant` · `def deployment` — the parts that differ per environment |

The flow around a decision — waiting, asking a person, scheduling, sending — is a process in the process engine
(BPMN), not part of this model. See [Removed in grammar 0.23](#removed-in-grammar-023) and
[Removed in grammar 0.22](#removed-in-grammar-022).

## Parameters

```ttrm
package hartland.automation
model automation

def parameter tolerance {
    type: { type: decimal, length: 12, precision: 2 },
    value: 0.01,
    label: { en: "Price tolerance", cs: "Cenová tolerance" }
}
def parameter settlement { type: working_days, value: 5 }
```

A recipe lists the parameters it uses (`parameters: [tolerance]`) and reads them as `:tolerance`. Types: `decimal`,
`int`, `text`, `date`, `days`, `working_days`, `bool`, in small letters. Any other word is an error, `bigint`, `integer`
and `timestamp` too, and so is a parameter without a type or without a value: `ttr/automation-invalid-value` or
`ttr/automation-missing-property` at its definition. A recipe that is built alone does not read the errors of the model;
there it is `TTRP-REC-021`, where the recipe lists the parameter.

A recipe and a deployment name a parameter without its package. If several packages that a recipe imports define the
parameter, the recipe is refused where it lists it (`TTRP-REC-021`); if several packages of the project define one that a
`review:` names, that is `ttr/automation-invalid-value` in the world. The message names the packages.

The digits of a `decimal` stand in `length` and `precision`, as above; `decimal(12,2)` does not load. Give it its scale,
the `precision`, when a [rule set](21-rule-sets.md) takes it. A rule set never rounds
what it is given: a decimal parameter without a scale, or a value with more digits after the point than the scale, is an
error (`TTRP-REC-103`).

## Actions

No recipe can name an action since TTR-P 0.9 (`TTRP-CUT-024`): declare an [operation](#operations) and call it from a
workflow. The definition still loads, for the bundles that older toolchains wrote.

An action is what a route could trigger — its columns (the wiring fills them), how it changes the model, and how each
target performs it:

```ttrm
def action hold {
    columns:    [def column order { type: order.order_number }, def column department { type: text }]
    set:        order.held_for = department
    transition: order.state -> held { from: placed }
    sinks:      { native: transition, n8n: door, camunda: door }
    approval:   none
    dry_run:    { en: "would hold order {order} for {department}" }
}
```

- `transition: <entity>.<attribute> -> <state> { from: [...] }` — a state change, checked against the attribute's
  `states:`; `-> {to}` takes the state from an action column.
- `set: <entity>.<attribute> = <column>` — a plain write.
- `sinks:` — per target: `native` (`transition`, `writer`, `obligation` — what the Server writes), or a node or task name
  for another target, or `door`. An action without a `native` sink is an action row the engine acts on.
- `approval: none | required`, `deliverable: true`, `due: 2 working_days` — data on the action row (a required approval
  is a user task of the engine, `due` its deadline).
- Column types: a model attribute (`order.order_number`), `text`, `int`, `decimal`, `date`, and `rows` (context rows),
  `role`, `action`.

## Roles and approvals

```ttrm
def role sales        { resolve: keycloak_group "hartland-sales" }
def approval values   { by: role.process_owner, quorum: 1 }
```

An approval says who approves a change of one kind: `recipe`, `values`, `deployment`, `workflow`, `rule_set`, `context`,
`llm_call` or `personal`. `quorum` is the number of approvers.

## Operations

An operation is one thing a workflow may call: a database procedure, a query of the model, a golem, a language model or
an HTTP endpoint. Its `request` and `response` name a `def schema`.

```ttrm
def operation release_order_block {
    kind: procedure,
    connection: hartland_erp,
    procedure: "erp.release_order_block",
    write: true,
    request: release_block_in,
    response: release_block_out,
    idempotency: action_id,
    code: result_code,
    returns: { 0: done, 1: refused "the block is already released", 2: refused "no such block" },
    timeout: 30 seconds
}
def operation read_order_block { kind: query, write: false, request: block_key, response: block_type, query: order_block_type }
```

| property | for `kind` | meaning |
|---|---|---|
| `write` | all | whether it writes; `query`, `golem` and `llm` are reads |
| `request`, `response` | all | the `def schema` of the parameters and of the answer; a `golem` without `response` answers its words, one row with the column `text` |
| `agent`, `question` | `golem` | the agent that is asked, and the question: a text with `{name}` slots, each a column of `request` |
| `timeout`, `retry` | all | defaults of a call; `retry` is `none` or a number of sends |
| `connection`, `procedure` | `procedure` | the database, and the procedure's name in exactly two parts, `<schema>.<name>` |
| `code` | `procedure` | where the return code is read: `return`, or the name of an output parameter |
| `on_error` | `procedure` | what a database error means: `not_confirmed` (the default) or `refused` |
| `method`, `url`, `headers`, `body`, `credential` | `http` | the request |
| `idempotency` | `procedure`, `http` | `none`, or the parameter (for `http` also a header) that takes the key of a write |
| `returns` | `procedure`, `http` | each code: `done` or `refused "<reason>"` |
| `mode` | `procedure`, `http` | `sync` (the default) or `async` |
| `query` | `query` | a `def query` of the model |
| `llm_call` | `llm` | a `def llm_call` |

With `mode: async` the target only accepts the request. `accepted` lists the codes that say so, `reference` names the
field with the target's own reference, and `completion` says how the outcome comes: `callback` (with `completion_token`
and, if you want, `completion_client`) or `poll` (with `status`, a read operation, and `poll_every`).
`completion_timeout` limits the wait.

These names are looked up (`ttr/automation-unknown-column`). `idempotency` and `completion_token` name a column of `request`;
`code`, unless it is `return`, and `reference` name a column of `response`. Every slot of a `question` is a column of `request`. Every parameter of the LLM call of an `llm` operation
is a column of its `request`. For `http`, a name of `idempotency` or `completion_token` in quotes is a header and is not looked up.

A golem is asked in its own words, and nothing else of the request is sent:

```ttrm
def operation ask_shop {
    kind: golem,
    request: block_key,
    agent: "shop",
    question: "What is noted about block {block_id}?"
}
```

Without `agent` or `question` the service refuses a workflow that calls the operation. That is a warning
(`ttr/automation-golem-incomplete`), not an error. The service asks an agent only in a run as an identity or as the author, see
`TTRP-WF-031` in [Workflows](22-workflows.md).

## LLM calls and their lists

An LLM call is a prompt with typed parameters and typed answers. A field of the answer is an item of a **closed list**,
an item of a **template list** with that template's parameters, or `free_text`:

```ttrm
def llm_call order_remark_type {
    model: "typing-small",
    prompt: "What does the customer ask for? {remark}",
    params: { remark: text },
    returns: { remark_type: closed_list.order_remark_types },
    timeout: 20 seconds,
    retry: 2
}
def closed_list order_remark_types {
    items: { hold: { description: "asks to wait with the order" }, no_request: { description: "asks for nothing" } }
}
def template_list replies {
    items: { new_date: { description: "offers a delivery date", params: { day: date } } }
}
```

The prompt reads only its own parameters: each `{name}` is one of `params`. `text` is no answer; write `free_text`.

A parameter of a template is `int`, `decimal`, `date`, `timestamp` or `bool`. It is no `text`, because a text that an LLM fills
in is free text, and no `closed_list.<name>`: write a template for each item, or give the answer a field of its own with that
list.

Write `returns: rows { … }` when the answer is several rows. Every item is written out in the model. `unknown` is always
a member of a closed list, so it is never written. The call's fingerprint covers the model, the prompt, the parameters,
the answer and every item of every list it names: a changed description is a changed call. Texts with the answers you expect are the
call's [golden set](23-projects.md#golden-cases-of-recipes-workflows-and-llm-calls).

## The world: identities, grants, deployments

```ttrm
package hartland.worlds
model world

def world demo {
    def identity automation_decider { principal: "svc-hartland-automation", credential: TTR_CONN_AUTOMATION_DECIDER }
    def executor engine { extends: process_engine, url: "http://process-engine.process-engine.svc/engine-rest",
                          egress_url: "http://process-engine-egress.process-engine.svc/automation", connection: engine_bp_dsk }
    def executor n8n    { extends: n8n_l1, url: "https://n8n.hartland.example", connection: n8n_hartland }

    def client order_desk {
        keycloak_client: "order-desk", delivery: callback, callback_format: camunda7_message,
        callback_addresses: ["https://process-engine.hartland.example/engine-rest"],
        callback_message: "ttr_result", correlate_by: process_instance, user_roles: [role.ops]
    }

    def grant { who: role.ops, workflow: release_blocked_order, as: identity.automation_decider }

    def deployment release_blocked_order { workflow: release_blocked_order, run_as: identity.automation_decider,
                                           user: gates_writes, deadline: 10 minutes, review: { release: released_sample } }
}
```

- **Identity** — a service principal; its credential is an environment variable (`TTR_CONN_<NAME>` holding
  `<client id>:<secret>`), never a value in the model.
- **Client** — a program that starts runs, known by its `keycloak_client`. `delivery` is `poll` or `callback`; a callback
  goes only to an address under one of `callback_addresses`, as a `webhook` or a `camunda7_message`
  (`callback_message` and `correlate_by` belong to the message). `may_impersonate` (default `false`) lets it act on
  behalf of a user, and a user needs one of `user_roles` to use it. A client that may act for users and names no
  `user_roles` is a warning (`ttr/automation-no-user-admitted`): no user can use it.
- **Grant** — `who` (a role, a user, an identity or `*`) may run a `workflow:` or a `recipe:` (a name or `*`) **as** one
  of the four values of a deployment's `run_as`: `identity.<n>`, `on_behalf_of`, `caller` or `author`. Unnamed; a grant is
  its triple.
- **Deployment** — a workflow and how it runs: `run_as: identity.<n> | on_behalf_of | caller | author`. With `recipe:` in the
  place of `workflow:` it deploys a recipe that is asked for by itself; it has one of the two. `user` and `dry_run` do nothing
  beside `recipe:`, because a recipe writes nothing, and are a warning (`ttr/automation-misplaced-property`). `user: gates_writes`
  goes only with a named identity: the writes also need the right of the user the run is for. `deadline` limits the
  run, `review` names for a route the parameter with its sample rate (0 to 1), and `target` need not be written.
  A route under `review` is one that the recipe can decide, or one of the recipes that the workflow asks, also in a loop
  and in the workflows that it runs with `do`. Any other is an error (`ttr/automation-unknown-reference`) that lists the
  routes there are. The check and the build of a whole project say it, not those of one document.
- **Executor types** are names: `process_engine`, `n8n_l1`, `camunda_7`, `camunda_8`, `python_client`,
  `python_offline`, `sql_job` — `extends: n8n_l1`. `process_engine` is the estate's BPMN engine (D-145): `url:` is its
  REST base (`…/engine-rest`), `egress_url:` the run API as the engine's HTTP steps reach it (the egress adds the
  bearer, D-158). The `native` type is retired: an executor that still `extends: native` is refused `TTRP-TGT-006`.
  The names stay valid in a world, and this toolchain emits nothing for them.

## States on attributes

Any entity attribute may declare its lifecycle; actions' transitions are checked against it:

```ttrm
def attribute state { type: text, states: [placed, held, released, cancelled],
                      transitions: { placed: [held, released, cancelled], held: [released, cancelled] } }
```

Without `transitions:` any state may follow any other; a transition to the same state is always allowed and silent.

## What the toolchain ships

Projects that use automation get three entities without writing them — `obligation` (an expected follow-up, written by
an `expect`-style action and fulfilled by a later run), `state_history` (one row per state change an action wrote) and
`approvals` — in the stock package `automation`. A recipe reads them like any entity (`er.entity.obligation`).

The values in these objects are checked by the validator (`ttr/automation-*`, `ttr/states-*` diagnostics): required
properties, enumerated values, which property belongs to which kind of operation, references (an operation's schemas,
their columns and its query, the lists of an LLM call, a grant's identity), duration units, and duplicate grants. A
[workflow](22-workflows.md) is written in a `.ttrp` document, so a validator that reads model files only takes it by its name
(`ttr/automation-workflow-by-name`, an information). The `ttrp` commands read the whole project, and there a deployment or a
grant of a workflow or of a recipe that no document writes is an error: `ttr/automation-unknown-reference` in a check of
the whole [project](23-projects.md), `TTRP-WF-027` in the editor and in a check of one document.

## Removed in grammar 0.23

A workflow and the operations it calls replace programs and services. These constructs still parse, so a tool can name
them, and both checkers refuse them:

| id | removed | write |
|---|---|---|
| `TTRP-CUT-017` | `def service` | `def operation`, which a workflow calls |
| `TTRP-CUT-018` | a recipe's `call` island | a workflow's `call` of a `def operation` |
| `TTRP-CUT-019` | `def program` | a workflow, which a deployment runs |
| `TTRP-CUT-020` | a deployment's `program:` | `workflow:` |
| `TTRP-CUT-021` | a deployment's `startable_by:` | a grant |
| `TTRP-CUT-022` | a deployment's `debug:` | a dry run (`dry_run: true`) |
| `TTRP-CUT-023` | a grant's `program:` | `workflow:` or `recipe:` |
| `TTRP-CUT-024` | a recipe's `actions { … }` (TTR-P 0.9) | nothing: a recipe ends with its decision, and a workflow calls an operation on the route |
| `TTRP-CUT-025` | a recipe's `turn` island (TTR-P 0.9) | a workflow's `call` of a `def operation` that asks the golem |
| `TTRP-CUT-026` | `def approval program` | `def approval workflow` |

**There are no exports any more.** `ttrp emit` and the exporters for n8n, Camunda and Python are gone. A workflow's
[bundle](22-workflows.md#the-bundle) holds its process, and the automation service runs it.

## Removed in grammar 0.22

The process engine in the estate (BPMN) owns the flow around a decision (D-142); the automation model keeps the
decision layer. These constructs were removed on 2026-11-01. They still parse and are refused with
their own diagnostic — `ttr/automation-removed` from the validator, `TTRP-CUT-nnn` from `ttrp build` — naming what
models them now:

| id | removed | model it as |
|---|---|---|
| `TTRP-CUT-001` | `def process` (`def step`, `after:`) | a BPMN process: a service task per step calling the run API; a wait is a message catch with a timer boundary event |
| `TTRP-CUT-002` | a deployment's `process:` | deploy a workflow; the BPMN process calls it |
| `TTRP-CUT-003` | a deployment's `trigger:` | a BPMN timer start event |
| `TTRP-CUT-004` | `target: native` | an executor of the world — the estate's engine is `def executor engine { extends: process_engine, … }` |
| `TTRP-CUT-005` | a deployment's `connectors:` | the engine's tasks call the connectors |
| `TTRP-CUT-006` | a program's `deliver:` and digests | a BPMN send task; the Server renders a digest on request |
| `TTRP-CUT-007` | a program's `schedule:` | a BPMN timer start event |
| `TTRP-CUT-008` | a program's `ask_due:` | the BPMN user task's due date with a timer boundary event |
| `TTRP-CUT-009` / `-010` | `port: event`, a program's `event:` schema | `port: key` — the engine's message carries the key |
| `TTRP-CUT-011…014` | the native sinks `deliver`, `task`, `start`, `emit` | a send task, a user task (`approval: required`), a call activity, a message — acting on the action row |
| `TTRP-CUT-015` | `on_due:` (on an action or in a wiring) | a timer boundary event on the BPMN user task |
| `TTRP-CUT-016` | a role's `delivery:` | the BPMN send task addresses the role's members |

## Attributes for the engine

`def action.by: role.<name>` names the group that approves an action. It is required when `approval: required`, and the role
must have a `def role`: a missing, malformed or unknown one is `TTRP-ACT-001`.

`def action.due: 2 working_days` is the due date of the approval: a whole, non-negative amount of `seconds`, `minutes`,
`hours`, `days`, `working_days`, `weeks` or `months`. Another value is `TTRP-ACT-003`.

`def executor.egress_url: "http://process-engine-egress/automation"` declares the address at which an engine's steps reach
the run API. It must be a string (`TTRP-ACT-004`).
