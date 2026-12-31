# Workflows

A **workflow** says what happens around a decision: what is read first, which recipe decides, what is written on its route,
and what the caller is told. It is a list of steps that run in the order they are written.

```ttrp
uses world "hartland.worlds.hero"
import hartland.*
import hartland.automation.*

def schema block_request { order: int, block: int }

workflow release_blocked_order {
    request: block_request
    result:  release_answer
    llm:     closed_static_list

    block := call read_order_block(block_id: request.block)

    by_type := switch block.block_type {
        case "comment": { comment := decide release_comment_block(block_id: request.block) }
        case "stock":   { stock   := decide release_stock_block(block_id: request.block) }
    }
    let route  := coalesce(comment.route, stock.route)
    let reason := coalesce(comment.because, stock.because)

    if route = "release" {
        release := call release_order_block(block_id: request.block)
    }

    answer := do format_release(route: route, because: reason, effect: release.effect, reason: release.reason)
    return { outcome: answer.outcome, message: answer.message }
}
```

A workflow is a block of a `.ttrp` document (TTR-P 0.11). Its document holds workflows, their schemas, its imports and its
`uses world`, and nothing else. A workflow's name is its own in the whole project.

> **Status.** `ttrp check` checks workflows and `ttrp build` writes their bundles, each with the process that runs the workflow.

## The head

| you write | it means |
|---|---|
| `request: <schema>` | what the caller gives; a step reads a field as `request.<field>` |
| `result: <schema>` | what the caller gets; every `return` gives its columns |
| `llm: closed_static_list` | a write may depend on an LLM's answer when it is an item of a closed list; also what holds without the line |
| `llm: closed_list_with_params` | it may also depend on a template and its parameters, and such a write waits for an approval |

A schema is a `def schema` of the document or of the model that the document's imports bring in.

## The steps

| step | what it does |
|---|---|
| `x := call <operation>(<parameter>: <reference>, …)` | calls a [`def operation`](19-automation.md) |
| `x := decide <recipe>(<key>: <reference>, …)` | asks a [recipe](18-recipes.md) for its verdict |
| `x := do <workflow>(<field>: <reference>, …)` | runs another workflow of the project and waits for its result |
| `let x := <expression>` | computes one value |
| `if <condition> { … } else if … { … } else { … }` | runs one branch |
| `switch <value> { case <constant>: { … } … else: { … } }` | runs the branch of the value, or none |
| `for each <item> in <set> { … }` | runs its steps once for each row, one after another |
| `return { <column>: <reference>, … }` | ends the run with a result |
| `fail "<message>"` | ends the run as failed |

**A call may have its own time-out and retry**, both or one of them, in braces after its arguments. Each is written as a
`def operation` writes it, and replaces the operation's:

```ttrp
release := call release_order_block(block_id: request.block) { timeout: 30 seconds, retry: 2 }
```

`retry` is `none` or a number of sends. A write whose operation has no `idempotency` is sent once, so its `call` takes no
number (`TTRP-WF-028`). A `decide` and a `do` have no such values.

A name is written once, in the whole workflow. An `if`, a `switch` and a `for each` may have a name too
(`by_type := switch …`); without one the compiler makes it: `if_1`, `switch_1`, `for_each_1`. `request` and every name that begins
with `ttr` are taken. A step's name holds no `__`. A step's name and a workflow's name have at most 64 characters, each of which
an id in XML may hold: `é` and `ř`, but not `×`, `÷` or `ș`.

**An argument is a reference**, never an expression: a field of the request, an output of an earlier step, or the item of the
loop. Give a computed value a name with `let` first. The parameter that takes the idempotency key of a write, and the
one that takes the address to report to, are filled in by the service, so a `call` does not give them.

**Every way through the workflow ends** in one `return` or `fail`. A `return` never stands inside a loop, for all rounds run. There is no `while`.

## What a step answers

| step | outputs |
|---|---|
| a read (`call`) | the columns of the operation's `response` |
| a write (`call`) | the columns of its `response`, and `effect`, `refusedBy` and `reason` |
| `decide` | the key, `route`, `because` and the values its routes set |
| `do` | the columns of the other workflow's `result` |
| `let` | its value, read by the bare name |

An operation of the kind `query` or `golem`, and one of the kind `llm` whose call returns `rows`, answers a **set**. A golem
whose operation has no `response` answers one row with its words, in the column `text`. A `decide`
without its key, or of a recipe with `mode: all`, answers a set too. The bare name of such a step is its set: loop over it,
or summarise it with `count(blocks)`, `exists(blocks)`, `sum(blocks.amount)` and the other
[summaries of rule sets](21-rule-sets.md). `<step>.<column>` is the value of its one row. With no row it is a missing value,
and with several rows the step that reads it fails.

**A step that did not run gives missing values.** That is how the example picks the one verdict it has: `coalesce` over the
steps of all branches. A branch cannot read a step of another branch, and nothing outside a loop reads a step inside it.
Read the data again after the loop instead.

