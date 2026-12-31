# A piece in YAML

A workflow, a recipe or a rule set can be written in YAML in place of TTR-P. Both forms are read into the same tree, so
they mean the same, compile to the same bundle and have the same fingerprints. Use the one your team reviews more easily.

- The file is `<name>.ttrp.yaml`, and it holds one workflow, one recipe or one rule set.
- A project may mix both forms: `ttrp build`, `check`, `test` and `impact` read both. One piece in both forms is an error
  (`TTRP-PRS-010`): keep one.
- A name that ends in `.ttrp.yml` is not read as a piece; the check of the project says so.
- A model written in YAML may lie in the same directories: its reader and its linter leave a `.ttrp.yaml` out.
- A finding names the line and the column in the YAML, also inside an expression or an SQL text.
- `ttrp print <file>` prints a piece from either form in canonical TTR-P, and `ttrp print --yaml <file>` in canonical YAML.
  Comments and blank lines are not printed, and the package, the world and the imports come first. A file with several rule sets or
  workflows prints as TTR-P only.
- A program has no form in YAML.

## The shape

The keys are the words of TTR-P. An expression, a condition, a type, a port or a reference is one text, spelled as in
TTR-P. A word that takes a name is written with it: `rules overdue_invoice:`, `context missing:`, `call read_blocks:`.

```yaml
def schema invoice:
  open_amount: decimal(12,2)
rules overdue_invoice:
  inputs:
    overdue: set of invoice
    tolerance: decimal(12,2)
  values:
    'n': count(overdue)
    owed: sum(overdue.open_amount)
  switch: ['n', owed]
  mode: first
  cases:
    - case: ['0', '-']
      then: release
      because: no overdue invoice
    - case: ['> 0', 'null']
      then: keep
      because: '{n} overdue invoices, one of them without an amount'
    - case: ['> 0', '< tolerance']
      then: release
      because: 'owed {owed} is under the tolerance'
  else:
    then: keep
    because: '{n} overdue invoices, {owed} owed'
    set:
      amount_owed: owed
```

