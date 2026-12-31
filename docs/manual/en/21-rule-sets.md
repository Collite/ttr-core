# Rule sets

A **rule set** decides one thing about one candidate: an order block, an invoice, a customer. It is a function. It takes
typed inputs, computes a few named values, and picks one **route** with a reason. It reads nothing else and changes
nothing, so the same inputs always give the same route, and you can test it with nothing behind it.

```ttrp
def schema invoice { open_amount: decimal(12,2) }

rules overdue_invoice(overdue: set of invoice, tolerance: decimal(12,2)) {
    n    := count(overdue)
    owed := sum(overdue.open_amount)

    switch n; owed {
        mode: first
        case 0                : release because "no overdue invoice"
        case > 0; null        : keep    because "{n} overdue invoices, one of them without an amount"
        case > 0; < tolerance : release because "owed {owed} is under the tolerance"
        else                  : keep    because "{n} overdue invoices, {owed} owed" set amount_owed := owed
    }
}
```

A rule set is a block of a `.ttrp` document (TTR-P 0.8). A document that holds only rule sets, schemas and imports needs
no `uses world`.

> **Status.** `ttrp check` checks rule sets and `ttrp test` runs their golden cases. A recipe cannot name a rule set yet.

## Inputs

| you write | it means |
|---|---|
| `tolerance: decimal(12,2)` | one value for the candidate |
| `overdue: set of invoice` | any number of rows, also none; `invoice` is a schema |

A value is `text`, `int` (or `bigint`, `smallint`), `decimal(p,s)`, `money`, `float`, `bool`, `date`, `datetime`, or
`closed_list.<name>`. The schema of a set is a `def schema` of the same document, or a row schema of the model that the
document's imports bring into scope.

What is given has to fit. An `int` takes a whole number of any width. A `float` takes every number; it holds whole numbers exactly up
to 2^53 (9 007 199 254 740 992). A `decimal` takes a whole number, and a decimal with as many digits after the point as it has or
fewer. One with more is an error (`TTRP-REC-103`), because its value could be rounded: a column that the model has as `decimal` with
`length: 14, precision: 4` does not fit `decimal(12,2)`, and neither does `money`, which has four digits. Write `round(amount, 2)` in
the text that reads it, or give the input more digits. `numeric` and `number` are other words for `decimal`.

A computed value has digits too: a sum or a difference as many as the longer of the two, a product those of both together,
`round(x, 2)` two, and `coalesce`, `CASE`, `greatest`, `least` and a column of a `UNION` as many as the longest of their values. In a
`UNION` a value whose type nobody knows says nothing about the digits.
**Where nobody can know the digits, the value is taken at its word** and is rounded to the digits of the input: a `decimal` column or
parameter for which the model gives no `precision`, a quotient, an average, a distance by `geo_distance_m`, and whatever is computed
from one of these or from a `float`. Round it yourself to say how. A value whose type nobody knows, as of a function that is not
TTR-P's, is refused until a cast says it.

Digits before the point are not compared. A value with more of them than the input has ends the whole statement with an error.

**A missing input refuses.** When the data has no row for an input declared as one value, the candidate gets no route: it
is refused with `missing_input` and the input's name. A row with an empty field is something else, a *missing value*, and
the rules say what follows from it. Two or more rows for one value refuse the candidate with `two_rows`
and the input's name.

## Named values

`name := expression` names a value once; it is never assigned again. The order does not matter, a circle is an error. The
expressions are TTR-P's own: arithmetic, comparisons, `and`, `or`, `not`, `in`, `is null`, `between`,
`if … then … else …`, and the functions `coalesce`, `concat`, `upper`, `lower`, `length`, `substring`, `abs`, `round` and
`ceil`. There are no parameters, durations or casts: what comes from outside is an input.