**A set is read only where its step has certainly run.** A step that did not run returned no set, which is something else than
an empty one. So a summary, a `for each` and a set given to a recipe name a step of the same block that stands before
them, or of a block around it, and never one of an `if` or a `switch` that may not have run it (`TTRP-WF-029`). Put the two into one
branch, or read the set before the branch. `<step>.<column>` may be read anywhere, without `the( … )` around it.

**A value that may be missing** and is given where one is required is a warning (`TTRP-WF-030`): an optional column, the
one value of a set, every output of a write but its `effect`, an output of a step that may not have run, and what `let` computes from
them. A write that was refused, or whose outcome is not known, answers no column of its `response`. The warning goes away when the step stands in `if <reference> is not null { … }`, after `if <reference> is null { fail "…" }`, in a
`case` of a `switch` on the reference, after such a `switch` whose `else` ends the run, or
when a `let` gives a value for that case: `let remark := coalesce(block.remark, "none")`. The columns of a write's `response` are also there
where the condition is that it was done: in `if release.effect = "done_confirmed" { … }` or in that `case` of a `switch` on the `effect`.

A `return` warns only of what a write answers. Of anything else that may be missing it says nothing.

Expressions are those of [rule sets](21-rule-sets.md), with the same meaning.

A step whose call answers a [template](19-automation.md#llm-calls-and-their-lists) holds the whole answer as one text,
`{"template":"new_date","params":{"day":"2026-05-04"}}`, or `unknown`. So `if typed.reply = "new_date"` would never be true, and
the build refuses it (`TTRP-WF-032`), in an `if`, a `switch`, a `let` and any other expression, also through a `let` or out of a
`do`. `if typed.reply = "unknown"` is right. To decide by the template's name, let a [recipe](18-recipes.md#an-llm-call-as-a-context)
ask the call: the column of its rule set holds the name. The build cannot know what a caller hands over: a workflow that compares
`request.x` is not refused when another one hands a template to it, nor is a rule set that is handed a set of such answers. It says
nothing either once a function such as `substring` has read the text.

## What a write may depend on

The compiler follows every answer of an LLM through the steps. A write depends on its arguments, on the condition of each `if` and
`switch` around it, on the set of each loop around it, and on the condition of every earlier branch that can end the run.

| the answer is | a write that depends on it |
|---|---|
| free text | is an error |
| a template or its parameters | needs `llm: closed_list_with_params` and waits for an approval |
| an item of a closed list | is allowed; when a recipe read it, the recipe must say `write_may_follow_typing: true` |

The answer of a golem counts as free text. What an `llm` operation answers is what its `def llm_call` declares, whatever it was asked with,
together with the conditions and loops the step stands in. So free text, a customer's remark or the words of a golem, may be an
argument of an `llm` step, and a write may follow the item of a closed list that the step picks. The same holds for a template: a
write that follows such an item asks for no approval, also when a template went into the step, and a workflow that hands a template to
that write through a `do` is refused (`TTRP-WF-025`). A write that takes the template itself still waits for an approval.

A `do` changes nothing here: the workflow it runs is checked again with what this one hands to it. Its write must be allowed by its own `llm:` and by that of every workflow that runs it, and what it returns
keeps its class.

## Who runs it

A workflow says nothing about identities. A deployment in the world runs it and a grant allows it, both by name; see
[Automation](19-automation.md). In a project with a `modeler.toml`, a deployment or a grant of a workflow that no document writes
is an error (`TTRP-WF-027`), and so is one of a recipe that no document writes.

## The bundle

`ttrp build` writes a folder for the workflow of a document that holds one: `manifest.json` of `schemaVersion: 5`,
`kind: workflow`. The schema is `schemas/bundle-manifest-v5.schema.json` in `org.tatrman:ttrp-emit`.

- `fingerprints` covers the workflow's text and the operations it calls. A recipe or a workflow it names has its own
  fingerprint, in `uses`.
- The fingerprint of an operation covers its properties and what it names: the text and the parameters of its query with
  [what that reads](18-recipes.md#what-a-fingerprint-covers), the columns of its schemas, and the operation under `status:` with
  what that one names. It does not cover a `description:` or a `label:`, nor an LLM call, which has a fingerprint of its own. A
  connection, a client and an agent are covered by their names.
- `tests` names the workflow's [golden cases](23-projects.md#golden-cases-of-recipes-workflows-and-llm-calls) and the golden sets of the LLM calls that its steps ask.
- `workflow.steps` holds each step with its references. An expression is stored as SQL with its named inputs.
- A `call` has the `timeout` and the `retry` that hold for it: its own, or else its operation's. The `out` of a `call` and of a
  `decide` is `{ schema, set }`, and `set` is true when the step may answer several rows.
- What a workflow is asked and what a step answers are written as JSON Schema. A `decimal` has its digits beside the type,
  `{ "type": "number", "precision": 12, "scale": 2 }`: `precision` in all, `scale` after the point, 19 and 2 when the text
  names none. A `let` that hands a decimal on, picks one of several of the same type (`max`, `coalesce`, `case`) or changes
  only its sign keeps that decimal's digits; any other decimal of a `let` has 38 and its scale. A `number` without the two keys is a `float`.
- `workflow.bpmn` names the process file, `bpmn/<workflow>.bpmn`, with its checksum, its form (`binding: 1`) and its `processKey`.

## The process

The process file is BPMN for the engine inside the automation service. It is made for that service, not for a modeler: it has
the names of the steps, their order and their branches, and no value, no SQL and no diagram. The service takes everything else
from the manifest.

- **A step** is a task, and a gateway after it leads to the next step, or to the end of the run when the step failed.
- **An `if` or a `switch`** is a task that computes the value; the gateway after it leads to the branch.
- **A `for each`** calls a process of its own, once for each row and one after another. That process is in the same file, and the
  loop's step has its key as `bodyProcessKey`.
- **A `do`** calls the process of the other workflow. The file does not name it: the service reads its `processKey` from the
  step in the manifest. So a change of the other workflow changes no file but its own.
- **A call of an operation with `mode: async`** sends the request and then waits for the completion, without holding a thread.
- **The deadline** is one timer on all steps. It ends the run wherever it is, with every workflow the run started.
- **Each `return` and each `fail`** is an end of its own: `ttr_return_1`, `ttr_fail_1` and so on, in the order of the text. Its
  entry in the manifest has this as its `id`.

The process key is `wf_<workflow>_` and twelve digits, which are computed from the file. So one key always means one file, and
a change that leaves the file as it was, such as another message of a `fail`, keeps the key. A key has at most 255 characters.

## Diagnostics

Every finding is an error, except the warnings `TTRP-WF-026`, `TTRP-WF-030` and `TTRP-WF-031`. An expression reports the findings of rule sets (`TTRP-RUL-…`).

| id | what is wrong |
|---|---|
| `TTRP-WF-001` | another workflow has the name, or the document holds something else |
| `TTRP-WF-002` | `request` or `result` is missing, unknown or written twice, or `llm:` is no choice |
| `TTRP-WF-003` | a name is written twice, or is one the compiler makes |
| `TTRP-WF-004` | the name is taken, holds `__` or a sign that no id in XML holds, or has more than 64 characters |
| `TTRP-WF-005` | there is no such operation, or what it names is missing or cannot be read |
| `TTRP-RES-005` | an entity in the saved query of an operation, after `from` or `join`, that nobody has bound, or whose [binding](08-mapping.md) names no table, view, query or column of the model |
| `TTRP-WF-006` | there is no such recipe, it is written twice, or it does not pass its own checks |
| `TTRP-WF-007` | there is no such workflow, it does not pass its own checks, its document has an error, or two documents write it. An error inside another workflow of that document does not count |
| `TTRP-WF-008` | an argument is missing, unknown, written twice or the service's own |
| `TTRP-WF-009` | an argument is no reference |
| `TTRP-WF-010` | a value has another type than the one declared |
| `TTRP-WF-011` | nothing has that name |
| `TTRP-WF-012` | a step of another branch is read |
| `TTRP-WF-013` | a step is read before it, or by itself |
| `TTRP-WF-014` | a loop, its item or a step inside it is read from outside |
| `TTRP-WF-015` | a `while` |
| `TTRP-WF-016` | a loop over something that is no set |
| `TTRP-WF-017` | a set or a row where one value belongs |
| `TTRP-WF-018` | a way through the workflow does not end, a step can never run, or a loop holds a `return` |
| `TTRP-WF-019` | a `case` is no constant, has another type or is written twice |
| `TTRP-WF-020` | workflows run each other in a circle |
| `TTRP-WF-021` | a write depends on free text |
| `TTRP-WF-022` | a write depends on a template, and `llm:` does not allow it |
| `TTRP-WF-023` | a write depends on an LLM's typing through a recipe that does not allow it |
| `TTRP-WF-024` | a write inside a `do` depends on what this workflow hands over, and one of the two does not allow it |
| `TTRP-WF-025` | a write inside a `do` would need an approval that its own workflow does not ask for |
| `TTRP-WF-026` | warning: a deployment on behalf of a user runs a workflow that writes |
| `TTRP-WF-027` | a deployment or a grant names a workflow or a recipe that no document writes |
| `TTRP-WF-028` | a `timeout` or a `retry` is no such value, or this step cannot have it |
| `TTRP-WF-029` | a set is read as a whole, and its step may not have run |
| `TTRP-WF-030` | warning: a value that may be missing is given where one is required |
| `TTRP-WF-031` | warning: a deployment as the caller or on behalf of a user runs a workflow that asks an agent |
| `TTRP-WF-032` | the answer of a template is compared with a text that it never is, such as a template's name |
| `TTRP-EXP-007` | a text in a `case`, or one that a condition compares with, has a blank at its end; the service reads every text without such blanks |
