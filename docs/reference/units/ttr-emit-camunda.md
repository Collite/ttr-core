# ttr-emit-camunda

The process of a workflow as a BPMN file. The module registers one `TtrEmitPlugin` target through
`META-INF/services/org.tatrman.ttrp.emit.spi.TtrEmitPlugin`:

| Target | Plugin | Renders |
|---|---|---|
| `workflow_engine` | `WorkflowEnginePlugin` | The process of a workflow, which the automation service runs: `bpmn/<workflow>.bpmn` of its bundle |

`workflow_engine` is no executor of a world: the bundle's reader runs the process.

## Build and test

```sh
./gradlew :packages:kotlin:ttr-emit-camunda:test
```

`EmbeddedEngineSpec` runs generated processes on CIB seven 3.0.0 with stand-ins for the service's beans
(`src/test/resources/workflow-engine.groovy`). `WorkflowProcessSpec` compares the files with the reviewed ones in
`src/test/resources/goldens/workflow/` and reads the binding in them; rewrite them with `-DupdateGolden=true`.

## The process of a workflow

What a workflow's process is for a reader is in the manual, [chapter 22](../../manual/en/22-workflows.md). The file and the
service that runs it agree on this, `binding: 1`:

| The file uses | For |
|---|---|
| `${ttrStep}` | The delegate of every task; it finds the step by the process key and the activity id |
| `${ttrRuns.done(execution)}`, `${ttrRuns.end(execution, '<kind>', '<step>')}` | The ends of a process; the kind is `step`, `deadline`, or `fail` with the id of its end event in the place of the step |
| `${ttrRuns.called(execution)}` | The key of the process a `do` runs |
| `${ttrSets.of(execution)}` | One entry for each round of a loop |
| `${ttrRound}` | The variable mapping of a loop's rounds and of a `do` |
| `ttr_<step>_outcome` | `ok`, `failed`, `end` (the run is over, and not failed) or `wait` |
| `ttr_<step>_branch` | The name of the branch an `if` or a `switch` takes |
| `ttr_deadline`, `ttr_item` | The rest of the deadline as an ISO-8601 duration; the place of a round in its set |
| message `ttr_done` | The completion of a call that waits at `<step>__wait`; `<step>__done` then takes the outcome |

The business key of every process of a run is the run's id. A change of anything the file and the service agree on is a new
binding. The digits of a process key are the start of a SHA-256 over the file with twelve zeros in their place
(`WorkflowProcess` in `ttrp-emit`), so one key never names two files.
