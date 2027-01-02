# Recipes

A **recipe** is a TTR-P document that decides something about a set of business objects: *release this order*, *keep it
blocked*, *hand it to a person*. It reads, it decides, and it ends there. What happens after the decision is a workflow's
business. Every run leaves a verdict per object that people and agents can read back.

A recipe is an ordinary `.ttrp` program with one extra block, `recipe { … }`. Inside it the islands play named
**roles**:

| role | what it is |
|---|---|
| `candidates` | the objects to decide about — one row per object, keyed by the recipe's `key` |
| `context` | facts about each candidate (or lookups shared by all of them) |
| `decision` | gives each candidate a route: with a rule set, or with a `switch` over joined rows |

`ttrp check` runs the checker, `ttrp explain` prints the skeleton and what the checker learned (see [What the checker
checks](#what-the-checker-checks)), and `ttrp build` writes the recipe's [bundle](#the-bundle).

## A whole recipe

Unpaid invoices hold an order. The recipe finds the blocked orders, reads each customer's open invoices and lets a rule
set decide:

```ttrp
uses world "hartland.worlds.hero"
import hartland.*
import hartland.automation.*
import hartland.model.*

recipe {
    key:        order_block.block_id
    parameters: [invoice_tolerance]

    // the state filter, never the key filter: whoever runs the recipe picks single blocks
    candidates blocks(out blocks) target erp """sql
        SELECT b.block_id, b.order_number, b.state, o.customer
        FROM   er.entity.order_block b JOIN er.entity.customer_order o ON o.order_number = b.order_number
        WHERE  b.block_type = 'payment'
    """

    context overdue(in blocks, out rows) query open_invoices per customer

    decision verdict(in blocks, in overdue) {
        rules overdue_invoice(overdue: overdue, tolerance: :invoice_tolerance)
    }
}
```

## The header

| header | meaning |
|---|---|
| `key: order.order_number` | the attribute that identifies a candidate; `[a.x, a.y]` for a composite key |
| `as of: now` | the instant the run reads the world at — `now`, or a literal instant (`"2026-10-01T06:00:00+02:00"`) for replays; it is bound to `:as_of` |
| `parameters: [tolerance, …]` | the `def parameter`s the recipe uses (values live in TTR-M, so a change is reviewed); one that a rule set takes as a decimal needs a [scale](19-automation.md#parameters) |
| `document: "…"` | the literate document the recipe is written in |
| `write_may_follow_typing: true` | a workflow may write on this verdict although an LLM call typed its input; only when every answer the decision reads is an item of a closed list (`TTRP-REC-109`) |
| `protocol: always \| on_route` | write the run protocol for every candidate, or only for the routed ones |

A document holds **one** recipe block.

### The package of a recipe

The first line of the document can say which package the recipe belongs to:

```ttrp
package hartland.orders
uses world "hartland.worlds.hero"
import hartland.*
```

What `ttrp build` generates for the recipe then stands in `<package>.generated`: here the entity of its verdicts is
`hartland.orders.generated.er.entity.<recipe>_verdict`. Without the line it stands in `automation.generated`.

- The line stands before every other one, once. Rule sets, workflows and programs have no such line (`TTRP-PRS-012`).
- `package` stays usable as a name, of a column for example. A part of the package's name cannot be a word that the model's language
  keeps for itself, such as `staging` or `search`.
- The package is part of no fingerprint. A recipe that gets the line, or another one, is not approved anew.
- A recipe's name is one in an estate, whatever its package: the table of its verdicts is called after the recipe alone. Two recipes
  of one name in two packages are an error of the project's check, as in one package.

## Role containers and island forms

A role container is a container header with a role word in front and an **island form** in place of plain `target`:

| form | runs |
|---|---|
| `target erp` + a body | SQL, canonical TTR-P or a fragment, like any island |
| `query open_invoices per customer` | a [shared context](#shared-contexts): a query of the model, read for these candidates |
| `given schema handed_invoices` | rows that the caller hands to the recipe; nothing is read |
| `llm order_remark_type per candidate (remark: remarks.remark)` | an [LLM call](#an-llm-call-as-a-context), one per row |
| `builtin geo.distance { … }` | a capability of the automation service |
| `foreign python per candidate schema s` + a body | foreign code, once per candidate or once for the set, its rows checked against `def schema s` |
| `call pricing.quote [per candidate \| set]` | removed in grammar 0.23 (`TTRP-CUT-018`): a workflow calls a `def operation` |
| `turn agents.care ask "…" answer s` | removed in TTR-P 0.9 (`TTRP-CUT-025`): a workflow asks an agent through a `def operation` |

A context may declare a **window** — `window { by: item over: day }` (also `over: rows: 5`, `over: gap: 30 minutes`) —
for facts that are computed over a span of candidates rather than one.

### Shared contexts

A shared context is a `def query` of the model that several recipes read. One entity must be bound to the query. That
entity says what the rows are: its key is what the context is read *per*, its attributes are the columns.

```ttrm
def query open_invoices { sourceText: """sql
SELECT i.customer, i.invoice_id, i.amount - i.paid AS open_amount FROM er.entity.invoice i WHERE i.status = 'open'
""" }
def entity open_invoice {
    binding: { target: { query: er.query.open_invoices } },
    attributes: [ def attribute customer { type: int, isKey: true }, def attribute invoice_id { type: int },
                  def attribute open_amount { type: { type: decimal, length: 12, precision: 2 } } ]
}
```

`per customer` binds the entity's key to the column `customer` of the candidates. With a key of several columns, or
another column name, name each: `per (customer: buyer, channel: sales_channel)`. The read is bounded: only the
candidates' rows come back, each with the recipe's key. The query is approved on its own. When its
text changes, its fingerprint moves and the recipe's does not. The recipe reads every attribute of the entity, so a new
or a renamed attribute does move the text fingerprint of each recipe that shares it.

The query has no parameter: no recipe could fill it (`TTRP-REC-105`). No attribute of the entity beside its key has the
name of the recipe's key.

### An LLM call as a context

`context typing(in remarks, out rows) llm order_remark_type per candidate (remark: remarks.remark)` sends one call per
row of its input and gives back the key with the call's answer. The call itself is a
[`def llm_call`](19-automation.md#llm-calls-and-their-lists) of the model. Every parameter of the call takes a column. An `int` takes
whole numbers alone: a `decimal` or a `float` is cast in the recipe, `cast(x as int)`, which rounds it.

- A rule set may read a field that is an item of a closed list, or a template's name. It may not read `free_text`
  (`TTRP-REC-108`).
- The rows it is asked for are the candidates' or those of a context per candidate, and they carry the recipe's key. No field
  of the answer has the name of the key (`TTRP-REC-107`).
- A parameter of a template is a number, a date, a time or a flag. A call that may answer with any other cannot be asked
  (`TTRP-REC-107`).
- An answer that is no item of its list is `unknown`. Give `unknown` a row of its own in the rule set.

Rows of a given or an LLM context are read by a rule set, not by a `switch` or a SQL island.

## The decision

A decision that names a [rule set](21-rule-sets.md) is one call: `rules overdue_invoice(overdue: overdue, tolerance:
:invoice_tolerance)`.

| input of the rule set | takes |
|---|---|
| `set of <schema>` | a context; its rows belong to the candidate by the recipe's key |
| a value | a column of the candidates or of a context with one row per key (`blocks.state`), or a `:parameter` |

An input that is left out takes the port of its own name. The verdict carries the route, the reason, the values the rule
set sets and an explanation: which row of the table matched and what every named value was.

A decision may also end in a `switch` statement over rows it joins itself. Each route is a name, **one** condition and
optional attributes. Such a decision has no explanation beside its `because:`.

- `mode: exclusive` — first matching route wins; `mode: overlapping` — every matching route fires.
- `because: "…"` — the explanation stored with the verdict; `{column}` is filled from the row.
- `detail: shortfall, price_differences` — context rows attached to the verdict.
- `else: <route>` — the route of an unmatched candidate; `else: none` — no verdict row for it.

## Removed: actions

Up to TTR-P 0.8 a recipe could wire its routes to actions in an `actions { … }` block. The block is still read, and the
checker refuses it with `TTRP-CUT-024`: a recipe ends with its decision, and a workflow calls an operation on the route.

## Expressions in recipes

- `:name` binds a parameter (`:tolerance`) or a value of the run (`:as_of`), in canonical bodies and in SQL alike —
  one word, no space after the colon.
- A duration is written `30 days`, `4 weeks`, `15 minutes` as a window's `gap:`. **Inside an expression** it is a call: `:as_of - days(30)`, or `days(:p)` when
  the amount is a parameter. (Two juxtaposed words would be ambiguous in a config block: `lead = 30` followed by
  `days = amount`.)
- The recipe's time functions take named arguments: `age(since: obligation.created_at)`,
  `working_days(between: due, and: :as_of)`. Every other function is called positionally (`TTRP-PRS-008`).
- A SQL island reads the same forms: `:as_of - days(365)`, `:as_of - :return_window`.
- **`GROUP BY` and `ORDER BY` in a SQL island take columns only.** An expression, a function, an aggregate and a position (`GROUP BY 1`) are
  refused with `TTRP-SQL-016` and `-017`. Give the expression a name first, in a `WITH` for the grouping and in the `SELECT` for the order:
  `WITH named AS (SELECT upper(o.channel) AS channel FROM er.entity.order o) SELECT channel, count(*) AS n FROM named GROUP BY channel ORDER BY n LIMIT 10`.
  The expression may have a parameter in it: `WITH v AS (SELECT l.line_id, CASE WHEN l.quantity > :limit THEN 1 ELSE 0 END AS large FROM …)
  SELECT v.large, count(v.line_id) AS n FROM v GROUP BY v.large`.
- **`ORDER BY` in a SQL island sorts upwards, with `DESC` downwards, and empty values stand last in both.** The largest ten are
  `ORDER BY n DESC LIMIT 10`. `NULLS FIRST` is refused with `TTRP-SQL-019`, `OFFSET` with `-020`, and a column that the `SELECT` does not
  give out with `-024`.
  The name is the one that the `SELECT` gives out: `SELECT l.line_id, 0 - l.quantity AS quantity FROM … l ORDER BY quantity` puts the largest
  quantity first.
- **A recipe has no `union`, `intersect` or `except`,** in SQL neither. Each is refused with `TTRP-CAP-006`. Give each table of a union a
  context of its own. For an `intersect` join with `kind: semi`, in SQL `IN (SELECT …)`. For an `except` join with `kind: anti`. In SQL that is
  `NOT IN (SELECT …)` where the inner column is never NULL: one NULL in it, and no row comes out. Such a join keeps rows that are there twice,
  which an `intersect` and an `except` give once.
- **A step reads the arguments of its form and no other.** One too many, a name that the step does not have, and a kind of join that there
  is not are refused with `TTRP-PRS-014`: `filter(a > 1, b > 2)` is `filter(a > 1 and b > 2)`, and `join(right: t, how: left, …)` is
  `join(right: t, kind: left, …)`. So is a word that is no step, a step with nothing in it, and
  a `join` without `on:`. A join of each row with each is `kind: cross`.
- **A step does not stand inside another one,** but for a `load` where a table stands. `filter(limit(orders, 5), a > 1)` is refused with
  `TTRP-PRS-014`: give the inner one a line of its own, `x = limit(orders, 5)`, and write `filter(x, a > 1)`.
- **In the brackets of a step a table is a variable, an input, or a port of one** (`b.true` of a `branch`). A table that is named in full has
  to be loaded there: `join(right: load(er.entity.customer), …)`. `join(right: er.entity.customer, …)` is refused with `TTRP-RES-001`, and so
  is every other name that is found nowhere, also at the start of a chain and at its end.
- **A column of a join belongs to its table.** Where two joined tables have a column of one name, say whose it is: `r.customer` by the alias
  in SQL, elsewhere `left.customer` or `right.customer` of the last join, or `requests.customer` by the variable. The name alone is refused
  with `TTRP-EXP-003`, unless an inner or a left join makes the two equal (`ON r.order_number = l.order_number`), and so is a word that fits
  two of them, as `left.` does after a second join. A table that has no such column is refused with `TTRP-EXP-005` where another one has it.
  A join by a relation is refused in the same way where two joined tables have its column: write its condition out. An action is the one
  place that takes such a name, for the left table's; give the other one a name of its own in a `select` before.
  Only `latest(by: day)` takes the name alone: the `day` that the last join brought; its `per:` says whose it is.
- **A variable that is joined twice means the last one.** Give a column of the first one a name of its own before the second join:
  `-> join(right: who, …) -> calc(of_line = who.email) -> join(right: who, …) -> calc(of_request = who.email)`.
  `group_by:` in the flow form takes no table: give the column a name of its own in a `calc` first. TTR-pandas does: `by: right.customer`.
- **Two selected or grouped columns of one name need a name each:** `SELECT l.customer AS receiver, r.customer AS buyer … GROUP BY l.customer,
  r.customer`. Without the names it is refused with `TTRP-SQL-022`, and so is `HAVING customer > 10` over the two. `HAVING` reads the grouped
  columns and the aggregates; a column of a table that is not grouped is refused with `TTRP-SQL-023`.
- **Two whole numbers are not divided.** `7 / 2` is 3 on PostgreSQL and SQL Server and 3.5 on DuckDB, and a recipe may run on either. So
  `quantity / 2` is refused with `TTRP-EXP-008`, in a result, a condition, a key and an aggregate, in every language. Make one side a
  decimal first: `cast(quantity as decimal(19, 2)) / 2`. TTR-B has no cast, so write `quantity * 1.0 / 2` there; it gives the same. A cast
  or a `round` around the quotient comes too late. Who wants a whole number rounds and casts that quotient:
  `cast(round(cast(quantity as decimal(19, 2)) / 2) as int)`.
  A count, a sum of whole numbers, the days
  of `age(since: …)` and the `1` and `0` of a `CASE` are whole numbers too: a share is
  `cast(sum(CASE WHEN late THEN 1 ELSE 0 END) as decimal(19, 2)) / count(*)`. Where the type of a side is not known, nothing is said.
- **Rounding means one thing, whichever engine runs the recipe.** That holds for `round`, for a cast to a whole number or to fewer digits,
  for `avg`, and for a number that a `because:` shows. A half goes away from zero, so 2.5 is 3 and -2.5 is -3. `cast(x as int)` rounds and
  never cuts off. The average of 3 and 4 is 3.5. The build writes what each engine needs for it.
  - **A `float` is read by its first 15 digits before it is rounded.** 2050.70 * 1.15 is exactly 2358.305; the `float` is
    2358.3049999999994, and `round(x, 2)` gives 2358.31. A quotient and an average are `float` numbers on DuckDB, so the same goes for
    them. A column that the model calls only `number` is rounded like a `float`, for it can be one.
  - **A step of a program rounds a `float` otherwise.** The `float` 130.325 is 130.33 in a recipe, which goes by the decimal that a person
    reads, and 130.32 in a step, which [goes by the `float` itself](25-engines-and-targets.md#where-two-engines-differ).
  - **Amounts that have to hold are a `decimal` in the model.** 15 digits are too few for a large amount: with two digits after the point
    from 10^12 on, and with four from 10^10 on, a `float` that lies on a half can be off in its last digit. From 10^15 on `round(x, 2)`
    also gives two values: PostgreSQL keeps 15 digits there and DuckDB all, so 1234567890123456 is 1234567890123460 on PostgreSQL. A
    cast to a whole number keeps every digit on both.
  - **A number with a `decimal` parameter in it is rounded like a `float` on PostgreSQL,** for a query server sends such a parameter as one.
    So `round(:rate * amount, 2)` has 15 digits there, though the model calls both a `decimal`. Give the parameter its digits where more are
    needed: `round(cast(:rate as decimal(19, 4)) * amount, 2)` is exact. On SQL Server always write it so.
  - **`coalesce(avg(quantity), 0)` of whole numbers keeps its digits,** 3.5 for 3 and 4. Up to grammar 0.23.6 it gave 4 on PostgreSQL where a
    query server runs the statement. For such a server write
    `CASE WHEN avg(quantity) IS NULL THEN 0 ELSE avg(cast(quantity as decimal(19, 4))) END`.
  - **A whole number beside a number with decimals leaves it its decimals.** Up to grammar 0.23.6 a query server cut them off without an error:
    `CASE WHEN quantity > 5 THEN quantity ELSE 4.7 END` gave 4 for 4.7, and `quantity > :share * 10` was compared with a whole number. For such a
    server give the column digits where it stands in such an expression, `cast(quantity as decimal(19, 4))`. In `coalesce`, `greatest` and
    `least` ask for the empty column first:
    `CASE WHEN quantity IS NULL THEN 4.7 ELSE greatest(4.7, cast(quantity as decimal(19, 4))) END`.
  - **An average of whole numbers that is multiplied or divided by `1.0` loses digits behind a query server.** `AVG(quantity) * 1.0` keeps one
    after the point. Leave the `* 1.0`, the `/ 1.0` or a `+ 0.0` away. Up to grammar 0.23.6 a quotient lost digits in the same way,
    `quantity / 7.0 * 1.0`, also with `/ 1` and `+ 0`.
  - **Behind a query server, `AVG(quantity) OVER (…)` of whole numbers is 3.5 for 3 and 4 on PostgreSQL and 3 on SQL Server,** which cuts off every
    average of whole numbers, with a window and without. For the decimals on both write `AVG(cast(quantity as decimal(19, 4))) OVER (…)`. Up to
    translator 0.18.0 it was 3 on PostgreSQL too, without an error. A recipe has no windows.
  - **A verdict table takes a decimal of up to 15 digits** and refuses one with more. Round what goes into it, `round(x, 4)`.
  - **On SQL Server a `float` has room for 13 digits before the point,** less those that a `round` or a cast keeps after it. Past them the
    statement ends with an error. It is read there with six digits more than are kept, so a large one that lies on a half can round
    differently: from about 250 thousand on with four digits after the point, and from about 20 million on with two. These sizes are
    by calculation; we have not run it on a SQL Server.
  - **The digits of a `round` are a number in the text** where the value is a `float`, a quotient, an average or a `decimal` whose digits the
    model does not say: `round(x, 2)`. A column or a parameter in their place is refused with `TTRP-EXP-009`. Give the value its digits
    first, `round(cast(x as decimal(19, 4)), :digits)`.
  - **A value whose type the build does not know is rounded in the engine's own way,** and SQL Server cuts it off in a cast to `int`. Give it
    a type first: `cast(cast(x as decimal(19, 4)) as int)`.
- **An empty value can be checked wherever it stands,** in a column, a cast or a calculation. `coalesce(cast(quantity as float), 0)` gives 0 for
  it, and `count(cast(quantity as float))` leaves it out. A parameter of a recipe always has a value, so there is nothing to check.
  - **In a statement that a query server runs, a parameter can be empty,** and `{p} IS NULL OR quantity = {p}` gives every row then. On PostgreSQL
    this holds for a parameter of the type `text`, `int`, `float`, `bool` or `datetime` that is sent with its type. An empty one that is declared
    `date`, `decimal`, `bigint` or `timestamp` ends with an error there, and so does an empty one that is sent without a type and compared with
    a column that is not a text.
  - **There, a parameter without a type adds at a `+` beside a number and joins beside a text.** Up to translator 0.18.0 `cast(quantity + {p} as float)`
    could join: 1 and 5 gave 15, without an error. And `quantity < {p}` could count 2.5 as 2. Where the type cannot be told, as in `{p} + {q}`, the
    statement is refused and asks for it. So send the type with every parameter. Beside an exact amount in a `coalesce` or a `case` an `int` or a
    `float` can make the answer a `float`, of which the first 15 digits are sure; without a type the amount keeps them all.
  - **There, a `datetime` with a time of day beside a column of the type `date`** needs the form `{p} IS NULL OR day = {p}`, which finds the rows
    of that day. `day = COALESCE({p}, day)` finds none, for it compares the time too.
  - **There, a limit can be a parameter only if the query server puts its value in,** `LIMIT {n}`, `OFFSET {skip}`. A server that does not do so yet
    ends the question with `limit_by_name`; an older one loses the limit without a message and gives every row, or the first page. Write a
    number, `LIMIT 100`, for such a server, and always in a condition, `IN (SELECT … LIMIT 100)`.

`concat(left, right)` joins exactly two strings. It returns NULL if either operand is NULL;
cast numbers or dates explicitly before concatenating. Nest calls for more parts, for example
`concat(concat(substring(cast(:as_of as text), 1, 4), '-Q'), '4')`.
This scalar function is available in canonical and SQL bodies on PostgreSQL, SQL Server and Polars.

## Time

`:as_of` is the run's instant (a `timestamp`); it is never a parameter. A `:name` is a parameter the recipe declares
(typed by its `def parameter`) or a value the run binds — a column of the program's event, or the key under `port:
key`. Durations and dates combine as you would expect: `date ± days(…) | weeks(…) | months(…)` is a date,
`timestamp ± a duration` a timestamp, `date − date` a number of days; a duration compares with a number of its unit
(`days_open > :inbound_close`). Two rules keep the arithmetic honest:

- **Working days need the calendar.** `working_days(between: due, and: :as_of)` counts them; a working-days duration in arithmetic is `TTRP-TYP-001`.
- **An integer next to a date is read as days**, with a warning — write `:as_of - days(365)`, not `:as_of - 365`.

Two ops read time from the model (they are lowered to plain ops by the compile):

| op | keeps | meaning |
|---|---|---|
| `latest(by: as_of_date, per: item, warehouse)` | its input's columns | the last snapshot per `per:` key — `by:` is a date or the snapshot's surrogate date (an sk) |
| `within(sold_date, last: weeks(8))` · `within(placed_date, from: :as_of - months(24), to: :as_of - months(12))` | its input's columns | the rows whose date falls in the period, relative to `:as_of`; an sk works when the model leads it to the calendar (an entity with `semantics { role: event_date }`) |

Summing a snapshot measure (`semantics { measures: [{ attribute: quantity_on_hand, aggregation: last }] }`) across
its snapshot dates without `latest` first is the warning `TTRP-REC-050`.

## What the checker checks

**Key lineage and the mode verdict.** Every context is classified, never declared:

| class | when | |
|---|---|---|
| lookup | it reads no candidates port | a read of the model at `as of` |
| per-candidate | every row it produces carries the key and comes from exactly one candidate | |
| set-level | it reads the candidates but an op loses the key | needs a `window`, or runs in batch only |

The key survives a `filter`, `calc`, `sort`, `within`; a `latest` whose `per:` includes the key; a
`select`/projection that keeps the key column; an `aggregate` that groups by it.
A `limit` loses it. The first N rows of all the candidates keep one only while fewer than N others come
first, so "the 10 largest orders" picks a different set in a batch of 500 than for one order on its own event. Such a
context is set-level: declare a `window`, or restate the rank as a threshold. A `limit` over a lookup (the two highest
income bands) reads no candidate and is fine. A join keeps it when the other side is a **lookup** (rows of the model, none built from the
candidates): an `inner` join, a `left` or `semi` join with the candidates on the left, or a join whose other side
equates to the key — `on: left.order_number = right.order_number`, or `on: relation rel_order_line` from the key's
entity to the many side. Joining candidate rows with candidate rows on the key is the same candidate. Joining them
with rows built from the candidates — an aggregate of them, a set-level context, or the candidates on anything but
the key — is one candidate meeting the others, and the context is set-level. An `IN` or `EXISTS` subquery inside a
larger SQL `WHERE` cannot be followed; restate it as a join. The checker is conservative: what it cannot prove keyed
is set-level, and its message names the op that lost the key.

A recipe whose contexts are all lookups or per-candidate is **per-candidate** — any program may run it, for one key or
for all. A set-level context with a `window` makes it **set-level, windowed**; without one, **set-level, batch-only**.
`ttrp explain` prints the verdict, each context's class and the routes.

## Words that stay names

Every recipe word — `key`, `mode`, `detail`, `context`, `set`, `call`, `days`, … — is a *soft* keyword: outside its
place in the recipe block it is an ordinary name, so existing columns and variables keep working.

## Diagnostics

| id | when |
|---|---|
| `TTRP-PRS-003` | after an arrow, a `join` with another left table in its brackets, or a `load`: the rows before the arrow would be lost |
| `TTRP-PRS-006` | a header or switch value outside the listed ones (`mode: sometimes`) |
| `TTRP-PRS-007` | a nested recipe, a `target` role without a body, `because:`/`reason:` mistakes, a header written twice, a switch without routes, a route named `all`/`none`, an `out` port on a decision |
| `TTRP-PRS-008` | a named argument on a function that takes positional ones, or a name given twice |
| `TTRP-PRS-012` | the line `package <name>` after another line, a second time, inside a block, without a name, with a word of the model's language in it, or in a document without a recipe; on a Markdown page another package than the first lines name |
| `TTRP-PRS-013` | a name alone at the top of a document, or several on one line, as `imports hartland.model` for `import hartland.model`; also one left over behind a statement |
| `TTRP-PRS-014` | an argument that the step does not read: a second condition of a `filter`, an unknown name, one given twice, a kind of join that there is not; a word that is no step; a step with nothing in it; a `join` without `on:`; a step inside another one |
| `TTRP-CTL-009` | a step without a name whose rows nobody gets: in front of another step or of the decision's `switch`, or the last one where the output has its value by name |
| `TTRP-REC-000` | the recipe's shape: two recipes in a file, a `program` header beside one, no or two `candidates`, no or two decisions, an `in` port nothing feeds |
| `TTRP-REC-004` | the candidates do not project the key, or it has a type that a recipe does not take (`time` among them) |
| `TTRP-REC-005` | the candidates filter on the key — the program's port picks single keys |
| `TTRP-REC-010` | a set-level context without a `window` (a warning; an error under an on-event program), a `window` grouping by a column its rows lack, a decision whose switch reads rows not keyed |
| `TTRP-REC-011` | a batch program's schedule does not cover whole windows |
| `TTRP-REC-012` | a program with `port: key` runs a set-level recipe |
| `TTRP-REC-020` | a `:name` that is neither a parameter nor a value the run binds |
| `TTRP-REC-021` | `parameters:` names a `def parameter` the imports lack, one that several packages of the imports define, one without a value or without one of the [seven types](19-automation.md#parameters), or one no island uses (a warning) |
| `TTRP-REC-050` | a snapshot measure summed across its snapshot dates without `latest` (a warning) |
| `TTRP-REC-060` | an island writes (`INSERT`, `UPDATE`, `DELETE`, `MERGE`, `store`) — a recipe only reads |
| `TTRP-REC-070` | a decision declares an island of its own |
| `TTRP-REC-100…104` | a rule-set decision: an unknown rule set, an input that is missing, unknown or of another type |
| `TTRP-REC-105` | a shared context: no such query, no entity or several on it, a key column not bound or bound to one of another type; a query behind an entity that cannot be read |
| `TTRP-REC-106` | a given context with a body, without the key, with a column of a type that a recipe does not take (`time` among them), or read by something other than a rule set |
| `TTRP-REC-107` | an LLM call: unknown, a parameter not bound, unknown or of another type, a key of a type that a recipe does not take, or a template with a parameter that no template takes |
| `TTRP-REC-108` | a free-text answer read by a rule set |
| `TTRP-REC-109` | `write_may_follow_typing: true` on an answer that is not an item of a closed list |
| `TTRP-CAP-006` | a `union`, an `intersect` or an `except` in a recipe |
| `TTRP-RES-001` | a table that is not found, or a full name in the brackets of a step without its `load` |
| `TTRP-RES-005` | an entity that nobody has bound, or whose [binding](08-mapping.md) names no table, view, query or column of the model; also one that is read only through a query, and then the message says by which |
| `TTRP-SQL-016`, `-017` | a `GROUP BY` or an `ORDER BY` in a SQL island by something else than a column |
| `TTRP-SQL-019`, `-020` | `NULLS FIRST` or `OFFSET` in a SQL island |
| `TTRP-SQL-022` | two columns with one name in a `SELECT` or a `GROUP BY` of a SQL island that the `SELECT` does not name apart, or that name alone in `HAVING` |
| `TTRP-SQL-023` | a grouped `SELECT` or a `HAVING` in a SQL island that reads a column outside the `GROUP BY` and outside an aggregate |
| `TTRP-SQL-024` | an `ORDER BY` in a SQL island by a column that the `SELECT` does not give out |
| `TTRP-SQL-027` | a letter right behind a number in a SQL island, `1e5` or `1_000` |
| `TTRP-EXP-002`, `-004` | an expression as a key of `sort`, or without a name in a `select` |
| `TTRP-EXP-003` | a name that fits columns of two joined tables, where the join does not make the two equal |
| `TTRP-EXP-005` | a column of a joined table that does not have it, while another one has |
| `TTRP-EXP-006` | two columns of one name in a `select`, a `calc` or a grouping, or an aggregate that is called like another column of it |
| `TTRP-EXP-007` | a text with a blank at its end that the service compares with, in a statement that joins two databases or in a [rule set](21-rule-sets.md): it reads every text without such blanks, so nothing would be equal |
| `TTRP-EXP-008` | two whole numbers divided |
| `TTRP-EXP-009` | a `round` to digits that are no number in the text, of a value without known digits: a `float`, a quotient, an average |
| `TTRP-PD-011`, `-012` | in a TTR-pandas island, a `by:` that is something else than a column; an order that a recipe has not (`nulls: first`) |
| `TTRP-CUT-024`, `-025` | an `actions` block; a `turn` island |

## The bundle

`ttrp build` writes a folder: the SQL of every island, the generated catalog, a README and `manifest.json` of
`schemaVersion: 5`, `kind: recipe`. The schema is `schemas/bundle-manifest-v5.schema.json` in `org.tatrman:ttrp-emit`.

- `fingerprints` — the recipe's `text`, `values` (its parameters) and `labels` (its reasons).
  See [What a fingerprint covers](#what-a-fingerprint-covers).
- `uses` — every rule set, shared context, LLM call and list the recipe names, each with its own fingerprint. None of
  them is part of the recipe's.
- `files` — every file of the folder with its `sha256`.
- `tests` — the recipe's [golden cases](23-projects.md#golden-cases-of-recipes-workflows-and-llm-calls), the golden sets of its LLM calls, and every other YAML file in `tests/` beside
  the document that is no case of another piece.
- `recipe.decision` — the rule sets, the engine, whether there is an explanation, and the mode of each table. A rule set has
  `lists`: for each input that is an item of a closed list, the name of the list.
  Its `table` is what it decides by, as its author would write it: the inputs, the named values, the columns, the mode, each row
  with its number, its cells, its route, the reason with its `{fills}` and the values it sets, and `otherwise` for the `else`.
  Nested, shortened and named cells are written out, and `-` is a cell that always passes. An `if` has `form: "if"`, no columns
  and a row for each branch, with the condition as its one cell. The number of a row is the one that the explanation of a decision
  gives; find the row by it and not by the text, for the explanation can write the condition of an `if` with more brackets. The rule
  set's own fingerprint covers the table, so it is in no other one. It covers more than the table: the schemas of the sets and the
  rule sets that this one uses too, so it can change while the table stays.
- `recipe.roles.contexts[].shared`, `recipe.given`, `recipe.llmCalls` — the three forms above. An LLM call has the JSON schema
  its answer must fit: a template list's has the template `unknown` beside those of the model, without parameters, and every
  parameter may be null. A type is `text`, `int`, `decimal`, `date`, `timestamp` or `bool`: `smallint` and `long` are `int`,
  `money` and `real` are `decimal`, `bit` is `bool`, `datetime2` is `timestamp`.

### The verdict entity

The generated catalog holds one entity for the recipe's verdicts, `<recipe>_verdict`. It has one row per run, step, candidate and
matching row; `recipe.verdictSchema` of the manifest gives its name and its columns.

| attribute | |
|---|---|
| `run`, `step` | key: the run, and the step of the workflow that asked for the verdict |
| the key's columns | key: the candidate |
| `ordinal` | key: 0, 1, … among a candidate's rows; more than one only in a table of `mode: all` |
| `route` | the route; empty for a candidate that got none |
| `refused` | why the candidate got none; empty for one with a route |
| `as_of`, `verdict_reason` | the instant the run read the data as of; the route's `because:` |
| the named values | what the rule sets `set` |
| `parameters_fp`, `run_as`, `written_at` | the fingerprint of the parameters, the identity of the run, the time of the row |

Each column has a type that holds every value the recipe can write. A whole number that a rule set `set`s is a `bigint`, and so is a
key over a column that the model has as `bigint` or `long`; over an `int`, `smallint` or `tinyint` column it is an `int`. A number
with a point is a `decimal` without digits. A key that the candidates compute has the type of what it is computed from: `id * 10` is a
`bigint` where `id` is one. Where nobody can know the type, as with a function that is not TTR-P's, the build asks for it. Most of
these functions give text: `cast(trim(code) as text)`.

A key column or a named value cannot have one of these names (`TTRP-REC-000`), and a key column cannot be named `context`: a row of
a route's `detail:` names its context in a column of that name. In a recipe that names a rule set a key column cannot be named `because` or begin with
`ttr_` either. The case of a key column's name makes no difference. A route's `detail:` is in the manifest; no entity
is generated for those rows.

**A recipe can read its own past verdicts**, as `er.entity.<recipe>_verdict`, before the first build wrote the entity. Another
recipe's verdicts are read from its bundle's catalog.

Versions 3 and 4 are what older toolchains wrote. `ttrp build` with a [project](23-projects.md) writes the bundles of all its
documents.

## What a fingerprint covers

An approval is given to a fingerprint, so it holds until something changes that the piece reads, decides on or does.

- The `text` of a recipe covers its logic and its statements. The statements name entities, so the text also covers what these are
  bound to: the table, the view or the query, the binding's `whereFilter` with the saved queries it reads, and the column behind
  each attribute that a statement names.
- Where an entity is bound to a query, the content of the query is covered, and what the query reads itself, and so on through.
  Queries that read each other in a circle are an error.
- A shared query covers the same for its own text. The recipe that reads it does not: the shared query is approved on its own.
- Of an attribute that is covered, its type, `optional`, `isKey` and the column behind it count, and of that column its type and
  `optional`. The attributes of an entity's key are always covered. Where every attribute is read, their order counts too.
- An attribute that no statement names is not covered, so a new one asks for no approval, unless it has the name of an attribute by
  which two of the things that are read are joined, or of a key. A statement with `*` names every attribute, and so does a join
  that the compiler writes, of the entities it joins. In the text of a query a name counts wherever it stands as a word, and where
  the text does not show which attributes it reads, every attribute counts. A name written with escapes (`U&"…"`) is an error.
- A relation or a foreign key that is new or changed between two things a piece reads asks for its approval again, for a join
  without a condition takes its condition from there.
- Two different bindings of one entity or attribute are an error, and so is a binding of something that is read when its name
  leads to nothing in the model.
- The database schema that `modeler.toml` gives a table (`db-schema`) is not covered.
- A `description:` and a `label:` are never covered, nor is the file in which a definition stands. A connection is covered by its name.
