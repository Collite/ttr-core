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

A workflow is a block of a `.ttrp` document (TTR-P 0.10). Its document holds workflows, their schemas, its imports and its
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

A name is written once, in the whole workflow. An `if`, a `switch` and a `for each` may have a name too
(`by_type := switch …`); without one the compiler makes it: `if_1`, `switch_1`, `for_each_1`. `request`, every name that begins
with `ttr` and every step name that holds `__` are taken.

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

An operation of the kind `query` or `golem`, and one of the kind `llm` whose call returns `rows`, answers a **set**. A `decide`
without its key, or of a recipe with `mode: all`, answers a set too. The bare name of such a step is its set: loop over it,
or summarise it with `count(blocks)`, `exists(blocks)`, `sum(blocks.amount)` and the other
[summaries of rule sets](21-rule-sets.md). `<step>.<column>` is the value of its one row. With no row it is a missing value,
and with several rows the step that reads it fails.

**A step that did not run gives missing values.** That is how the example picks the one verdict it has: `coalesce` over the
steps of all branches. A branch cannot read a step of another branch, and nothing outside a loop reads a step inside it.
Read the data again after the loop instead.

Expressions are those of [rule sets](21-rule-sets.md), with the same meaning.

## What a write may depend on

The compiler follows every answer of an LLM through the steps. A write depends on its arguments, on the condition of each `if` and
`switch` around it, on the set of each loop around it, and on the condition of every earlier branch that can end the run.

| the answer is | a write that depends on it |
|---|---|
| free text | is an error |
| a template or its parameters | needs `llm: closed_list_with_params` and waits for an approval |
| an item of a closed list | is allowed; when a recipe read it, the recipe must say `write_may_follow_typing: true` |

The answer of a golem counts as free text. A `do` changes nothing here: the workflow it runs is checked again with what this one
hands to it. Its write must be allowed by its own `llm:` and by that of every workflow that runs it, and what it returns
keeps its class.

## Who runs it

A workflow says nothing about identities. A deployment in the world runs it and a grant allows it, both by name; see
[Automation](19-automation.md). In a project with a `modeler.toml`, a deployment or a grant of a workflow that no document writes
is an error (`TTRP-WF-027`).

## The bundle

`ttrp build` writes a folder for the workflow of a document that holds one: `manifest.json` of `schemaVersion: 5`,
`kind: workflow`. The schema is `schemas/bundle-manifest-v5.schema.json` in `org.tatrman:ttrp-emit`.

- `fingerprints` covers the workflow's text and the operations it calls. A recipe or a workflow it names has its own
  fingerprint, in `uses`.
- `workflow.steps` holds each step with its references. An expression is stored as SQL with its named inputs.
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

Every finding is an error, except the warning `TTRP-WF-026`. An expression reports the findings of rule sets (`TTRP-RUL-…`).

| id | what is wrong |
|---|---|
| `TTRP-WF-001` | another workflow has the name, or the document holds something else |
| `TTRP-WF-002` | `request` or `result` is missing, unknown or written twice, or `llm:` is no choice |
| `TTRP-WF-003` | a name is written twice, or is one the compiler makes |
| `TTRP-WF-004` | the name is taken, holds `__`, or is too long for a process key |
| `TTRP-WF-005` | there is no such operation |
| `TTRP-WF-006` | there is no such recipe, or it does not pass its own checks |
| `TTRP-WF-007` | there is no such workflow, it does not pass its own checks, its document has an error, or two documents write it |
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
| `TTRP-WF-027` | a deployment or a grant names a workflow that no document writes |
