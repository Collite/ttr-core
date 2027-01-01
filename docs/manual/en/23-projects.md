# Projects

A **project** is the directory that holds a `modeler.toml`, with everything below it: the model and the documents, each a `.ttrp` or,
[in YAML](24-pieces-in-yaml.md), a `.ttrp.yaml`.
The commands on this page take that directory and work on all of it, so they fit a CI job.

A **piece** is anything another piece can use: a recipe, a workflow, a rule set, a shared context, an operation, an LLM call or a list.

## Check and build

```sh
ttrp check .                     # every document and every model text
ttrp build . --out bundles       # one folder for each piece that makes a bundle
ttrp build . --check             # what the build would say; writes nothing
```

`ttrp build` writes one folder for each recipe, workflow and program. **It writes no bundle at all when any text of the
project, a model text included, has an error.** The bundles of an earlier build then stay as they were. A document given
by itself still builds alone.

A bundle is written into a directory of its own, whose name begins with `.ttrp-build`. When it is complete, the earlier one is
moved out of the place and the new one into it. So a build that is stopped never leaves a part of a bundle there. This holds
for a project, for one document, for a page with several recipes, and for what `ttrp run` and the editor build. A build that
was stopped can leave its directory behind. When your bundles are in their places, delete it. Else build again, and copy the
files that you had put into a bundle from that directory.

- Two pieces that would write a folder of one name are an error. So is one name of one kind that is written twice in the
  project, in whatever forms and directories. A recipe [derived](literate-recipes.md) from a text in two languages may stand
  in the project twice; a build of the whole project then still refuses the two folders of one name.
- A folder in `--out` that no piece of the project makes any more is named in a message, and stays.
- A build, also that of one document, replaces earlier bundles, which it knows by their `manifest.json`, and nothing else. A
  link, a file or another directory at the place of a bundle stops the build before it writes a bundle.
- A file of the earlier bundle that the new one does not have is gone. A file that the `manifest.json` of the earlier bundle
  does not name, such as an input that you put there, is taken along, and the build names it. So is what a run left in
  `logs/`, `out/` and `staging/`, without being named. Where the new bundle has a file of that name, the new one stands. A
  link is not taken along, and is named too.
- When a file that the build takes along changes while it is at work, or something else comes to the place of a bundle, the
  build stops, leaves what is there and says so. Build again.
- When an earlier bundle has to go back to its place and cannot, the message names the directory that has it. The build does
  not delete that one.
- The folder of a bundle is a new one after each build. A shell that is in it has to enter it again. So do not build a
  program while it runs in its bundle: the run can lose its directory and end with an error. In the editor such a build is
  refused while a run that was started there is at work.
- `--out` cannot be inside a directory of the model: the next check would read the bundles as model texts.

The model is read from `models/` and from the directories that the `modeler.toml` names:

```toml
[ttrp]
extra-model-roots = ["model", "automation"]
```

### What is read

The last line of `ttrp check` says how much was read:

```text
7 pieces; read 11 documents and 9 model texts, 0 errors
```

A document or a directory that cannot be read, or a document that is no UTF-8, is an error. These are passed over with a warning (`not-read`):

- a `.ttrp` that is a link, and the documents of a linked directory outside the project; its model texts are read when
  `extra-model-roots` names it. The project itself may be given through a link
- documents below a directory named `build`, `dist`, `out` or `target`
- a name that ends in `.TTRP` or `.TTRM`, and one that ends in `.ttrp.yml`: a piece in YAML is a `.ttrp.yaml`

Markdown documents are not read; the `.ttrp` that is [derived](literate-recipes.md) from one is. Nothing below a directory
whose name starts with a dot, or below `node_modules`, is read either.

## What a change reaches

`ttrp impact <piece>` lists every piece that uses one, directly or through others:

```text
$ ttrp impact block_state
rule_set block_state is used by 5 pieces
  rule_set comment_block
  recipe release_comment_block
  recipe still_blocked
  workflow release_blocked_order  through recipe release_comment_block
  workflow release_order  through workflow release_blocked_order
```

What counts as a use:

| the user | what it uses |
|---|---|
| a recipe | the rule sets of its decision, its shared queries, its LLM calls and their lists; a list that is a type in a schema it is given |
| a workflow | the operations it calls with their LLM calls and lists, the recipes it decides by, the workflows it runs; a list that is a type in its request or result |
| a program | a list that is a type in one of its schemas |
| a rule set | other rule sets; a list that is the type of an input or of a column in its schema |
| an operation | its LLM call, its shared query, the operation that is polled for its end; a list that is a type in its schemas |
| an LLM call | the closed and template lists it answers from |
| a shared query | another shared query; one over tables when its text names `er.entity.<name>` of the other |

- A recipe or a shared query can read the entity of a shared query like any other entity, without naming the query. The
  impact of the query has it as `recipe owed  reads its entity open_invoice`. A recipe that names the entity only in its
  `key:` is said the same way.
- A deployment and a grant are no pieces: a line `passed over` says how many of the world's name the workflow or the recipe.
- Golden cases are no pieces either: `ttrp test --impact-of` runs those of the rule sets.
- A parameter, a schema, an entity, a role, a world and a query over tables are no pieces. `ttrp impact` says so when it is
  given one.
- A program's bundle does not list what it reads, and a query over tables is not looked into. The impact of a shared query
  names as `passed over` the programs, and the operations and the shared queries over tables whose text has its name, or its
  entity's, as a mere word: that may be the name of a table.