An operation on a missing value gives a missing value. A quotient has six decimal places, also between two whole numbers
(the text of a recipe [refuses that division](18-recipes.md#expressions-in-recipes)),
and a division by zero gives a missing value. A quotient is exact to about 15 digits in all, so a very large one is not
exact in its last places. A `float` is read by its first 15 digits before it is rounded, [as in a recipe](18-recipes.md#expressions-in-recipes):
2050.70 * 1.15 is 2358.3049999999994 as a `float`, and `round(x, 2)` gives 2358.31.
A quotient of whole numbers and decimals is no `float`: it gets its six places by all its digits, because an exact value stands behind it.
With a `float` on one side the quotient is a `float` too.
A `float` or a quotient of 10^26 or more ends the whole statement with an error; sums, differences and products of whole numbers and decimals are exact, a product to ten
decimal places. `substring(text, start, length)` counts from 1, and a computed start below 1 reads as 1. Functions take
their values in order, without names.

A set is summarised in a named value:

| summary | gives | of an empty set | with a missing member |
|---|---|---|---|
| `count(s)` | how many rows | 0 | counts the row |
| `sum(s.c)` | the total | 0 | missing |
| `min(s.c)`, `max(s.c)` | the lowest, the highest (numbers, dates) | missing | missing |
| `exists(s)`, `exists(s, condition)` | whether there is a row, or one that meets the condition | false | missing, unless another row meets it |
| `every(s, condition)` | whether every row meets the condition | true | missing, unless another row fails it |
| `the(s.c)` | the value of the only row | missing | missing |

SQL passes over a missing member when it sums; a rule set does not, because the total would be silently too low. In the
same way `not exists(invoices, amount > 1000)` is missing, not true, when an invoice has no amount: write a row for it.
`exists(s)` without a condition and `count` look at the rows only.

When `the` finds more than one row, the candidate is refused with `two_rows` and the name of the named value. A
candidate that also has a missing input is refused with `missing_input`.

In a condition, a bare name is a column of the set. A name that is also an input or a named value must say which it is:
`every(items, items.amount > amount)`.

A column typed `closed_list.<name>` reads a missing value as `unknown`, which belongs to every closed list.

## The decision

A rule set has exactly one decision: a table or an `if`.

### A table

`switch` names the columns, separated by `;`. Each `case` is a row with one cell per column:

| cell | passes when the value |
|---|---|
| `5`, `"active"`, `true` | equals it |
| `< 3`, `>= 10`, `<> 0` | compares so |
| `[10..15]` | lies between, ends included; `(10..15)` leaves the ends out, and `[10..15)` one of them |
| `2, 3, > 9` | passes any of the tests |
| `not("a", "b")` | passes none of them |
| `null` | is missing |
| `-` | is anything, also missing |

**A missing value passes no test but `null` and `-`.** That holds for `not(…)` too. Where a value can be missing, write a
row for it. Numbers and dates have an order, text has none; a date is written `"2026-01-31"`.

Three short forms stand for whole rows:

- cells left out at the end are `-`;
- a cell may name its column: `case owed [10..15] : …`;
- a `case` may hold cases, which go on with the next columns:

```ttrp
switch n; substitute_agreed {
    case 0   : release because "every line is in stock"
    case > 0 : {
        case true  : release   because "the customer agreed to a substitute"
        case false : hand_over because "{n} order lines are not in stock" set lines_missing := n
        case null  : hand_over because "nobody has asked the customer about a substitute"
    }
}
```

`else : <route>` stands at the end of the table and takes what no row matches.

### Modes

| `mode:` | which rows apply |
|---|---|
| `exclusive` (when none is written) | the one row that matches. A cell tests against a constant or an input, never against a computed value |
| `first` | the first row that matches |
| `all` | every row that matches; the candidate gets a verdict for each |

Without an `else`, a candidate that no row of a `first` or an `all` table matches has no route.

### Complete tables

An `exclusive` table must have exactly one row for every case, and `ttrp check` looks for the cases where it has not:

```text
rules.ttrp:4:4 TTRP-RUL-020 no row of `stock` takes missing = 3, agreed = false
rules.ttrp:7:8 TTRP-RUL-021 rows 1 and 2 of `stock` both take missing = 5
```

- Numbers and dates go by comparisons, ranges and lists, a text by the values that the cells name and "any other". A
  `count` is never negative, and a closed list has its items and `unknown`.
- The columns are taken as independent of each other. Where one follows from another, write a row or an `else` for the
  case that cannot happen.
- An input as a limit is one unknown value: `< t` and `>= t` leave no gap, except when `t` itself is missing. For that
  the check gives a warning, unless there is an `else` or a row with `null` for `t`. Where the answer depends on how an
  input lies beside a constant or another input, the check warns and names the rows.
- A missing value that no row takes is a warning, since only the data knows whether it can be missing.
- The check knows a type by its steps, not by its largest value: `[-999..999]` of a `decimal(3,0)` still needs an `else`.
- A closed list is taken as closed. A value outside it passes the check, and the run refuses it.
- A table with very many columns, rows or inputs is not checked whole; the check says so.

In a `first` table the check names a row that can never fire, because the rows above it take every case it matches.

What the check cannot know, the run decides. When not exactly one row of an `exclusive` table matches a candidate, it gets
no route: it is refused with `no_row` or `two_rows` and the name of the table, which is the rule set's name, or the named
value that uses the rule set. A table that uses a refused one is named too when it has no row for it. The other
candidates keep their routes. A candidate with several reasons gives the first of these, with every name it has that reason for:
`missing_input`; `two_rows` of an input or a named value; `no_row`; `two_rows` of a table.

### An `if`

```ttrp
if owed = 0 then release because "nothing is owed"
else if owed < tolerance then release
else keep set amount_owed := owed
```

The `else` is always written. A condition on a missing value does not hold.

### Route, reason, values

A route is a name of your own; the platform attaches no meaning to it. `because "…"` gives the reason, and `{name}` in it is
filled with an input or a named value. `set name := expression, …` adds values that travel with the verdict; a row that
does not set one leaves it missing. `route`, `because` and names that begin with `ttr_` are reserved.

## The explanation

Every candidate also gets an explanation, `ttr_explain`: the named values, and for each table which rows fired. For a row
that did not match it gives the first cell that failed and the value it met:

```json
{"bindings":[{"name":"n","value":2}],
 "tables":[{"table":"stock","mode":"exclusive","rows":[
   {"row":1,"fired":false,"failed":{"column":"n","test":"0","actual":2}},
   {"row":2,"fired":true}]}]}
```

A row of a `first` table that matches below the one that fired has `"fired":false` and no `failed`. A used rule set's named
values and table carry the name of the value that uses it: `block`, `block.n`. A `float` has four decimal places, and one
of 10^25 or more reads `"out of range"`.

## Using another rule set

A named value may be a whole rule set, given its inputs by name. It may stand in another document of the project:

```ttrp
rules comment_block(state: text, remarks: set of remark) {
    block := block_state(state: state)
    if block = "not_active" then not_active because "{block.because}"
    else …
}
```

A set goes in with columns of the same types; a `closed_list.<name>` column fits only a column of that same list.
`block` alone is the route it chose; `block.route`, `block.because` and `block.<value>` are its parts. Rule sets never use each
other in a circle, and one with `mode: all` cannot be used, since it has no one route.

Every rule set has a fingerprint over its text, the schemas it names and every rule set it uses. Layout and comments do
not change it.

The manifest of a recipe has the table of each rule set that decides in it, beside the fingerprint: `recipe.decision.ruleSets[].table`
([the bundle](18-recipes.md#the-bundle)).

The project is the directory of `modeler.toml` and everything below it. Without that file it is the document's own
directory.

**Only a sound rule set is used.** One that does not pass its checks, one whose document cannot be read without an error,
also where the error is in another part of it, and one that is written twice in the project, in either form, is given to nobody:
the recipe that names it has an error (`TTRP-REC-100`), and so has a rule set that uses it (`TTRP-RUL-019`).

## Golden cases: `ttrp test`

A golden case gives inputs and the route you expect. The cases of a rule set stand in a YAML file in a `tests` directory
beside its document:

```yaml
rules: overdue_invoice
cases:
  - name: under the tolerance
    inputs: { overdue: [{ open_amount: 40.00 }, { open_amount: 20.50 }], tolerance: 100.00 }
    expect: { route: release, because: "owed 60.50 is under the tolerance" }
  - name: over the tolerance
    inputs: { overdue: [{ open_amount: 110.50 }], tolerance: 100.00 }
    expect: { route: keep, values: { amount_owed: 110.50 } }
  - name: the tolerance was never set
    inputs: { overdue: [] }
    expect: { refused: missing_input, names: tolerance }
```

- A set is a list of rows, an empty one `[]`. A column left out is a missing value.
- An input declared as one value and left out is a missing input; `null` is a missing value.
- `because` and `values` are optional, and only what you write is compared: whole numbers and decimals to the last digit,
  a `float` without its last digits.
- `refused` is `missing_input`, `no_row` or `two_rows`; `names` says which input, named value or table.
- `explain` holds any part of the explanation. What you write must be there; the rest is not compared:
  `explain: { tables: [{ rows: [{ row: 2, failed: { column: owed } }] }] }`.
- For a `mode: all` table, `expect` is a list of verdicts in the order of the rows.

```sh
ttrp test                          # every rule set below the current directory
ttrp test rules/                   # below a directory
ttrp test rules/overdue.ttrp       # the rule sets of one document
ttrp test rules/tests/overdue.yaml # one file
ttrp test . --impact-of block_state # every rule set that uses a piece, see Projects
```

A document that begins a rule set and cannot be read is an error, also when no golden file is for it. The path may be a link.

A file that begins with `piece:` has the [cases of a recipe, a workflow or an LLM call](23-projects.md#golden-cases-of-recipes-workflows-and-llm-calls).
The command names it and does not run it.

The cases run on an embedded DuckDB, through the same SQL a recipe would run. A failing case prints what was expected, what
came and the explanation:

```text
FAILED overdue_invoice: under the tolerance (…/tests/overdue_invoice.yaml:4)
  expected route: release
  actual   route: keep because "2 overdue invoices, 60.50 owed"
  explained: {"bindings":[{"name":"n","value":2},…
6 cases: 5 passed, 1 failed
```

| exit code | meaning |
|---|---|
| 0 | every case passed |
| 1 | a case failed, or a rule set or a golden file is wrong or cannot be read |
| 2 | there was nothing to run |

## Diagnostics

Every finding refuses the rule set, except the two warnings, `TTRP-RUL-022` and `TTRP-RUL-024`.

| id | what is wrong |
|---|---|
| `TTRP-RUL-001` | another rule set of the project has the name |
| `TTRP-RUL-002` | an input, a named value or a value of a row is written twice, also when only capitals differ; or a `switch` has a column twice |
| `TTRP-RUL-003` | nothing has that name |
| `TTRP-RUL-004` | an input has an unknown type or schema, or the schema or one of its columns is written twice |
| `TTRP-RUL-005` | named values use each other in a circle |
| `TTRP-RUL-006` | rule sets use each other in a circle |
| `TTRP-RUL-007` | there is no such function or rule set |
| `TTRP-RUL-008` | a used rule set is not given its inputs, or given something that does not fit |
| `TTRP-RUL-009` | values of different kinds meet, or a named value is only `null` |
| `TTRP-RUL-010` | the expression has no place in a rule set (a parameter, a duration, a cast) |
| `TTRP-RUL-011` | a set is used as a value, or summarised outside a named value |
| `TTRP-RUL-012` | a name is both a column of the set and a name of the rule set |
| `TTRP-RUL-013` | there is no decision, more than one, or a table without a row |
| `TTRP-RUL-014` | the mode is unknown |
| `TTRP-RUL-015` | a row does not fit its table |
| `TTRP-RUL-016` | a cell of an `exclusive` table tests against a computed value |
| `TTRP-RUL-017` | the name is reserved |
| `TTRP-RUL-018` | a rule set is used inside an expression, or has `mode: all` |
| `TTRP-RUL-019` | a rule set it uses, in another document, does not pass its own checks |
| `TTRP-RUL-020` | no row of an `exclusive` table takes a case |
| `TTRP-RUL-021` | two rows of an `exclusive` table take the same case |
| `TTRP-RUL-022` | warning: a row can never fire |
| `TTRP-RUL-023` | no value is in a range, as in `[5..1]` |
| `TTRP-RUL-024` | warning: a gap or an overlap that depends on the data |
| `TTRP-EXP-007` | a text that a condition or a cell compares with, or that another rule set is given, has a blank at its end; the service reads every text without such blanks, so nothing would be equal |

A circle, and a name given to two rule sets, are reported in every document that takes part.
