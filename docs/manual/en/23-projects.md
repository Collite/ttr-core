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

- Two pieces that would write a folder of one name are an error. So is one name of one kind that is written twice in the
  project, in whatever forms and directories. A recipe [derived](literate-recipes.md) from a text in two languages may stand
  in the project twice; a build of the whole project then still refuses the two folders of one name.
- A folder in `--out` that no piece of the project makes any more is named in a message, and stays.
- A build replaces earlier bundles, which it knows by their `manifest.json`, and nothing else. A link, a file or another directory at the place of a bundle stops the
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
- Golden cases are no pieces either: `ttrp test --impact-of` runs them.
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

## Errors that only a project shows

| what is wrong | what to change |
|---|---|
| the directory holds no `modeler.toml` | give the directory that does; the message names it when it is above |
| there is no document and no model text | name the model's directories as `extra-model-roots` |
| `extra-model-roots` names a directory that is not there (`no-model-root`) | the name |
| two packages have a query of one name (`duplicate-query`) | give one of them another name: a recipe names a query without its package |
| a model text writes one query twice (`duplicate-query`) | keep one of the two |
| a model text defines one name twice (`duplicate-qname`): a warning, which will be an error in a later version | keep one of the two: the model has one of them only |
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