- A text that is [not read](#what-is-read) may hold a user, so it is named as `passed over` too. These lines go to the error
  output.
- `--project <directory>` names the project; without it, the current directory is one.
- A name that two kinds of piece have needs its kind: `ttrp impact rule_set:block_state`.
- `--json` prints the same for a program: `piece`, and `usedBy` with `kind`, `name`, `direct` and, when it is not direct,
  `through` or `readsEntity`. `passedOver` has the lines above.

`ttrp test . --impact-of <piece>` runs the [golden cases](21-rule-sets.md#golden-cases-ttrp-test) of the piece and of every rule
set that uses it. It names the pieces that have no golden cases it can run.

## Golden cases of recipes, workflows and LLM calls

A golden case is one run of a recipe or a workflow written down: what was asked, what each step was answered, and what has to come
of it. The `automation` service answers such a case for a dry run. It is run by the service too, for the steps are there;
the compiler reads it, holds it against the piece and puts it into the bundle. ([Rule sets](21-rule-sets.md#golden-cases-ttrp-test)
have cases of their own kind, which `ttrp test` runs.)

The cases of a piece stand in one or more files in a `tests` directory beside the text that defines it. The name of such a file ends
with `.yaml` or `.yml`:

```yaml
piece: { kind: workflow, name: release_order }
cases:
  - name: the paid block goes out
    request: { workflow: release_order, key: { order: 3 }, dryRun: true }
    asOf: "2026-12-30T08:00:00Z"
    responses:
      blocks: { rows: [ { block_id: 7, block_type: payment } ] }
      per_block[0]/released/block: { rows: [ { block_type: payment, remark: null } ] }
      per_block[0]/released/payment:
        reads: { p_4f798033: [ { block_id: 7, order_number: 3, state: active, customer: 12 } ] }
      per_block[0]/released/release: { outcome: Returned, code: 0, outs: {} }
      left: { rows: [] }
    written: [ "per_block[0]/released/release" ]
    result:
      status: done
      returned: { outcome: order free, blocks_left: 0 }
```

- **JSON is YAML**, so the case that the service answers can be put behind the `- ` as it is, with a `name:` in it.
- A value is the text that stands there: `40.10`, `no` and `007` are not changed on the way. Quotes make a text of what
  would be nothing: `null` is a missing value, and so is a place left empty; `"null"` is a word.
- The step is named by its path: `per_block[0]` is the first round of a loop, and what a `do` runs stands behind a `/`. A branch
  is not written. The one step of a recipe is `decide`.
- **A read of a recipe has a name by its SQL**, such as `p_4f798033`. A changed text gives it another one. The build then
  warns and says which name to write (`TTRP-CASE-007`).
- What an LLM answered a recipe stands under `answers:`, by the name of the context:
  `answers: { typing: { rows: [ … ] } }`.
- `request:` asks for the piece that stands at the top.
- `result:` has `status:` (`done`, `partial` or `failed`) and what you expect of `returned`, `decisions`, `refused`, `effects`, `rounds`
  and `failure`. What you leave out is not compared.
- `asOf:` is the time of the run. `piece.fingerprint` in a case says which text of the piece it was made on.

**A dry run does not write, so nobody knows how the write would have ended**: its case has `outcome: null` there. Write the
outcome yourself and name the step under `written:`. Until then the build refuses the case (`TTRP-CASE-004`).

| `outcome:` | with |
|---|---|
| `Returned` | `code:`, a number or null, and `outs:`, what the procedure gave back by name, `{}` for nothing |
| `Refused` | `by:`, `reason:`, and `code:` if there was one |
| `NotSent` | `reason:`, `again: true` or `false`, and `code:` if there was one |
| `NoAnswer` | `reason:` |
| `TargetError` | `message:`, and `code:` if there was one |

Then change `result:` as well. It still says `skipped` of that write, and the steps after it were answered as if it had not been
done; such a step has `afterSkippedWrite: true` in the case.

**The golden set of an LLM call** has one text in each case and the answer you expect:

```yaml
piece: { kind: llm_call, name: order_remark_type }
cases:
  - name: asks to wait
    text: "please wait with this one"
    result: { rows: [ { remark_type: hold } ] }
```

It stands in `tests/` beside the model text with the `def llm_call`. `text:` is the call's first parameter of the type `text`; the
others stand under `parameters:`. The set goes into the bundle of every recipe and workflow that asks the call itself.

A field of a template list is `{ template: change_quantity, params: { quantity: 5 } }`, with every parameter of the template and `null`
for one that the text does not give. The text that a column of a workflow's step has is taken as well. `unknown` stands alone.
A value has the type of its parameter: an `int`, a `decimal` and a `bool` stand without quotes, a `date` is a day that exists, and a
`timestamp` has its offset, as in `"2026-12-30T08:00:00Z"`.

`rows:` is never empty: where nothing is to be found in a text, expect a row of `unknown`, as a run does.

> **A case taken from a run holds live data**: names, amounts, what a customer wrote. Whoever may read the repository reads it.
> Look through it before you commit it, and replace what does not belong there.

A bundle has the file unchanged, with its checksum. No fingerprint moves by it, so a new case asks for no new approval.

| code | what is wrong |
|---|---|
| `TTRP-CASE-001` | the file cannot be read: no YAML, an unknown or a missing name, a case over 1 MiB, an anchor or a tag |
| `TTRP-CASE-002` | the project has no such piece, the file is not beside the text that defines it, or `request:` asks for another piece |
| `TTRP-CASE-003` | a step that the piece does not have, or one that asks nobody |
| `TTRP-CASE-004` | the outcome of a write: nobody has said it, or it has other fields |
| `TTRP-CASE-005` | a column, a parameter, an item or a template that the model does not have, or a parameter of a template that is left out or has a value of another type |
| `TTRP-CASE-006` | two files of one name would go into one bundle |
| `TTRP-CASE-007` | warning: the case was made on another text of the piece, a read has another name now, `result:` still says `skipped`, or no piece uses the call of a golden set |

### Run them: `ttrp checks`

```sh
export TTR_AUTOMATION_TOKEN=…
ttrp checks --service https://automation.example.com --slot my-branch --out checks.json
```

The service has to have the branch loaded, and it is `automation` 0.16.0 or newer. It runs the cases of what the branch changed and of every piece that uses it, or
those of each `--piece workflow:<name>`, `recipe:<name>` or `llm_call:<name>`. **Naming an LLM call lets the service send the texts
of its golden set to the model of that call, also when nobody has approved that model yet.** For a call that is not named, the texts go only to a model
that an approved call already uses; otherwise the call is not measured, and the answer says why. The command waits for the end, at most
`--timeout` seconds (1800), and writes the answer as it came. The token is read from the environment variable
`TTR_AUTOMATION_TOKEN` alone, and a redirect is not followed. A token is sent over `https` only, or to this machine.

**`--measure <call>=<model>` has an LLM call measured beside what the branch changed,** whether it changed or not:

```sh
ttrp checks --service https://automation.example.com --slot my-branch --measure order_remark_type=small-7 --out checks.json
```

It lets the service send the texts of the golden set to that model. Use it for the first change of a new installation,
where no model is approved yet, and leave it in the pipeline: what a finished check has measured is not sent again, and the line of the
score then ends with `measured by the check …`. To have the call measured anew, for example after its provider has changed the model, ask
once with `--piece llm_call:<name>`. When you change the model of a call, write the option twice, once with each model, until the change
is merged. When you remove the call, remove its option in the same change; otherwise the command ends with 2 and `piece_unknown`. It does
not go together with `--piece`, and it needs `automation` 0.17.0 or newer.

When the branch changed no piece and no case, the command ends with 0 and says which bundle was compared:

```
nothing to check: no piece and no case of preview:my-branch@0123456789ab differs from main's
```

With `--measure` it says the scores first, and then:

```
nothing else to check: no other piece of preview:my-branch@0123456789ab differs from main's
```

Two things it cannot know, and both look like this:

- **The service has an older commit of the branch.** Compare the commit in the line with yours, and let the service load the
  branch again before you ask.
- **A text or a case was changed or added, and not built.** The service reads the bundles, not the texts. Run `ttrp build .` and
  commit the bundles first.

The slot `main` is what a branch is compared with. To check pieces of `main` itself, name them with `--piece`, or an LLM call with `--measure`.

| exit code | meaning |
|---|---|
| 0 | every case passed, and every LLM call was measured. The score of a golden set is no verdict: whoever approves judges it. Also when the branch changed nothing that is checked |
| 1 | a case failed, a case neither passed nor failed because something else ended it, such as its deadline (`NOT DECIDED`), a piece that was to be checked has no case (`NO CASE`), the service cannot read the bundle of one (`NOT READ`; update the service, or build the piece again), or an LLM call was not measured; also an option that the command does not have |
| 2 | nobody knows: the service was not reached, did not allow it, did not end in time, or gave an answer that the command cannot read. Also `--slot main` without either of `--piece` and `--measure`, and both of them together |

## Errors that only a project shows

| what is wrong | what to change |
|---|---|
| the directory holds no `modeler.toml` | give the directory that does; the message names it when it is above |
| there is no document and no model text | name the model's directories as `extra-model-roots` |
| `extra-model-roots` names a directory that is not there (`no-model-root`) | the name |
| two packages have a query of one name (`duplicate-query`) | give one of them another name: a recipe names a query without its package |
| a model text writes one query twice (`duplicate-query`) | keep one of the two |
| a model text defines one name twice (`duplicate-qname`): a warning, which will be an error in a later version | keep one of the two: the model has one of them only |
| two packages define one table, view, procedure, foreign key, entity, relation, role, drill map or area of one name (`duplicate-qname`): a warning | give one of them another name: the model keeps no package in such a name, so it has one of them only |
| a recipe, a workflow or a rule set is written twice, in one form or in both | keep one of the two |
| two texts derive different recipes of one name (`TTRP-DOC-002`) | make the [texts](literate-recipes.md#one-recipe-in-several-languages) say the same, or give one recipe a name of its own |
| a grant or a deployment names a workflow or a recipe that no document writes | the name, or write the document |

A command that is given one document looks at the project around it for these: a recipe is told of another one of its name,
derived ones included, and of a shared query it names that is written twice. It builds and checks nothing else.

## Exit codes

| exit code | meaning |
|---|---|
| 0 | no error |
| 1 | a text has an error, or a golden case failed; also an option that the command does not have |
| 2 | nothing to work on: no project, no such piece, no document that makes a bundle, nothing to run, or a place for the bundles that cannot be used |
| 3 | the disk refused: a file or a directory cannot be written, or was gone while it was read. A text that cannot be read is an error of the project, with 1 |
