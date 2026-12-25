# Projects

A **project** is the directory that holds a `modeler.toml`, with everything below it: the model and the `.ttrp` documents.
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

- Two pieces that would write a folder of one name are an error.
- A folder in `--out` that no piece of the project makes any more is named in a message, and stays.
- A build replaces earlier bundles and nothing else. A link, a file or another directory at the place of a bundle stops the
  build before it writes a bundle.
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

A document or a directory that cannot be read is an error. These are passed over with a warning (`not-read`):

- a `.ttrp` that is a link, and a linked directory with texts in it; the project itself may be given through a link
- documents below a directory named `build`, `dist`, `out` or `target`
- a name that ends in `.TTRP` or `.TTRM`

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

- A recipe can read the entity of a shared query like any other entity, without naming the query. The impact of the query
  has it as `recipe owed  reads its entity open_invoice`. A program is not found this way: its bundle does not list what it
  reads.
- `--project <directory>` names the project; without it, the current directory is one.
- A name that two kinds of piece have needs its kind: `ttrp impact rule_set:block_state`.
- `--json` prints the same for a program: `piece`, and `usedBy` with `kind`, `name`, `direct` and, when it is not direct,
  `through` or `readsEntity`.

`ttrp test . --impact-of <piece>` runs the [golden cases](21-rule-sets.md#golden-cases-ttrp-test) of the piece and of every rule
set that uses it. It names the pieces that have no golden cases it can run.

## Errors that only a project shows

| what is wrong | what to change |
|---|---|
| the directory holds no `modeler.toml` | give the directory that does; the message names it when it is above |
| there is no document and no model text | name the model's directories as `extra-model-roots` |
| `extra-model-roots` names a directory that is not there (`no-model-root`) | the name |
| two packages have a query of one name (`duplicate-query`) | give one of them another name: a recipe names a query without its package |
| a grant or a deployment names a workflow or a recipe that no document writes | the name, or write the document |

## Exit codes

| exit code | meaning |
|---|---|
| 0 | no error |
| 1 | a text has an error, or a golden case failed; also an option that the command does not have |
| 2 | nothing to work on: no project, no such piece, no document that makes a bundle, nothing to run, or a place for the bundles that cannot be used |
| 3 | the disk refused: a file or a directory cannot be read or written |
