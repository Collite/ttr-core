# ttr-emit-camunda

Automation recipe exporters for process engines. The module registers three `TtrEmitPlugin` targets through
`META-INF/services/org.tatrman.ttrp.emit.spi.TtrEmitPlugin`:

| Target | Plugin | Renders |
|---|---|---|
| `process_engine` | `ProcessEngineEmitPlugin` | Camunda 7 BPMN and element templates whose HTTP connectors call the executor's `egress_url` |
| `camunda_7` | `Camunda7EmitPlugin` | Customer Camunda 7 export, with its own connector bindings |
| `camunda_8` | `Camunda8EmitPlugin` | Customer Camunda 8 export, with its own connector bindings |

Each target's executor-type manifest is in
[`src/main/resources/manifests/`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-emit-camunda/src/main/resources/manifests).
The automation language is in the manual, [chapter 19](../../manual/en/19-automation.md).

## Build and test

```sh
./gradlew :packages:kotlin:ttr-emit-camunda:test
```

`EmbeddedEngineSpec` deploys generated BPMN and applies the Hidden template scripts on isolated in-memory Camunda
7.24.0 and CIB seven 2.2.0 engines, with H2 and a local HTTP stub (the engine classpaths are Gradle configurations in
`build.gradle.kts`). It checks response and error handling, unclaimed completion, claimed answer identity and
row-local variables. The approval scenario runs the whole process against a stub that keeps each run's state: an
answer Open matches only a run that its close left `waiting`. It does not certify a deployed process-engine service.

## The engine object on an Open

Every `process_engine` Open carries an `engine` object:

| Field | Camunda source |
|---|---|
| `instanceId` | The running process instance ID |
| `businessKey` | The process business key |
| `deploymentId` | The running definition's deployment ID, read through the repository service |

The Open's top-level `deployment` names the Server deployment. Start the process with a nonblank business key; the
Server requires all three engine identifiers. Asynchronous Open retries reuse the saved body. The C7 element
template's Hidden payload uses the same engine fields and keeps `ttrInput.at` on keyed ports. A batch port stays
`{none: true}`. Query payloads and customer exports carry no engine object.

## Approvals

The engine target asks for an approval for an `approval: required` action whose rows the Server holds: one whose
native sink is `transition`, `writer` or `obligation` (for example `native: transition` with `process_engine: door`).
It never performs such an action directly. An approval action with another native sink, or none, has nothing held,
so nobody is asked; it is performed as usual.

The Server holds those rows when the run closes, and the run then waits for the answers. The engine asks after the
close, never inside the routes:

| Close response `status` | Result |
|---|---|
| `closed` (nothing held: a dry run, or no such action selected) | The evaluation ends; nobody is asked |
| `waiting` | For each route that wires such an action, each row whose key has the action selected gets the user task and its answer Open |
| Anything else | `run refused; inspect evidence` |

An approval task must be claimed before completion. Its completion listener captures `task.id` and `task.assignee`
in the row-local `ttrTaskId` and `ttrAnsweredBy`. The answer Open adds them as `engine.taskId` and
`engine.answeredBy`, with `idempotencyKey = ttrAnchor + ':answer:' + ttrTaskId` and `port.key` from the approved row.
Its subprocess saves the body and clock. The HTTP task has no `asyncBefore`, so it runs in the transaction that
completes the user task: a transient failure of the answer Open rolls back the completion, and the user completes
again. The Server accepts an asserted answer only from its configured engine client and verifies the task and
assignee against engine history. Customer exports and template program Opens assert no answer identity.

The answer Open is the row's one call to the Server, which decides the approved key and closes the answer run at that
Open. Its `port.key` is the row's key as a column-named object (`{order_number: 4711}`). The step's outputs set the
row-local `ttrAnswerRunId` (`runId`), `ttrAnswerStatus` (`status`) and `ttrAnswerDecision` (`answer.decision`, null
when absent). The row reads no route again, so the approval is never asked twice.

| Answer Open response | Result |
|---|---|
| 201, or 200 `replayed`, with `status: closed` and `answer.decision: commit` | Decided; the row continues |
| Any other 2xx (for example `status: waiting`, no decision) | `run refused; inspect evidence` |
| 409 (`answer-unmatched`, `*-stale`) and other 4xx except 408/429 (for example 403 `unverified-answer`) | `TTR_REFUSED`, then `run refused; inspect evidence` |
| 202 (the same idempotency key is still in flight) | The completion rolls back; completing again gets the decision as `200 replayed` |
| 5xx, 408, 429 | The completion rolls back; the user completes again |

A non-2xx refusal keeps the Server's status and body in `ttrRefusedReason`. A 2xx answer that does not commit leaves
`ttrRefusedReason` null; its `status` is in the history as the row-local `ttrAnswerStatus`. A refused answer is never
counted as decided.

## Keys on the wire

A Server key is always a column-named object. Every per-row `perform` body sends `keys: [{<key column>: value, …}]`
and every `outcome` body `key: {…}`, for a one-column key too: `{"keys":[{"order_number":4711}]}`, never `[4711]`.
The n8n exporter sends the same shape. The engine-local `ttrKey` (the approval user task, the mail worker's input)
stays the bare value for a one-column key.

## Engine compatibility

C7 HTTP scripts resolve `BpmnError` and Spin for Camunda 7 and CIB seven without relying on an execution binding in
connector output scripts. Both engines keep the `TTR_STALE` and `TTR_REFUSED` boundary error codes. Transient HTTP
failures stay exceptions, retried by failed jobs only on asynchronous tasks.