| part of the file | key | value |
|---|---|---|
| the package | `package` | its name; for a [recipe](18-recipes.md#the-package-of-a-recipe) only |
| the world | `uses world` | its name |
| the imports | `import` | a list |
| a schema | `def schema <name>` | a map of columns to types |
| a parameter | `param <name>` | `type`, and `default` if it has one |
| the piece | `rules <name>`, `recipe` or `workflow <name>` | see below |

## A rule set

`inputs` and `values` are maps. The decision is a table or a chain:

- a table has `switch` (a list of columns), `mode` if it needs one, and `cases`. A row has `case`, one cell for each column,
  and `then`, or `cases` for the rows below it. A cell is spelled as in TTR-P: `'0'`, `'> 0'`, `'[1..5)'`, `'"a", "b"'`, `'-'`.
- a chain has `if`, a list of `if`, `then`, `because` and `set`, and needs an `else`.

`then` names the route, `because` gives the reason, `set` is a map of values. See [Rule sets](21-rule-sets.md).

## A recipe

```yaml
uses world: hartland.worlds.hero
import:
  - hartland.*
  - hartland.automation.*
  - hartland.model.*
recipe:
  key: [order_block.block_id]
  candidates blocks:
    ports: [out blocks]
    target: erp
    sql: |2-
              SELECT b.block_id, b.order_number, b.state, o.substitute_agreed
              FROM   er.entity.order_block b JOIN er.entity.customer_order o ON o.order_number = b.order_number
              WHERE  b.block_type = 'stock'
          
  context missing:
    ports: [in blocks, out rows]
    target: erp
    sql: |2-
              SELECT b.block_id, l.line_id, l.quantity - s.quantity AS short_quantity
              FROM   blocks b JOIN er.entity.order_line l ON l.order_number = b.order_number
                     JOIN er.entity.stock s ON s.item = l.item
              WHERE  s.quantity < l.quantity
          
  decision verdict:
    ports: [in blocks, in missing]
    rules goods_not_in_stock:
      missing: missing
      substitute_agreed: blocks.substitute_agreed
```

The headers are keys of `recipe`: `key`, `as of`, `parameters`, `document`, `protocol`, `write_may_follow_typing`, `recipe`.
`candidates <name>` and `context <name>` have `ports` and say how they run by one of these:

| key | with |
|---|---|
| `target` | a body |
| `builtin` | `config` |
| `foreign` | `grain`, `schema`, and a body |
| `call` | `grain` |
| `query` | `per`: a column, or a map of the key's columns to the candidates' |
| `given schema` | |
| `llm <name>` | its arguments as a map, and `grain` |
| `turn` | `ask` and `answer` |

A body is `statements` (a list, each spelled as in TTR-P), `from` (a file), or a text in another language under its tag:
`sql`, `pandas`, `python`, `ttrb` or `ttrb-cs`. Write such a text as a block after `|`. The compiler reads it with every space
and line break that YAML gives it: `|` ends it with one line break, `|-` with none, `|+` keeps them all.

A `decision <name>` has `ports` and one of: `rules <name>` with its arguments; `switch`, `routes` (a list of `route`, `when`,
`because`, `detail`) and `else`, with `statements` before them if it needs any; or a tagged text. `actions` is a list of wirings,
each one text. See [Recipes](18-recipes.md).

## A workflow

```yaml
uses world: hartland.worlds.hero
import:
  - hartland.*
  - hartland.automation.*
def schema order_request:
  order: int
def schema order_answer:
  outcome: text
  blocks_left: int
workflow release_order:
  request: order_request
  result: order_answer
  steps:
    - name: blocks
      call read_blocks_of_order:
        order_number: request.order
    - name: per_block
      for each: block
      in: blocks
      steps:
        - name: released
          do release_blocked_order:
            order: request.order
            block: block.block_id
    - name: left
      call read_blocks_of_order:
        order_number: request.order
    - let blocks_left: count(left)
    - let outcome: 'case when exists(left) then "blocks left" else "order free" end'
    - return:
        outcome: outcome
        blocks_left: blocks_left
```

`steps` is a list, and a step is one of these:

| step | keys |
|---|---|
| a call | `name`, and `call <operation>`, `decide <recipe>` or `do <workflow>` with its arguments as a map; `settings` for `timeout` and `retry` |
| a value | `let <name>` |
| a branch | `if`, `steps`, `else` |
| a choice | `switch`, `cases` (a list of `case` and `steps`), `else` |
| a loop | `for each`, `in`, `steps` |
| the end | `return` with a map, or `fail` with a text |

A branch, a choice and a loop may have a `name`. See [Workflows](22-workflows.md).

## What YAML may not bring

- **A value YAML reads as something else is refused, not guessed.** Numbers, `true`, `false` and `null` may stand without quotes
  where TTR-P spells them the same way. `~`, `True`, `0x1F`, `1e3` and `+5` are errors that name what YAML made of them. `yes`,
  `no` and `on` are ordinary words.
- **YAML's own quotes are not part of the text.** `case: ["active"]` and `outcome: "active"` name something called `active`;
  the text is `'"active"'`, with TTR-P's double quotes inside YAML's single ones.
- **Write a text of several lines after `|`.** Anywhere else, YAML joins its lines into one, and a `//` or `--` comment would
  take the rest of the text with it. So a text in another language is read after `|` or on one line, and any other text with
  a `//` comment before a joined line is an error.
- Put a text in quotes when it begins with `>`, `-`, `[`, `{`, `"` or `@`, or has `: ` or ` #` in it. A condition on a text is best
  written in single quotes: `'state = "active"'`.
- Each text ends where its value ends: `then: go because "x"` is an error, since the reason has its own key.
- A reason and any other text between double quotes in TTR-P is one line without a double quote, as it is there. An escape
  for half a character (`D800` to `DFFF` alone) is an error everywhere.
- Anchors, aliases, merge keys, tags, a second document in the file, a key written twice and a key that is no text are errors.

The keys are in a JSON schema for editors, `@tatrman/grammar/schemas/pieces-yaml.schema.json`. It checks the keys and the
kinds of their values; `ttrp check` checks the piece.
