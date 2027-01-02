# Changelog

All notable changes to the published `org.tatrman:*` Kotlin artifacts are
recorded here. While versions are `< 1.0.0`, minor bumps may contain breaking
changes (see [`PUBLISHING.md`](PUBLISHING.md) → Semver discipline).

## Unreleased

### Fixed — `IN` over a list with an empty value loses no row (after translator 0.19.0)

**Look for questions and saved queries that ask whether an `IN (SELECT …)` is true or not true,** where the list can hold an empty value:

```sql
SELECT id FROM item WHERE (id IN (SELECT quantity FROM sale)) IS NOT TRUE
```

With one empty quantity this gave no row at all, without an error. It gives every item now whose id is not in the list. It was so in 0.19.0 and
before; we tried 0.18.0 and 0.19.0, on PostgreSQL and DuckDB. For SQL Server the same text was made, which we have not run.

- **The forms are** `IS NOT TRUE`, `IS NOT FALSE`, a `NOT` around `IS TRUE` or `IS FALSE`, `IS DISTINCT FROM TRUE`, and a `CASE WHEN id IN (SELECT …)`
  in a condition that asks for the `ELSE` side. Also with `NOT IN`, `= ANY` and a pair. In the select list `IS TRUE` and `IS FALSE` were empty in
  place of false.
- **A plain** `IN` **or** `NOT IN` **keeps its text,** and so does every question whose list can hold no empty value by your model.
- **Such a question gets another text now,** also where the list leaves the empty ones out with `IS NOT NULL`. A recipe or a report that reads a saved
  query with one has to be built again, and a recipe needs its approval again.
- **A saved query** with one in its select list, in `HAVING`, in the `ON` of a join or in `ORDER BY` is right only after the service has read it
  again.
- **If you run a query server, update in this order:** first every pod of the translate service, then the service that keeps your saved queries, so
  that it reads them again, and at the end empty the kept questions of `query`, or restart it. For up to an hour it answers with what the old version
  made of a question.
- **Refused now:** in the `ON` of a join, `IS NOT FALSE` and `NOT (… IS FALSE)` over an inner query that names a column of the query around it. They
  lost rows before.
- **Still wrong:** a fixed value before a list that is tied to the outer row, `(3 IN (SELECT b.quantity FROM sale b WHERE b.store = a.store)) IS TRUE`.
  Write `EXISTS (SELECT 1 FROM sale b WHERE b.store = a.store AND b.quantity = 3)`, and `NOT EXISTS` for `IS NOT TRUE`.

### Fixed — a fixed date in a step of a program runs on Polars (after grammar 0.23.8)

**Programs that passed `ttrp check` and ended in the run now run.** A fixed date could be written in two ways, and on Polars neither of them worked:

```
late  = orders -> filter(sold >= "2026-09-18")
known = orders -> calc { shown = coalesce(sold, cast("2026-09-18" as date)) }
```

Polars compares no date with a text and casts no text to a date. Now both give the rows that PostgreSQL gives, in `=`, `<>`, `<`, `>`, `<=`, `>=`,
`between` and `in`, and `cast(ordered as date)` reads a column of texts. The scripts have to be built again.

- **The forms are** `2026-09-18` and, for a timestamp, also `2026-09-18 10:30`, with seconds and up to six digits behind them, a `T` before the time and
  a `Z` after it. Any other text, such as `18.9.2026`, `today` or `2026-09-18 10:30+02:00`, is refused on Polars with the new `TTRP-TYP-004`, by the
  build, `ttrp check` and the editor. So is a time of day beside a date that has none. On PostgreSQL these texts are left to the database.
- **In a column of texts** such a value ends the run on Polars. The error names the column and the number of such texts, and not the texts.
- **On PostgreSQL and SQL Server** `coalesce(sold, cast("2026-09-18" as date))`, and a `case` with such values, ended the build with `TTRP-EMT-004`. They
  are built now.
  Programs that were built before keep their SQL.

**Programs on Polars that gave an answer are refused now:** `cast(quantity as date)` took a whole number as the days since 1970, and `cast(sold as int)`
gave these days. PostgreSQL ended with an error. Every engine refuses the two now, with `TTRP-TYP-002`, where the type of the column is known.

- **On SQL Server** `cast(sold as int)` of a column of the type `datetime` gave the days since 1900, and is refused now too. Write it in an SQL text that
  the database runs: `DATEDIFF(day, '1900-01-01', sold)`. The cast counted a time after noon as the next day, and `DATEDIFF` does not.
- **A column of texts beside a date,** `sold = ordered`, ended the run on Polars and on PostgreSQL and is refused for them now. Write
  `sold = cast(ordered as date)`. SQL Server casts such a column by itself, so nothing changes there.
- **Not repaired:** a text as the second value of a date, `coalesce(sold, "2026-09-18")`. On Polars it makes texts of the dates, and on PostgreSQL the
  build ends. Write the cast.

### Fixed — a number beside a date in a step of a program is refused (after grammar 0.23.8)

**Programs on Polars that gave an answer are refused now,** with `TTRP-TYP-003`, by the build, `ttrp check` and the editor. Polars takes a date beside a
whole number as its days since 1970, without an error:

```
late = orders -> calc { shown = coalesce(sold, 0) }
none = orders -> filter(sold > 0)
```

`shown` was 20455 for 2026-01-02, and `none` had every order with a date after 1970. On PostgreSQL the same programs ended with an error, in the build or
in the run. Now both say the same, with the piece and its place.

**On SQL Server this refuses steps that ran,** where the column is a `datetime`: that database reads a number there as the days since 1900-01-01, so
`coalesce(at, 0)` made 1900-01-01 out of an empty value, without an error.

- **Which places:** the two sides of `=`, `<>`, `<`, `>`, `<=`, `>=` and `between`, in a `filter`, in a condition and as the keys of a join; a list after
  `in`; the values of a `case` and of a `coalesce`. A timestamp and a time count as the date does.
- **What to write instead:** another date, `coalesce(sold, ordered)`, or no second value, and an empty date stays empty. To find the empty ones, write
  `sold is null`. Where a whole number `n` in your data does stand for a day, make a date of it in an SQL text that the database runs:
  `DATE '1970-01-01' + n` on PostgreSQL, `DATEADD(day, n, '1900-01-01')` on SQL Server, with the day from which your numbers count.
- **The types come from** the schema of a file, the model, a cast and the steps before, also from one container to the next. Where nothing says the type
  of a column, nothing is refused.
- **An SQL text** is meant where its container is on Polars. On a database the text runs as it is written, and the database refuses it.
- **Nothing changes** for a text beside a date or a number, a boolean beside a number, and `sold + 1`. Recipes are not meant.

### Added — an attribute of a model can hand over its physical type (after translator 0.19.0)

**For whoever builds a `ModelHandle`.** Nothing changes until yours hands over a type: every text stays as it was.

`ModelAttribute` has a last field `physicalType`, as `ModelColumn` has. A decimal in the database is only a `FLOAT` in the model, so
`SUM(COALESCE(amount, 0))` over an entity cast each amount to a float, and 0.1 + 0.2 was 0.30000000000000004. Fill the field with
`PhysicalType(PhysicalType.Kind.DECIMAL, 38, 10)`, or without digits, and give the column the same. Then:

- **The text over an entity is the one over its table,** without that cast. This goes too for an entity over a saved query, a logical query, or a
  query that reads another one. Where a `SavedQueryBody` comes with `outputColumns`, their types are read as before.
- **An empty column beside such an amount in a `UNION`** is a decimal, as in `SELECT NULL AS r … UNION ALL SELECT amount …`. It was a float, and the
  database made the whole column one. This goes for tables too. Beside a number that is written in the question it stays a float.
- **The digits you hand over cut nothing.** They are in no text that makes a value, so a column with 18 decimals keeps them all.

Compile the code again that builds a `ModelAttribute`.

**What stays a float or has fewer digits:**

- A parameter that is sent as `float` beside an amount in a `COALESCE` or a `CASE` still makes the answer a float.
- Of a number that is written in the question, the first 15 digits are sure.
- On SQL Server a quotient such as `SUM(COALESCE(a, 0)) / SUM(COALESCE(b, 0))` is divided as a decimal now, as `SUM(a) / SUM(b)` always was, and can
  have fewer decimals than the float had. Write `CAST(SUM(COALESCE(a, 0)) AS FLOAT) / …` where you need them.
- Recipes and reports do not hand over a type, so nothing changes there.

**On DuckDB a comparison can end with an error now,** `Casting value … to type DECIMAL(38,19) failed`. An amount and the number it is compared with need
38 digits or fewer together: those of the amount before the point, and the decimals of the number.

- **A number in quotes,** `amount = '0.1'` or `amount > '0.05'`, is written with 19 decimals, so an amount of 20 digits before the point is too long.
  Write it without quotes: `amount = 0.1`.
- **A list of pairs,** `(amount, quantity) IN ((0.1, 4), (7, 3))`, with an amount that has nearly 38 digits before the point. Write
  `(CAST(amount AS DOUBLE), quantity) IN (…)`; the amount is compared as a float then, as before.

## Grammar 0.23.8 and translator 0.19.0 — 2027-01-02

**If you run a query server, update in this order:** first `query` and the `compile` tool of `query-mcp`, which put the value of a limit in, then every
pod of the translate service, then the service that keeps your saved queries, so that it reads them again: a saved query with a `LIMIT {n}` has lost it
in the form that is stored. At the end empty the kept questions of `query`, or restart it. For up to an hour it answers with what the old version made of a
question. The names and the way back are in the changelog of ttr-server.

**The next four entries are on parameters that are sent without a type.** Who sends the type with every parameter has only the pairs with `=` to look
at. Where a type is missing and cannot be told, the question is refused now, and the message names the parameter:

- `{p} + {q}`, also for two texts, `name = {first} + {last}`;
- a parameter that an inner question selects, with a `+`, or with a `*` or a `/` beside whole numbers only: `quantity * a.most`, also
  through a `COALESCE`, as in `COALESCE((SELECT {p}), quantity) / 2`, with an empty value too;
- `quantity IN (SELECT {p})` with a whole number on the left, also through a `COALESCE`, and the same as a pair,
  `(quantity, store) IN (SELECT {p}, {q})`, also with `VALUES`, and with an empty value too.

So send the type with every parameter, for example `int`, `float` or `text`.

**One exception: beside an exact amount in a `COALESCE` or a `CASE`.** A parameter that is sent as `int` or `float` can make the answer a float there, as
before, and then only its first 15 digits are sure. Without a type the amount keeps them all. The tool `query` of `query-mcp` gives a number its type by
itself, and sends a `decimal` as a `float`, so there it goes for a number that you send alone too.

### Fixed — a condition in an inner query of an inner query is kept (after grammar 0.23.7 and translator 0.18.0)

**Look for questions and saved queries with an `EXISTS` within an `EXISTS`,** where the outer one of the two names no column of the query around it:

```sql
SELECT id FROM item WHERE EXISTS (SELECT 1 FROM shop s WHERE EXISTS (SELECT 1 FROM sale b WHERE b.shop = s.id AND b.quantity > 100))
```

It gave every item, also where no sale has more than 100, and there was no error. The condition was missing in the SQL text that was made. It was so in
0.18.0 and before, as far as we have asked (0.14.6), on every database.

- **Look first at those whose condition decides who may see a row.** The condition that somebody wrote was lost. Row rules that `ttr-server`
  puts on the tables of a plan are not lost.
- **The same with** `NOT EXISTS`, which gave no row; with `1 IN (SELECT 1 …)` and `NOT IN`; with `SELECT DISTINCT 1`, and with a `GROUP BY` of fixed values or
  parameters only, over a condition that reads another table, or beside a `LATERAL`. Where nothing was found, those gave one row, and they give none now.
- **Such a question gets another text now.** So does a recipe or a report that reads a saved query with one: build it again, and a recipe needs its
  approval again.
- **Some are refused now,** with `is not distinct from` in the message: those with a total or a `NOT IN` inside, such as
  `EXISTS (SELECT 1 FROM shop s WHERE (SELECT MAX(b.quantity) FROM sale b WHERE b.shop = s.id) > 100)`. Their condition was missing as well. Write a join with
  a grouped query in its place: `EXISTS (SELECT 1 FROM shop s JOIN (SELECT shop, MAX(quantity) AS most FROM sale GROUP BY shop) t ON t.shop = s.id WHERE
  t.most > 100)`.

### Fixed — a parameter in a pair keeps its decimals (after grammar 0.23.7 and translator 0.18.0)

**Look at the questions, recipes and reports that compare a pair with a parameter,** as in `(quantity, store) = ({p}, 5)`. 2.5 beside a whole number
counted as 2, and the answer was wrong without an error.

- **With `=` also where the parameter is sent with its type:** a declared `float` was compared as a whole number too. Such a question gets another
  text now. So does a recipe or a report that reads a saved query with one: build it again, and a recipe needs its approval again. To find such a
  query, search your model for `) = (`, with or without spaces and across a line end; it is one if a parameter in braces stands in either pair.
  - **A text in such a pair that is sent with its type** is compared without regard to upper and lower case now, as `name = {p}` always was:
    `(name, quantity) = ({p}, 2)` with CD finds cd. Without a type the case counts, in both. The tool `query` of `query-mcp` gives a text its type by
    itself, so there CD finds cd also where you send the text alone.
  - **A date in such a pair beside a value with a time of day:** on PostgreSQL `(sold_on, quantity) = ({p}, 2)` with `2026-12-01T10:30:00` finds the rows
    of 2026-12-01 now, as `sold_on = {p}` always did. Before, such a pair found none.
  - **A value of another kind than the column** is no longer cast to the type of the column there, and PostgreSQL ends with an error, as it does for
    `quantity = {p}`: a number or a date that is sent as a text, or a number beside a text column or a yes/no column. Send it in the kind of the column.
- **Without a type also with `<>`, `IN` and `NOT IN`,** against a list of pairs and an inner question. Each value is taken as it is sent now. Some lists
  with more than one pair were refused and are answered now.

Every other recipe and report keeps its text.

### Fixed — `COALESCE` and `CASE` with a parameter without a type (after grammar 0.23.7 and translator 0.18.0)

Questions behind a query server are concerned. No recipe, program or report has to be built again.

- **Beside numbers and yes/no values, `COALESCE(quantity, {p})` and a `CASE` with such a parameter** have the type of the other values now. Those were
  cast to texts before, and PostgreSQL and DuckDB ended with an error in most of these questions. A 2.5 keeps its decimals beside whole numbers, and an
  amount keeps all its digits. Whole numbers among themselves are still divided as whole numbers. Beside an amount PostgreSQL also takes a number that is
  sent as a text.
- **They sort as numbers now,** and `COALESCE({p}, amount) * 2` and a `SUM` of it are exact. Sorted as texts, 10 came before 9. So an `ORDER BY`
  or a `MAX` over one can give another answer, and the new one is right.
- **As without a parameter, now also with an empty value that is sent without a type:**
  - An exact amount beside a float loses digits, `COALESCE({p}, amount, price)`.
  - A yes/no value beside a number or a date is an error, `COALESCE(COALESCE({p}, open), 0)`.
  - `SUM(COALESCE(quantity, {p})) / 2` is divided as whole numbers, as `SUM(quantity) / 2` is, where the empty value reaches PostgreSQL without any type.
    With our query server the answer stays as it was.
- **A text that is no number is an error beside an amount or a whole number,** `COALESCE({p}, amount)` with `n/a`, where it comes without a type. The tool
  `query` of `query-mcp` gives it the type of a text, and there the answer stays as it was.
- **`NULLIF({p}, quantity)`** compares the value as it is sent, and a product or a quotient with it keeps its decimals. 2.5 was taken for a 2 there. On
  DuckDB `amount - NULLIF({p}, quantity)` with 2.5 is a float.
- **A parameter that stands beside a number in one place and beside a text, a date or a yes/no value in another** is left as it was in all of them, if
  one of the places is a `COALESCE` or a `CASE`: an empty value has one type for the whole question. Two things are better there: a comparison with a
  whole number keeps the decimals of a 2.5, and a sum is a sum. In a product or a quotient with a whole number 2.5 still counts as 2. Send its type.
- **A range with a default, `price BETWEEN COALESCE({p}, 0) AND 100`,** is answered with `{p}` declared as `decimal` too. It ended with an error about
  `Double` and `BigDecimal`, and so did other pairs of conditions on one column with decimals, where one has such a default and one a number.
- **`ROUND(COALESCE({p}, price), 1)` beside a column that is a float in the database** ends with an error on PostgreSQL, as `ROUND(price, 1)` does. An empty
  value was answered before. Write `ROUND(CAST(COALESCE({p}, price) AS DECIMAL(18, 4)), 1)`. Beside an amount a `{p}` without a type needs no cast.
- **Beside a date or a timestamp nothing changes:** a date that is sent without a type ends with an error there. Send the type with it.
- **A parameter that an inner query selects,** as in `COALESCE(x.v, amount)` with `(SELECT {p} AS v) x`, is a number with up to 19 digits on either side
  of the point there. A larger one ends with an error. Write the parameter into the `COALESCE` itself, or send its type, and the answer can be
  a float then, see above.
  The same holds for an amount that the inner query selects with it: `COALESCE(amount, (SELECT COALESCE(MAX(x.amount), {p}) FROM sales x))` ends with an
  error for an `x.amount` with more than 19 digits before the point.
- **Not repaired: `{p} * {q}` on DuckDB,** where neither has a type. It ends with an error there as soon as the product is 1 or more, or is compared with
  a column. Send the types with the values. PostgreSQL gives the right product.

### Fixed — a `+` with a parameter without a type adds: it could join texts until now (after grammar 0.23.7 and translator 0.18.0)

**Look at the questions behind a query server that have a `+` with a parameter that is sent without a type,** or with a type that the translator does
not know. The number could be joined as a text, and the answer was wrong without an error: `CAST(quantity + {p} AS FLOAT)` with 1 and 5 gave 15, not 6,
and `WHERE quantity + {p} > 8` compared with 15 too. `ttr-translator` did so in every version that we tried, from 0.14.5 on. A parameter that is
sent with its type is not concerned.

- **Beside a number the parameter adds,** also inside `COALESCE`, `NULLIF`, `CASE`, `IIF`, `ISNULL`, `CHOOSE`, `MAX` and `MIN`.
- **Beside a date it adds days,** in the same way as one that is declared `int`. That is for SQL Server: PostgreSQL has no function of that name and
  ends with an error, where the date and the number were joined before.
- **Beside a text it joins,** as before. So does a parameter that is declared `text`, `nvarchar` or another type of text, also beside a number.
- **Where the type cannot be told, the question is refused,** see the list above. It joined before, which was right for two texts.

It works for a question as soon as the query server has this version and its kept questions are emptied, see above. No recipe has to be built again for
it.

### Fixed — a parameter without a type keeps its decimals beside a whole number (after grammar 0.23.7 and translator 0.18.0)

**Look at the same questions for a comparison, a product or a quotient.** Where something else in the statement needed the type of a parameter, such
as `name || {t}`, `ttr-translator` cast the parameter to the type of the column, and 2.5 counted as 2 without an error.
No recipe, program or report has to be built again.

- **Comparisons lost rows or found too many:** `quantity < {p}` left out the 2, and `quantity = {p}` found it. The same goes for `<=`, `>`, `>=`, `<>`,
  `BETWEEN`, `IN`, `IS DISTINCT FROM` and `CASE quantity WHEN {p}`.
- **`quantity * {p}` and `quantity / {p}`** gave 4 and 1 for 2 and 2.5. They give 5 and 0.8 now.

The value is taken as it is sent now, as it was in a statement that has nothing else in it. Outside of a pair, a comparison with a text or a date stays
as it is, and so does every parameter that is sent with its type. A pair with `=`, `(quantity, store) = ({p}, 5)`, has an entry of its own.

- **A parameter that an inner question selects** keeps its decimals in a comparison too, as in
  `WITH a AS (SELECT {p} AS most) SELECT … WHERE quantity < a.most`. It may have 19 digits before the point there.
  A longer one ends with an error, as it did before at most comparisons, and now also at a `BETWEEN`. Send the type with such a value; of a `float`
  only the first 15 digits are sure.
- **What is refused now,** see the list above, was right there for whole values, and 2.5 counted as 2.
- **A number that is sent as a text** is no longer cast to the type of the column, and PostgreSQL ends with an error. Send it as a number.

### Fixed — with two tables that share a column name, a column could be read from a third one (after translator 0.18.0)

**Values change, without an error before, on every database.** Where a question joined two tables that both have a column `id`, the second `id` could be
read from another part of the question, which has a column of its own with that name and a number behind it, such as `id0`. Such a name does not have to be written by anybody: an inner query that uses
the `id` of both tables is enough.

- **To find them,** look for questions and saved queries with a join of two or more tables that share a column name, such as `id`, and with one of these:
  - an inner query that uses that column of both tables, in `EXISTS`, `NOT EXISTS`, `IN` or as a value:
    `… FROM orders o JOIN shipments s ON s.area = o.area WHERE EXISTS (SELECT 1 FROM visits v WHERE v.id > o.id AND v.id <= s.id)`
  - a table or an inner query with a column whose name is the shared one with a number behind it: `id0`, `name0`, or `id1` where three tables
    share `id`.
- **What was wrong:** the second table's column, wherever the question uses it: in its list, in `WHERE`, `ON`, `GROUP BY` or `ORDER BY`. It was empty or
  the value of another row, and rows could be missing or too many.
- **In the plan,** such a column has the mark `$J` in `source_alias`, or in `alias` inside the condition of a join. No other plan changes. An older translator
  does not know the mark and takes the column by its name, as before.
- **Nothing changes** for a plan that you write yourself: a name such as `id0` above a join is the column of that name in a table there, if one has it.
- **What to do:** nothing in the question. Where you keep the SQL that was written for it, a plan or a built bundle, make it again, and run again what you
  have kept of its results.

### Fixed — an inner query for each row, in the list of a select over another select: its neighbours were read from the wrong column (after translator 0.18.0)

**Values change, without an error before, on every database.** Where a select reads a `WITH` or a select in brackets, and its list has an inner query that
depends on the row, the other columns of the list could be taken from another column of the table:

`SELECT x.i, x.q, (SELECT MAX(s.qty) FROM sale s WHERE s.grp = x.g) AS r FROM (SELECT qty AS q, grp AS g, id AS i FROM item) x`

- **To find them,** look for questions and saved queries with an inner query in the list of a select, `(SELECT … WHERE … = x.…)`, and with one of these in
  its `FROM`:
  - a `WITH` or a select in brackets that names its columns in another order than the table, or leaves one out in the middle;
  - a join with a calculation in its `ON`, as `ON b.id = a.id + 1`.
- **What was wrong:** the other columns of that list, each replaced by the one that stands at its place in the table. The value of the inner query itself
  was the right one. A filter, a sort, a `LIMIT` or a sum outside then took the wrong column too, and so other rows. Where the order is that of the table,
  nothing was wrong.
- **Some of them ended with an error,** such as `ArrayIndexOutOfBoundsException`, and are answered now.
- **What to do:** nothing in the question. Where you keep the SQL that was written for it, a plan or a built bundle, make it again, and run again what you
  have kept of its results.

### Fixed — a number beside a date in `COALESCE` and `CASE` is refused (after grammar 0.23.7 and translator 0.18.0)

**Look for questions and saved queries that write a whole number where a date is empty,** as in `COALESCE(sold, 0)` or `CASE WHEN open THEN 0 ELSE sold END`.
They were answered with the day 1970-01-01 for the 0 and 1970-01-06 for a 5, on every database and without an error. Now they are refused when they are
read, and the message shows the piece of the statement.

- **To find them,** search your SQL for `COALESCE(` with a whole number among its values, and for `THEN` and `ELSE` with one. It is such a form if
  another value there is a date, a date with a time or a time. A column or a parameter that is a number counts as the 0 does.
- **What to write instead:** a date, `COALESCE(sold, DATE '2026-01-01')`, or no second value at all, and an empty date stays empty. To get a text, write
  each value as a text: `COALESCE(CAST(sold AS VARCHAR), '0')`.
- **A parameter** beside a date is refused if it is declared a number, and beside a number if it is declared a date. Most of these questions ended with
  an error on PostgreSQL. `COALESCE({p}, 0)` with a date was answered as long as the parameter had a value, and gave 1970-01-01 without one. Declare the
  type that the other values have. Without a type nothing says that a date will come, and the database refuses it.
  With an empty parameter that is sent without a type, `COALESCE({p}, sold, 0)` was answered with texts, and is refused now too.
- **Nothing changes** for `COALESCE(quantity, 0)`, for `sold + 1`, for a number of days as in `COALESCE(DATEDIFF(day, sold, paid), 0)`, and where one of
  the values is a text. A number with a point beside a date was refused before. The message says now what to write.

### Fixed — a type in braces in the schema of a file is that type (after grammar 0.23.7)

**Values change, on Polars and on PostgreSQL.** Where the schema of a file says `a: { type: int }`, the column was read as a text, and nobody said so. A
comparison of two such columns, a `min` or a `max`, a sort with a limit, a group, a `distinct` or a `+` could be wrong without an error: as texts, 9 is
more than 10, `01` and `1` are two groups, and on Polars 10 + 9 is `109`. Other programs ended with an error in the run, such as a sum or a join with a
whole number. Now `{ type: int }` is the same as `int`.

**Which schemas are meant:** a `def schema` inside a `def storage` in a world, with braces around the type of a column:

```
def storage files { type: local_dir, path: "/data/files", def schema orders { id: int, amount: { type: float } } }
```

- **To find them,** look in your worlds: `grep -rnE 'def schema.*[:= ] *\{ *(type|length|precision)' --include='*.ttrm' .`, and by eye where such a schema
  is written over several lines. Nothing changes for `{ type: varchar, length: 40 }` and for other texts.
- **Always right, and not meant:** `def schema s { columns: [def column a { type: int }] }`, and every `def column a { type: int }` of a table. No file is
  read by these.
- **An export changes too.** Such a column is written as a number, a date or a boolean now, and not as a text any more.
- **Who used such a column as a text declares it as `string`,** and it stays the text that it was. Otherwise `007` is 7 and `10.50` is 10.5 now, also in a
  display, in an export and in `cast(a as string)`, and no error says so. Other programs end with an error: `a = "10"` in the run on Polars, `length(a)`
  and `upper(a)` in the run on both engines, and on PostgreSQL `concat`, `substring` and a `coalesce` or a `case` with a text, many of them already in
  the build (`TTRP-EMT-004`). A word in the file, such as `NA`, ends the run too.
- **A decimal with its digits,** `{ type: decimal, length: 19, precision: 4 }`, was read as a decimal before too. Now a step on PostgreSQL can compute
  with it; the build had ended with `TTRP-EMT-004`. And a `def schema` of the program with `decimal(19, 4)` is the same type, and is no longer refused
  with `TTRP-SCH-004`.

The scripts have to be built again.

### Fixed — two whole numbers divided in a step keep what follows the point on PostgreSQL (after grammar 0.23.7)

**Values change on PostgreSQL.** In a step of a program `5 / 2` was 2 there and 2.5 on Polars, without an error. It is 2.5 on both now. So a `filter`,
a `join`, a sum or a `round` over such a quotient gives other rows or numbers than before. Look at the programs with a `/` in a step on PostgreSQL:

```
k = orders -> calc { share = quantity / 2 }
r = filter(k, share > 2)
```

- **Who wants a whole number** writes `cast(quantity / 2 as int)`. That rounds and does not cut off, on both engines, and a half goes to the even
  number: `5 / 2` becomes 2 and `7 / 2` becomes 4.
- **The quotient is a `number` for the check.** A display whose column is an `int` refuses it with `TTRP-DSP-002`. Such a program was built until now,
  also for Polars. Cast the quotient, or make the column a `decimal`.
- **A column without a type is refused** where a step on PostgreSQL divides it and the other side may be whole too: `TTRP-EXP-010`, in the build, in `ttrp
  check` and, from its next version on, in the editor. It happens where the schema of a file has a word for a type that the compiler does not know. Cast the column.
- **A column that the model calls only `number`** may be a whole number in the database, and then `5 / 2` is 2.5 there too. Where it is a decimal or a
  float, the quotient is the one that it was; only two columns of the type `real` give more digits now.
  **A run can end with an error where it gave 0:** a quotient of whole numbers below 0.0001, such as 1 / 30000, can have more than 20 digits after the
  point, and then it does not fit, as it has always been for a decimal. So can such a quotient below 1 that is multiplied by a decimal, `a / b * 1.21`.
  The error names the column. Round the quotient, `round(a / b, 6)`. In a program of steps the error now says what to write there.
- **Nothing changes** where one side has a point, in an SQL text, which the database runs as you wrote it, in a recipe, and on SQL Server, where a step
  still gives 2. The sum of a `bigint` is an exact decimal on PostgreSQL, so its quotient stays one.

The scripts have to be built again.

### Fixed — a float is rounded in a step on PostgreSQL as on Polars (after grammar 0.23.7)

`round(amount, 2)` of a `float` ended the run on PostgreSQL, which has no such function for it, and `round(amount)` took the even number on a half, 2.5 to
2. Both give what Polars gives now: a half goes away from zero, 2.5 to 3. A `float` is rounded as the float that it is, so 130.325 with two digits is
130.32; as a `decimal` it is 130.33. A `decimal` and a recipe are rounded as before.

The scripts have to be built again.

### Fixed — a `LIMIT {n}` and an `OFFSET {skip}` stand in the plan: they were lost until now (after grammar 0.23.7 and translator 0.18.0)

In SQL with parameters both were lost without a message, on every database: `LIMIT {n}` gave every row, `OFFSET {skip}` always the first page, and a
limit in an inner query every row of it. The plan carries them by their names now. A limit or an offset gives its parameter no type: in
`price = {n} … LIMIT {n}` the plan names the type of `price` for an `{n}` that is sent without one.

**Who has to do something:**

- **Whoever reads plans with the protocol `org.tatrman.plan.v1`.** `LimitOffsetNode` has two new fields, `limit_parameter` and `offset_parameter`,
  beside `limit` and `offset`. Put the value into `limit` or `offset` and clear the parameter before the plan runs. A reader that is built with an
  older version does not see them and loses the limit without a message.
- **Whoever runs a query server.** Its `query` and its `compile` tool have to put the values in. With this translator and a server that does not do so
  yet, a question with such a limit ends with the code `limit_by_name`. So the order above counts.

**What is refused, with the code `limit_by_name`:**

- **SQL, or another text, from a plan that still has a parameter there.** The message names it.
- **A parameter as a limit in a condition or a value,** `IN (SELECT … LIMIT {n})`. It was refused before too, with a message that named neither the
  limit nor the parameter. Write a number there.
- **A `?` without a name as a limit or an offset.** Give it a name, or write a number.
- **A plan with a number and a parameter for the same clause.**

### Fixed — a container on PostgreSQL reads a loaded table from its own schema (after grammar 0.23.7)

**Look at the programs on PostgreSQL that load a table of the model in front of a container.** The container looked for the table by its name alone.
Where another schema stood first on the search path and had a table of that name, that one was read, and the run ended without an error.

- **A container with steps reads the table from the `db-schema` that `modeler.toml` gives it** under `[schemas.<name>]`, in front of the container and
  inside it. The search path does not matter any more.
- **Without a `db-schema`** the name stands alone as before, and `ttrp check` and the build warn of it at the `load` (`TTRP-MOV-008`), and the
  editor, from its next version on.
- **An SQL text keeps its own words.** The same warning tells it where it reads a loaded table without the schema that the model knows.
  [Page 25](docs/manual/en/25-engines-and-targets.md#from-one-container-to-the-next) has the rules.

**Who has to change something:**

- **Look at `db-schema` in `modeler.toml` before you take this version.** The compiler did not read it until now. It has to be the name of the schema in
  the database, in its upper and lower case. With a wrong one the run ends with an error that names the schema and the table.
- **A `[schemas.<name>]` that cannot be read,** such as a `db-schema` that is no text, is an error when a project is checked or built, as it is for
  the metadata tools. Where some schemas of a project have a `db-schema` and others none, the check of the project gives a notice.
- **Three forms of a `load` that a step of the same container reads are refused,** with their place: a table without a `db-schema` beside an input or a
  file of its name, where the step read that one; an entity that stands for a query; and an entity that calls a column otherwise than its table. The
  last two looked for a table with the name of the entity.

### Added — a warning of rows that nobody brings (after grammar 0.23.7)

`ttrp check` and the build warn where a program builds and nobody brings the rows (`TTRP-MOV-007`), at the place of the input or the `load`, and the
editor, from its next version on. [Page 25](docs/manual/en/25-engines-and-targets.md#from-one-container-to-the-next) has the list.

- **An input that no arrow leads to:** on Polars the run ends with an error. On PostgreSQL the database reads its own table of that name, which was
  silent until now.
- **A table before or inside a container on Polars, also one with a `schema:`, and a file whose `schema:` stands in the program:** the run ends with
  an error.

Also:

- **A file that is loaded in front of a container on Polars is read by that container.** Until now the program built, and its run ended with an error.
  Two containers that take one file read it twice, once each.
- **A file is read by the `schema:` of its own storage.** Until now it was the first schema of that name in the world, also that of another storage.
- **A file that has no `schema:` of its own storage is refused in a container on PostgreSQL** (`TTRP-MOV-005`), with its place: where the `schema:`
  stands in the program alone, or in another storage of the world, and where there is none, `load(files.sales_csv)`. The script made no table of such
  a file. Handed on whole, it was the database's own table of that name that was read, without a word, or the run ended with an error. Only with a
  schema of another storage was the file read until now. **Who has to change something:** whoever has such a program declares the columns as a
  `def schema` of the file's storage in the world.
- **A `schema:` that stands in the program and, with other columns, in the file's storage is refused** (`TTRP-SCH-004`), on Polars and on PostgreSQL.
  The check took the columns of the program and the run those of the storage, so a sort or a comparison could give other rows without a word. **Who
  has to change something:** whoever has such a program gives its schema another name, or leaves it out. Two that are equal are no error.
- **`ttrp build` of one file prints the warnings of the compile on stderr,** all of them, as `ttrp build` of a project does. Its stdout is the same.
- **Two containers, and two inputs of one container, whose names differ in case alone are refused** (`TTRP-CTL-007`). On many computers they are one
  file, and one could read the rows of the other. **Who has to change something:** whoever has such names gives one of them another name.

### Fixed — an average over a window keeps its decimals: it was cut off on PostgreSQL until now (after grammar 0.23.7 and translator 0.18.0)

**Look at the questions behind a query server that have `AVG(…) OVER (…)` of a whole number, on PostgreSQL.** The average was cut off and the answer was
wrong without an error: 3 for 3 and 4, where 3.5 is right. It is the first of the four "Known limits" below, and all four are repaired.

- **`AVG(quantity) OVER (…)` gives 3.5 now,** also inside a calculation, a `CASE`, a `COALESCE` or a `ROUND`, and in an inner question.
- **`CAST(AVG(quantity) OVER (…) AS INTEGER)` can give another whole number:** 3.5 was 3 and is 4, for the cast rounds and nothing is cut off before it.
- **An average of decimals ended with `numeric field overflow`** where the sum was too long for the type of the column. It does not any more.
- **On SQL Server the average of whole numbers is a whole number, as before.** That is its own rule, with a window and without. So one question gives
  3.5 on PostgreSQL and 3 on SQL Server. Write `AVG(CAST(quantity AS DECIMAL(19, 4))) OVER (…)` to have the decimals on both.
- **Digits that can move:** on DuckDB the last digit of an average of decimals over a window, -30988.320000000003 is -30988.32 now. On SQL Server a
  running average of decimals, one with an `ORDER BY` in the window, has 6 digits after the point where it had 13. That is SQL Server's own rule for an
  average; we have not run it there.

Until the kept questions are emptied, they still have the old average. No program and no recipe is concerned, for neither takes an `OVER`.

### Fixed — totals beside single rows, and unions of three parts, on SQL Server (after grammar 0.23.7 and translator 0.18.0)

SQL Server refused two things that we wrote, and the question ended with an error. Questions behind a query server are concerned. No recipe and no program
has to be built again.

- **A total over a window without `ORDER BY`,** `SUM(x) OVER ()` or `COUNT(*) OVER (PARTITION BY g)` (error 10756). We wrote a frame over all rows, and SQL
  Server takes a frame only beside an `ORDER BY`. Without one it means all rows, so the frame is left out. A frame that an author wrote over a part of
  the rows stays, and SQL Server still refuses it without an `ORDER BY`.
- **A `UNION` or a `UNION ALL` of three or more parts** (error 156). The brackets around the first ones have a name now.

Both are checked by the text that goes out. We have not run the new texts on a SQL Server yet.

### Changed — a window with `EXCLUDE` is refused (after grammar 0.23.7 and translator 0.18.0)

`EXCLUDE CURRENT ROW`, `EXCLUDE GROUP` and `EXCLUDE TIES` in a window were dropped without a word, so the rows that should be left out were counted. Such
a question is refused now, and the message names the word. For a sum without the row itself write `SUM(x) OVER (PARTITION BY g) - x`; where `x` can be
empty, `COALESCE(x, 0)`. Questions behind a query server are concerned. No recipe and no program has to be built again.

### Fixed — the rows of an SQL text on PostgreSQL were lost without a word (after grammar 0.23.7)

**Who has to install something:** whoever sends the rows of an SQL text on PostgreSQL to a `display` or a `store`, or runs a program that is one SQL
file. That needed `psql` alone and needs `python3` too now, with `pyarrow` and `adbc-driver-postgresql` 1.13.0 or newer.

Check, build and run ended without an error, and nobody had written the file:

- **The rows of an SQL text on PostgreSQL** reach a `display` and a `store` now, and so do those of a program that is one SQL file. `psql` had printed
  them into the log of the run. A script asks the database for them, so the text
  [runs twice](docs/manual/en/25-engines-and-targets.md#the-rows-of-an-sql-text-on-postgresql).
- **What runs `after` such a text waits for everybody who asks the database for its rows again:** that script, one that hands the rows to Polars, and a
  container on the same PostgreSQL. Until now `close after prep` could run beside the last two. Where `close` called a function that changes the
  table, they got the rows from after the change, without a word.
- **A file and a table of the model that a container on PostgreSQL loads and hands on,** `rows = load(...)`, are written now. An entity that
  stands for a query of the model is refused there, with its place.
- **An input that a container on PostgreSQL hands on as it came,** `rows = accounts`, is written now. The build had refused it.
- **The build looks for the file of each `display` and `store` on PostgreSQL too,** and refuses the program where no script writes it
  (`TTRP-MOV-006`). Until now it did not look at rows that come from a database.

### Fixed — a `case`, an `in` or an `is null` beside a cast builds on PostgreSQL (after grammar 0.23.7)

A `calc` in a container on PostgreSQL with a cast as one of its columns and a `case`, an `in` or an `is null` beside it or inside it ended the build
with "reject guard operand not renderable to PG SQL" and a dump of the expression. It builds now, and gives the rows that Polars gives:

```
k = s -> calc { n = cast(customer as int)  size = case when amount > 100 then 'large' else 'small' end }
```

- **It did not depend on the rejected rows:** a cast alone was enough, whether somebody reads `k.rejects` or not.
- **What still has no form beside a cast there,** such as a path into the multidimensional model, ends the build with `TTRP-EMT-006`, which names it. Put the
  cast into a `calc` of its own.
- This repair changes no script that was built before.

### Fixed — `concat` beside a cast is empty on PostgreSQL where one side is (after grammar 0.23.7)

**The value changes on PostgreSQL.** In a `calc` with a cast as one of its columns `concat(a, b)` gave `b` where `a` is empty, and `a` where `b`
is. It is empty now, as in every `calc` without a cast and as on Polars. Look at the programs with both in one `calc`, and write
`concat(coalesce(a, ''), b)` where the other side has to stay. Their scripts have to be built again.

### Fixed — words that PostgreSQL reads as its own are refused in an SQL text (after grammar 0.23.7)

**Look at the programs with an SQL text on PostgreSQL.** Such a text goes to the database as it is written. Where PostgreSQL has a word of its own, the
check read a name, and the program gave other rows or values without an error.

**These stop at their next build,** each with its place and with the form to write:

- **`user`, `current_date` and ten more such words as a column or a table** (`TTRP-SQL-028`). `SELECT user` gave the role that asks, not the column. Write
  `"user"` or `a.user`. **Who meant the value has to change the text too:** `now()` is the time, `CAST(now() AS date)` is the day.
- **`FROM only accounts`** (`TTRP-SQL-029`). It read `accounts` without the tables that inherit from it.
- **`SELECT region isnull` and `notnull`** (`TTRP-SQL-030`). They gave true or false, not `region` under another name. Write `IS NULL`.
- **The name of a table as a value,** `SELECT a FROM accounts a` (`TTRP-SQL-031`). It gave the whole row, where no column has this name.
- **`ROLLUP` and `CUBE` in a `GROUP BY`** (`TTRP-SQL-034`), on every database. The database added rows with subtotals, of which the check knew nothing.
  Write one `SELECT` for each total, with `UNION ALL` between them.

**Two more ended with an error of the database,** and `ttrp check` says them now: a parameter that the program does not declare (`TTRP-SQL-032`, on
every database), and `!=-1` without a space (`TTRP-SQL-033`).

**Also:**

- **A bare file with a table whose name a program cannot write,** such as `program` or `"order-items"`, is refused at the table (`TTRP-FRG-007`).
- **A finding in a bare file** stands at its own place in the file and is said once. Some were said twice, or at a place of the program around the file.
- **`Load erp.accounts` in a bare `.ttrb`** works. It did not parse.
- **The sign U+FEFF** at the beginning or the end of a text, where some editors write it, is taken away.
- **A place behind an emoji** was one sign too early.
- **`INTERSECT` comes before `UNION` and `EXCEPT`** in the ports and in the origin of the columns, as in the database. No rows were wrong.

On Polars and in a recipe nothing changes: there `user` is the column of this name. A bundle that is built already runs on as it is. Each word stands on
[page 25](docs/manual/en/25-engines-and-targets.md#words-that-postgresql-has-for-itself).

## Grammar 0.23.7, translator 0.18.0 and before

Most entries name the release that they came after.

### Known limits — questions to a query server, up to translator 0.18.0 (after grammar 0.23.6 and translator 0.17.0)

We found four while we tested grammar 0.23.7 and translator 0.18.0. They are in every version up to these two and are repaired after them: see the average
over a window and the totals above. Recipes are not concerned, for a recipe takes no `OVER` and no `UNION`.

**One gives a wrong number without an error:**

- **On PostgreSQL an average of whole numbers over a window,** `AVG(quantity) OVER (…)`, is cut to a whole number: 3 for 3.5. Up to
  translator 0.18.0 write `AVG(CAST(quantity AS DECIMAL(19, 4))) OVER (…)`. An `AVG(quantity)` without `OVER` is right, also with `GROUP BY`.

**Three end with an error of the database:**

- **On PostgreSQL an average of a decimal column over a window,** `AVG(price) OVER (…)`, where the sum is too long for the column's type:
  "numeric field overflow". In a `DECIMAL(7, 2)` that is a sum from 100,000 on. Write `AVG(CAST(price AS FLOAT)) OVER (…)`.
- **On SQL Server a total over a window without `ORDER BY`,** such as `SUM(quantity) OVER ()` or `COUNT(*) OVER (PARTITION BY store)`: error 10756.
  A running total, a rank and every other window with an `ORDER BY` are not concerned.
- **On SQL Server a `UNION` or a `UNION ALL` of three or more parts:** error 156. Two parts are answered.

### Fixed — a CSV means the same on PostgreSQL as on Polars, and a decimal from it keeps its digits (after grammar 0.23.6)

**Who has to install something:** whoever runs a program with a container on PostgreSQL that loads a CSV. Its script reads the file with Polars now and
needs version 2.0.0 or newer, `pip install 'polars>=2.0.0'`, beside `adbc-driver-postgresql` and `pyarrow` as before. It asks for the version
before it connects or reads. A container on PostgreSQL that reads tables alone needs no Polars, and this change leaves its script as it is. Recipes
are not concerned.

**Three things can end a program that runs today,** and each ends it with an error that names the column:

- **A number with more digits after the point than its type has, on both engines.** `7.555` in a decimal with two digits was rounded to `7.56` on
  Polars, without a message. Zeros at the end do not count. Declare the digits that the file has,
  `{ type: decimal, length: 19, precision: 4 }`, or declare the column as a `float`.
- **The same in a column declared `number`, on PostgreSQL.** It was a `float` there and is a decimal with two digits now, as on Polars.
- **A date with a slash or a hyphen that does not begin with its year, on Polars:** `01/02/2026`, `01-02-2026`, `26-09-18`, and the same in a timestamp.
  The first two were the first of February, without a message, also in a file with the month first, and the third was in the year 18 or 26. Such a
  date ends the run whatever its day is. Write the year first, `2026-02-01`, or declare the column as a `string`. On PostgreSQL it ended the run
  before.

**Look at the programs on PostgreSQL that load a CSV.** They gave wrong rows without an error, in every version until now:

- **The words `NA`, `N/A`, `n/a`, `#N/A`, `#NA`, `NULL`, `null`, `NaN`, `nan`** and a few like them were empty, in quotes too. In a column of texts they
  stay what they are now.
- **A column that the file does not have** was empty in every row, so a misspelled name in the header was not seen.
- **A long number in a decimal column** became another number: `78778670100551220177127241572` in a `decimal(38, 10)`, in every version since grammar
  0.14.0. It has a digit too many before the point, and ends the run now.
- **Two quotes, `""`,** were empty in a column of texts. They are a text without a sign now.
- **An empty line** was left out. It is a row with nothing in it now.

**An empty line at the end of a file gives one row more than before,** and a `COUNT(*)` counts it.

**These files end a run on PostgreSQL now too,** with an error, as they do on Polars:

- **One of those words in a column that is no text.** Only `nan` in a `float` goes on. Leave the field empty in the file, or
  declare the column as `string` and cast it in a step. With an output for rejected rows the row goes there.
- **A header without a name of the schema, or with one more.**
- **`1` or `0` in a `bool`,** which takes `true` and `false`.
- **A number or a date with a space behind it.**
- **In a column declared `number`: `inf`, `nan` and a number with more than 17 digits before the point.**
- **A single quote inside a text** that is not in quotes itself, as in `5" pipe`, and **a text in quotes with something behind them,** `"x" ` or `"x"y`.
- **A file whose lines end with a carriage return alone.**
- **Rare: `0x10` in a whole number,** which was 16, and a timestamp with the hour alone and a zone, `2026-09-18 10Z`.

**`nan` in a `float` was empty on PostgreSQL and is not a number now,** as on Polars. A `SUM` or an `AVG` over it is `nan`, `f > 1` is true for it, and
`COUNT(f)` counts it. Only a `MAX` still differs: `nan` on PostgreSQL, the greatest number on Polars.

**These went through with another value, or ended the run, and go as on Polars now:**

- **A column declared `time` is a text.** It was a timestamp on PostgreSQL: declare it as `timestamp`.
- **The dates `18.09.2026`, `2026/09/18` and `2026-9-18` ended the run and are read now.** With points the day comes first. One
  column has one order: `2026-09-18` and `18.09.2026` below each other end the run.
- **A timestamp without a zone (read as UTC), `+7`, a space for an empty number** and a row with a field less ended the run and are
  read now. So is a timestamp with more than six digits after the second, and the rest of them is cut off.

A bundle that is built already runs on as it is, with the rows that it gave until now. What a field of a file means stands on
[page 25](docs/manual/en/25-engines-and-targets.md#what-a-csv-means).

For callers of `ttrp-emit`: `PgAdbcIslandEmitter.CsvTemp` takes its columns as name and type, and `PgColumn` and `pgColumn` are gone.

### Fixed — decimals stay beside a whole number: a query server cut them off until now (after grammar 0.23.6)

**Look at the questions behind a query server that have a whole-number column and a number with decimals in one expression.** `ttr-translator` cut
the decimals off, and the answer was wrong without an error. It was so at least since version 0.12.4.

**These gave wrong values or rows:**

- **A choice between the two:** `CASE WHEN quantity > 5 THEN quantity ELSE 4.7 END` gave 4 for 4.7. The same goes for `COALESCE`, `GREATEST`,
  `LEAST`, a `UNION ALL` of a whole number and a decimal, and a `SUM` over one of them.
- **A limit for a computed number:** `quantity * 0.1 < 0.47` was asked as `< 0.4`.
- **A limit that is computed with a parameter:** `quantity > {share} * 10` with 0.47 was asked as more than 5, not as more than 4.7.
- **An average or a parameter in a `COALESCE`:** `COALESCE(AVG(quantity), 0)` of 3 and 4 gave 4 and gives 3.5. `COALESCE(quantity - {share}, 0)` and
  `COALESCE(SUM(quantity * {share}), 0)` gave whole numbers.
- **A cast that was left out:** `CAST(AVG(quantity) AS BIGINT) + 1` was asked without its cast, and so was a cast around the average of an inner
  question.
- **A quotient that is multiplied or divided by one, or has zero added:** `quantity / 7.0 * 1.0` kept seven digits after the point.
- **Large numbers** ended with an error, `numeric field overflow`: a `CAST(x AS DECIMAL(38, 2))` was sent with 19 digits.

Now the translator sends the casts that the text has, and adds none between whole numbers and decimals. A question gives the rows that the database
gives when it is asked directly. We compared more than 12,000 questions on PostgreSQL, digit for digit; where decimals still differ is named below.
On a SQL Server 2022 we ran 265 questions. Three were refused, by the last two of the known limits above. The others gave PostgreSQL's rows but for the
server's own arithmetic: it cuts most quotients after six digits, so a comparison of two quotients can find other rows.

- **A cast keeps up to 38 digits,** on PostgreSQL, SQL Server and DuckDB.
- **A column of an answer can have another type:** a decimal with up to 38 digits where it had 19, and with digits after the point where it had none.
  `COALESCE(SUM(x), 0)` of a `bigint` column is a decimal on PostgreSQL, as `SUM(x)` alone is there. The verdict table of a recipe takes a decimal
  of up to 15 digits and refuses one with more. Round what goes into it.
- **Approvals:** a recipe that casts to a decimal with more than 19 digits, `cast(share as decimal(38, 4))`, gets another statement and needs its
  approval again. So does one with two casts, one in the other, where the inner one was left out: `cast(cast(quantity as bigint) as decimal(19, 4))`.
  And so does one whose SQL text has an inner question for each row (`EXISTS`, `IN`, a limit) and a check like
  `CAST(x + y AS DECIMAL(10, 2)) IS NOT NULL`; its rows stay the same.
  In a `because:` that does not count, for the approval does not cover the text of a reason. None of our samples needs a new one.
- **Not repaired yet:** an average of whole numbers that is multiplied or divided by `1.0`, or has `0.0` added, loses digits. `AVG(quantity) * 1.0`
  keeps one after the point. Leave the `* 1.0` away. The same goes for `COALESCE(AVG(line_id), 0.5)` of a column that is never empty. A number that
  is written with 17 digits or more can lose its last ones, and `CAST(4.7 AS INTEGER)` of a number in the text gives 4, where PostgreSQL gives 5. A
  cast that cuts a text, `CAST(name AS VARCHAR(2))`, can be left out inside another cast.
- **Two kinds of question give another number than before, and not the direct question's.** A sum or product with a parameter declared `decimal` shows
  the last digit of a `float` inside a `COALESCE` too, as it does outside. And PostgreSQL rounds the 2.5 in
  `CAST(COALESCE(NULLIF(quantity, {limit}), 2.5) AS INTEGER)` to 2 where the parameter is a `float`. That gives 3 now.
- **An empty parameter that is declared `decimal`** needs a query server whose PostgreSQL worker sends it as a number. With an older worker
  `COALESCE({p}, amount)` ends with an error where it gave rows.

The repair works as soon as the query server has this version. Only a recipe with such a cast has to be built again for it.

### Changed — an empty parameter can take the type of its column (after grammar 0.23.6)

- **The plan names the type that a parameter gets from what stands beside it.** Where no type is declared, `quantity = {p}` has `unknown:int` as the
  `result_type` of `{p}`, where it had `unknown:ANY`. A query server can bind an empty value with it. The type that is declared goes first, as before.
- **No text changes, and no answer.** It is `unknown:ANY` as before in a check (`{p} IS NULL`), in a cast, and for a parameter that stands beside two
  types. A reader that asks for `unknown:` at the beginning needs no change; one that compares with the whole `unknown:ANY` does.

### Fixed — a `CASE` with conditions in its branches (after grammar 0.23.6)

- **`WHERE CASE WHEN late THEN quantity = 7 ELSE quantity = 8 END`** was refused behind a query server: "Operator 'is not true' is not in the v1 wire
  format". The same goes for `IS TRUE`, `IS NOT TRUE`, `IS FALSE`, `IS NOT FALSE` and `IS DISTINCT FROM`, on every database. They are answered now.
  `IS NOT DISTINCT FROM` in the condition of a join is still refused.

### Fixed — a step without a name was lost without a word (after grammar 0.23.6)

**Look at the containers and the recipes that have a step without a name in front of another step.** It was left out, and no error said so:

```
s -> filter(amount > 60000)
other = filter(s, amount > 0)
```

The only output had the rows of `other` then. In a recipe's candidates or context the decision read those rows.

**What stops at its next build, in `ttrp check` and in the editor,** at the place of the step:

- **A step without a name whose rows nobody gets,** `TTRP-CTL-009`. It stands in front of another step, a `display` and a `store` among them, or
  in front of a decision's `switch`. Or it is the last one, and the output has its value by name, or there are several outputs or none. Give it a
  name and read it by that, write its rows to an output, `rows = …`, or take it away.
- **A name alone on its line, `k`,** is such a step too where no output takes its rows, also if another step reads `k`. Take the line away. The
  name of an output that has its value may stand alone.

The last step still needs no name where a container has one output and nothing else gives it a value. A `display` and a `store` need none. A bundle
that is built already runs on, with the rows that it gave until now. A recipe that gets another statement needs its approval again.

### Fixed — a check for an empty value is kept (after grammar 0.23.6)

**Look at the statements that check a parameter or a cast for an empty value.** The check was lost, on every database, and the statement gave wrong
rows without an error. It was so in every version that we tried, from 0.12.11 on.

- **An optional filter** behind a query server gave no row when its parameter was empty: `{p} IS NULL OR quantity = {p}` and
  `quantity = COALESCE({p}, quantity)`. The first one gives every row now, the second one every row that has a quantity.
- **A value in place of an empty one** was not taken: `COALESCE(CAST(x AS FLOAT), 0)` stayed empty. It gives 0 now. The same goes for
  `COALESCE(x * 1.0, 0)` and, in each group, for `COALESCE(SUM(CAST(x AS FLOAT)), 0)` and for
  `COALESCE(AVG(CAST(x AS DECIMAL(19, 4))), 0)`, which page 18 advised. `GREATEST(price, quantity)` and `LEAST(price, quantity)` of a
  `float` and a whole number leave out an empty `quantity` now, as PostgreSQL does.
- **`CAST(x AS FLOAT) IS NULL`** was never true. It finds the empty values now, with `TRY_CAST` also those that it cannot read.
- **`COUNT(CAST(x AS FLOAT))`** counted every row. It counts the values now.

A statement whose checks stand on columns alone, and that mixes no whole numbers with other numbers, is the same as before.

- **Behind a query server on PostgreSQL** an empty parameter can be of the type `text`, `int`, `float`, `bool` or `datetime`, and has to be sent with
  its type. An empty one that is declared `date`, `decimal`, `bigint` or `timestamp` ends with an error, as until now.
- **SQL Server** has no boolean value and refused a statement with a condition where a value belongs, or with a value where a condition belongs:
  `WHERE COALESCE(quantity > 5, FALSE)`, `CASE WHEN quantity > 5 THEN 1 ELSE 0 END = 0`, a yes/no column as a filter, a condition in the
  `SELECT` list, and an `EXISTS` that is joined by a key. These are written for SQL Server now, with `CASE … END = 1` where it needs that, and a
  condition in the `SELECT` list is a `BIT`. A condition that becomes a text, `CAST(quantity > 5 AS VARCHAR)`, stays refused.
- **Approvals:** a recipe that checks a cast for an empty value gets another statement and needs its approval again. Its parameters and `:as_of`
  always have a value, so a check of them changes nothing and asks for no approval. A bundle that is built already runs on as it is; build
  it again to get the repair.

### Fixed — a whole number on Polars has 64 bits: a sum could turn negative until now (after grammar 0.23.6)

**Look at the programs on Polars that add up or multiply whole numbers.** Polars stays with the 32 bits of a small number, up to 2,147,483,647, and
turns over behind them: twice 2,000,000,000 was -294,967,296. The run ended without an error. It was so in every version until now. Recipes are
not concerned.

**These gave wrong numbers:**

- **An `integer` column of a database** in a `SUM` or a product, and a `smallint` one in a product.
- **A `smallint` or `tinyint` column of a file.** It was read as text, so the `MAX` of 9 and 10 was 9. A `SUM` ended with an error.
- **Numbers that are written in the text,** where no column gives them its type: `SUM(CASE WHEN late THEN 1000000 ELSE 0 END)`, and also
  `SUM(NULLIF(1000000, order_id))`, for `NULLIF`, `ROUND`, `CEIL` and `ABS` have the type of what stands first in them.
- **`LENGTH(name) - 5`** for a shorter name: 4294967294 for a name of three letters. It is -2 now.

A union of a number in the text with a column, `SELECT 1 AS k … UNION ALL SELECT order_id …`, ended with an error and runs now.

Now every whole number gets 64 bits where it enters a script. What moves with it:

- **A display or a stored output can have another type:** `int64` where it was `int32`, `int16` or `uint32`. The values are the same but for those above.
- **The script that hands the rows of a PostgreSQL text to Polars** asks through the driver itself, as a flow form on PostgreSQL does. It needs
  `adbc-driver-postgresql` and `pyarrow`, as before.
A bundle that is built already runs on as it is, with the numbers that it gave until now. Past 64 bits Polars still turns over
([page 25](docs/manual/en/25-engines-and-targets.md#where-two-engines-differ)).

### Fixed — a grouping by a column that a parameter helps to compute (after grammar 0.23.6 and translator 0.17.0)

`WITH v AS (SELECT l.line_id, CASE WHEN l.quantity > :limit THEN 1 ELSE 0 END AS large FROM …) SELECT v.large, count(v.line_id) AS n FROM v
GROUP BY v.large` was taken by `check`, and DuckDB, PostgreSQL and SQL Server refused the statement: "column quantity must appear in the GROUP BY
clause". The expression stood in it twice, each time with a placeholder of its own, and an engine cannot know that the two are one value. Now it
is computed once, in an inner `SELECT`, and grouped by its name. No run gave wrong rows, and Polars was right.

- **The same holds** for `SELECT DISTINCT`, for `HAVING` and `ORDER BY` with such a key, and for the steps that group on their own: `aggregate`,
  `latest` with `per:`, `working_days`, and a `join` of `kind: semi` or `anti`.
- **A query server writes each statement again,** so it needs the new translator too. Until then such a recipe ends there with the error that it had.
- **A recipe gets another statement, and so another fingerprint,** only if it groups by such a column. Nearly all of these did not run. Two forms
  did: the parameter alone as the key on PostgreSQL, and a key whose columns are keys of the same grouping too. Every other statement stays as it
  is, letter by letter, but for those of the next entry.

### Fixed — a sort by a name that another output column has: wrong rows until now (after grammar 0.23.6 and translator 0.17.0)

**Look at the recipes that give a column the name of another column and sort by it.** They got their rows in a wrong order, and with a `LIMIT`
other rows, without a message. It was so in every version until now.

- **On PostgreSQL** `SELECT l.unit_price AS line_id, l.line_id AS unit_price FROM … ORDER BY line_id DESC LIMIT 2` was enough. The text had
  `ORDER BY "unit_price"` and meant the table's own column. PostgreSQL takes a bare name there for an output column first, and so it sorted by the
  line's number.
- **On DuckDB** that one was right, but not with a next step that puts the columns in another order or leaves one out:
  `WITH a AS (SELECT l.quantity AS line_id, l.line_id AS quantity, l.item FROM … ORDER BY line_id DESC LIMIT 3) SELECT a.item, a.quantity FROM a`.
  The text had the number of a column, `ORDER BY 1 DESC`, and the next step moved another column there. With too few columns left it ended with an error.
- **SQL Server** had the same text as DuckDB. This is known from the text; it has not been run there.
- **A statement that sorts by a column which it does not give out,** such as `SELECT round(price) AS price … ORDER BY sales.price`, was concerned too. A
  recipe cannot have one, a question to a query server can.

Now such a key is written with its table, `ORDER BY "sales"."price"`. `"Price"` counts as the same name as `price`. Polars was right, and MySQL's
text stays as it is.

- **Such a statement gets another text, and a recipe with one another fingerprint,** on PostgreSQL, DuckDB and SQL Server, also where its rows were
  right. Every other sort stays as it is, letter by letter.
- **This entry and the next one belong to one release.** With this one alone `SELECT -quantity AS quantity … ORDER BY -quantity` would go wrong on a
  query server with PostgreSQL, where two faults had cancelled each other.

### Fixed — a sort by an expression with a name that an output column has too: wrong rows until now (after grammar 0.23.6 and translator 0.17.0)

**Look at the questions and recipes where a computed column keeps the name of its source, and the sort computes with it.** They got their rows in a
wrong order, and with a `LIMIT` other rows, without a message. It was so in 0.16.0 and in 0.23.6.

- **A question:** `SELECT id, price / quantity AS price FROM sales ORDER BY price / quantity DESC LIMIT 3` was sorted by
  `price / quantity / quantity`. Inside an expression the databases take `price` for the table's column, and we took it for the output column. With a
  total, `SUM(quantity) AS quantity … ORDER BY SUM(quantity)`, the database refused our statement.
- **A recipe behind a query server:** `SELECT l.request_number, 0 - l.quantity AS quantity … ORDER BY quantity LIMIT 2`. The compiler's text was right,
  `ORDER BY 0 - "quantity"`, and the server read it in the other way. On DuckDB without a server the rows were right.

Now a name that stands alone in `ORDER BY` is the output column, and a name inside an expression is the table's column. It is the output column there
only where no table has the name, or where a grouping has left nothing else. `"Price"` counts as the same name as `price`.

- **The text has the table in it too:** `ORDER BY 0 - "sales"."quantity"`, on every database. So a query server that is not updated yet reads the
  expressions of a new recipe right, and an updated server those of an old recipe. MySQL takes the output column inside an expression, and there
  `ORDER BY quantity IS NULL` looked at the wrong one.
- **Such a statement gets another text, and a recipe with one another fingerprint.** Every other sort stays as it is, letter by letter.
- **Refused now:** `SELECT DISTINCT 0 - store AS store … ORDER BY abs(store)`. PostgreSQL refuses it too, and DuckDB sorts by a column that we cannot
  name there; we had sorted by another one. Select the expression too, and sort by the name that it has there. An expression that is selected can be
  sorted by as before, if its column has a name: also with a `CASE`, a list of `IN` or an inner query, some of which were refused until now.
- **A key of a grouping that the `SELECT` does not give out** can be sorted by too: `SELECT SUM(quantity) AS store … GROUP BY CASE WHEN store > 1 …`
  with the same `CASE` in `ORDER BY` was sorted by the total. With a list of `IN` in it, it was refused.
- A column of `USING` is read in the same way.
- On a SQL Server 2022 we ran 46 statements of this entry and the two before it, and they gave the right rows. MySQL is known from the text only; it has
  not been run.

### Fixed — a decimal on Polars keeps its digits: products, unions and comparisons were wrong until now (after grammar 0.23.6)

**Look at the programs on Polars that read or compute decimals, amounts above all.** The run ended without an error. It was so in every version
until now. No recipe gets another statement or another fingerprint.

**These gave wrong rows:**

- **A product** kept only the digits after the point of the wider factor: `12.34 * 0.1234` was 1.5228 and is 1.522756.
- **A number with a point in the text** was a `float`, so three times 1.1 was 3.3000000000000003 and not 3.3. `ROUND(price * 1.15, 2)` of 0.50 was
  0.57, where a database has 0.58. Such a number is a decimal now, with the digits that it is written with. Beside a `float` column the result
  stays a `float`.
- **A union** gave a decimal the type of its first table. 1.125 below a column with two digits was 1.12, and a number that is too long for that type
  was empty.
- **A `numeric` column of PostgreSQL** reached Polars as text, so `MAX`, `MIN`, a sort and a join over it could be wrong. It is a decimal now, with
  the digits of its column. One that the SQL text computes, or that has no digits in its table, gets 20 after the point, which leaves room for 18
  before it.
- **Two decimals with different digits,** added or compared on a Polars before 2.0.0. The result could be empty, and a condition lost the row.
- **A `SUM` by a key with more than 38 digits** turned over, to a negative number or to another wrong one.
- **A display with a schema** rounds to the type that it declares, as a cast does: 1.005 is 1.01 with two digits and was 1.00, and 2.7 is 3 as a whole
  number and was 2. A decimal is the same as on PostgreSQL now. A `float` that lies on a half can still have another last digit there.

A union or a join of two kinds of numbers ended with an error and runs now: two decimals with different digits, a decimal beside a whole number or a
`float`, a whole number beside a `float`. They meet in one type as on a database, and a joined column keeps its own. A decimal `IN` a list of numbers with a
point ended with an error too and runs now.

**What stops:**

- **A script that is built anew does not run on a Polars before 2.0.0.** It ends with a sentence that says so before it reads anything. Install a
  newer one, `pip install 'polars>=2.0.0'`. The manifests name this version too.
- **An SQL text on PostgreSQL that hands a `numeric` column to Polars** needs `adbc-driver-postgresql` 1.13.0 or newer, which tells the digits of a
  column. With an older one the run ends with an error.
- **A value that has no room in a decimal of 38 digits** ends the run with an error that says what to write: a sum, a product with more than 38 digits
  after the point, and a `numeric` value that has more digits than its type here, before the point or after it, or is `NaN`. A product that is too
  long before the point ends it with an error of Polars, "overflow in decimal multiplication".

**A display or a stored output can have another type:** a column is a decimal where it was a `float` because of a number in the text, and where it was
a text because PostgreSQL calls it `numeric`. An average of decimals stays a `float`, as on DuckDB.

A bundle that is built already runs on as it is, on the Polars that it has, with the rows that it gave until now.

### Fixed — a text that is no number was empty on Polars, without a word (after grammar 0.23.6)

**Look at the programs in which the rejected rows of a step are read and another column of the same container is a cast.** A bad text there was
empty on Polars, and the run ended without an error:

```
half    = sales -> calc { half = amount / 2 }
rejects = half.rejects
rows    = sales -> calc { paid = cast(note as decimal(10, 2)) }
```

With `12x` in `note` the column `paid` had no value. Now the run ends with an error, as it always did without `rejects`, and on PostgreSQL. It was so
for a cast that stands alone in a column of a `calc`, above, below or beside the step whose rejected rows are read, and for a cast to `decimal` in this
step itself. **A bad text in a cast to `int` of this step is a rejected row, as it was.**

In the same places these were wrong, and are right now:

- **A cast to `decimal(10, 2)` had four digits after the point,** 1.2350 in place of 1.24. This was so on PostgreSQL too, in the step whose rejected rows
  are read and in the steps above and below it.
- **A cast of a number,** `cast(amount as int)`, ended the run on Polars.
- **A cast to `timestamp` was empty for every text** on Polars 1.42.1. It ends the run now, as it did without `rejects`.

A run can end with an error now that ended without one:

- at a text that is no number, as above;
- **at a text with spaces around it that is cast to a `float`** on Polars, ` 2.5 `. Without `rejects` it always did;
- **at a whole number above 2,147,483,647 that is cast to `int`** on PostgreSQL, above or below the step whose rejected rows are read. An `int` has
  32 bits there, as it always had without `rejects`, and the column is an `int32` now and no `int64`. In the step itself it stays an `int64`;
- **at a number with too many digits for its `decimal`,** 99999999999 cast to `decimal(10, 2)`. It came out in full, 99999999999.0000, or was empty.
  This is so on both engines above, below and in the step whose rejected rows are read, and on Polars beside it too;
- **at a large number that is cast to `number`** on PostgreSQL, `1e30`, above or below that step. The column is a `decimal128(38, 20)` there now, as
  it always was without `rejects`, and no `double`: 1.50000000000000000000 where it was 1.5.

### Changed — a `float` is read by its 15 digits before it is rounded (after grammar 0.23.6)

**A rounded `float` can have another last digit.** A `float` that was computed and lies on half a cent was rounded down on DuckDB: 2050.70 * 1.15 is
2358.3049999999994 as a `float`, and `round(x, 2)` gave 2358.30 there and 2358.31 on PostgreSQL. It is 2358.31 on both now, in a recipe, in a
rule set and in an expression of a workflow.

- **Verdicts that are stored keep their values.** From this version on, the same text can give another last digit than before.
- **Approvals:** a recipe whose own statement rounds a `float`, a quotient or an average on DuckDB, or makes a whole number of a `float` or
  rounds a number with a `decimal` parameter in it on PostgreSQL, gets another statement and needs its approval again. A rule set keeps its
  fingerprint. Its cases run on the new statement, so a case that expects the old last digit fails until it is corrected.
- **Large amounts:** 15 digits have no room for the half of a cent from 10^12 on. DuckDB kept up to 17 digits until now and gives them up. Such amounts
  belong in a `decimal` ([page 18](docs/manual/en/18-recipes.md#expressions-in-recipes)).
- **A whole number that is made of a `float` keeps all its digits** from 10^13 on, also as a `decimal(19, 0)`. On DuckDB one of 17 digits could lose
  its last one until now: 94374979251683024 became 94374979251683020. On PostgreSQL a cast to a `decimal` without digits after the point now ends
  with an error above about 9.2 · 10^18, as `round(x)` does.
- **A number with a `decimal` parameter in it** was rounded wrongly on PostgreSQL behind a query server, for the server sends the parameter as a
  `float`: `cast(:rate * quantity as int)` gave 2 for 2.5, and `round(:rate * quantity, 2)` ended with an error. It is rounded like a `float`
  there now, with 15 digits. `cast(:rate as decimal(19, 4))` gives the parameter its digits and stays exact. There is room for 19 digits
  in all, so on PostgreSQL `round(x, 6)` of such a number ends with an error from 10^13 on, also without such a server, where it gave a
  value until now.

### Fixed — all rows of a step, in place of its rejected rows (after grammar 0.23.6)

**Look at the recipes and programs in which a step reads the rejected rows of another step of its container,** `k.rejects -> filter(…)`. Only a `calc`
rejects rows, where it casts a text to `int` or divides. For any other `k` the reader got **all rows of `k`**, in 0.23.6 and before, where it should
have got none:

```
k    = orders -> filter(status = "open")
rows = k.rejects -> select(order_number)
```

- **In a recipe** a context or the candidates could have these rows, and the decision was made on them. `ttrp check` only warned that the rejected
  rows are empty (`TTRP-RJ-101`), and that was not true. It is an error there now. A recipe that is built already decides as it did: correct
  it, build it again and approve it again.
- **In a program** the reader gets no rows now, and a `display` or a `store` of such rows gets a file without a row, where none was written. The columns
  are those that the step reads, and the two of a rejection. The warning stands in `ttrp check`, in the editor and in `ttrp build --json`.
- **A step that can reject is as it was,** also in a run in which it rejects nothing.

**An input or a loaded file could have the name that a script gives to a step:** `k_1` beside a step `k`, and `k_guard`, `k_reject` or `k_none` where
somebody reads the rejected rows of `k`. On Polars who read such an input after the step got the rows of the step, without a word. On PostgreSQL it was the
same with a file, or the build ended with an error. The step gets another name there now. No other script changes by it.

**In a `pandas` text the last value took the place of the first output,** also where this one had a value by name. The display of `north` showed the south
here:

```
north = accounts.filter(region == "north")
accounts.filter(region == "south")
```

This is refused now, at the last value (`TTRP-PD-008`). A text with several outputs gives each its value by name and ends with one of the names.

### Fixed — a result that was lost without a word (after grammar 0.23.6)

Check, build and run ended without an error, and nobody had written the file:

- **An input that a container on Polars hands on as it came,** `rows = accounts`, is written now.
- **A `display` or a `store` behind a step outside every container,** or behind nothing, is refused by `ttrp check` and at the build (`TTRP-MOV-005`).
- **Two sources of one action display, one of them inside its container on Polars,** have a file each now. They had written into one file, and one of
  them was lost.
- **The build looks for itself whether a script writes the file of each `display` and `store`,** and refuses the program otherwise (`TTRP-MOV-006`).
  It does not look at rows that come from a database yet.

Also:

- **`ttrp check` of one file says what the build says on rejected rows,** `TTRP-RJ-107` and `TTRP-RJ-108` too. Until now only the build refused them.
- **`ttrp build --json` prints the warnings of a program,** as it did for a recipe.
- **A recipe's context with an output that has no value** gets this one message, and no advice on a `window` before it.

### Fixed — rejected rows, or those of another step, in place of an output (after grammar 0.23.6)

**Look at the recipes and programs in which a container declares `err rejects`.** It can have given other rows, in 0.23.6 and before, and no error
said so, if one of these is so too:

- `err rejects` stands before the output in the container's head;
- the container's last step fills the rejected rows, `rejects = …` or an arrow to them, and the output has no value by name:

```
context overdue(in orders, out rows, err rejects) target erp {
    …
    j -> filter(status = "open")
    rejects = j -> filter(status = "paid")
}
```

What was read in place of the output:

- **A recipe's decision read the rejected rows of such a context,** or the rows of its last step, and it decided by them. Where `err rejects` stands
  first, the context's own statement in the bundle was right, so a look at it did not show it.
- **A recipe's candidates** were the rejected rows in the same way.
- **In a program** the output had the rejected rows, or the rejected rows had those of the last step.
- **The first of several outputs, if it got no value,** had the rows of the container's last step, without any rejected rows too.
- **In a TTR-B text a last step without a name** went to the first of several outputs, and it took the place of an output that a sentence had
  filled already.

Now rejected rows are read only by their name. The last step is the value of a container's only output, unless it fills the rejected rows. In a
container that is written in steps, an output with a value by name was right where `err rejects` stands behind it, and its statements are the same as
before.

**A bundle that is built decides as it did until now: build it again.** A recipe of the forms above gets other statements then, and with them it needs
a new approval. The old approval rested on the wrong rows.

**A text that was built until now can be refused,** by `ttrp check` and at its next build:

- **An output that somebody reads and that gets no value,** `TTRP-CTL-008`, at its container. Until now the run named a file that nobody wrote, or
  showed the rows of another step. An output that nobody reads may stay without one.
- **In TTR-B a last step without a name,** `TTRP-B-113`, at its sentence, if the container has several outputs, or if a sentence has filled its only one
  already.

### Added — `ttrp checks --measure` (after grammar 0.23.6)

- **`ttrp checks --measure <call>=<model>` has an LLM call measured beside what the branch changed,** and lets the texts of its golden
  set go to that model. So the first change of a new installation gets the score that an approval needs, without naming all its pieces.
  What a finished check has measured is not sent again. It needs `automation` 0.17.0 or newer; an older one refuses, and the command
  says so. Not together with `--piece`. More in the [manual](docs/manual/en/23-projects.md).

### Fixed — a text reaches its database as it is written (after grammar 0.23.5)

- **A backslash or a row of double quotes in an SQL text or in a condition reaches PostgreSQL as it is written.** Until now a flow form on
  PostgreSQL, and an SQL text before one, could look for another text, and no error said so.
- **An SQL text in a file with Windows line ends** can feed a container on Polars. Until now the run ended with an error of Python.
- **A `load` of a quoted path** in a flow form on PostgreSQL gives a script that Python can read.

A script whose text has none of these signs is the same as before. A bundle that is built already runs on as it is; build it again to get the repair.

**What stops at its next build, in `ttrp check` and in the editor,** each with its place:

- **The name of a `display`** may have letters, digits, spaces and `_ - . , ( )`. The check refuses another one with `TTRP-DSP-006`, for the
  name becomes a file's name and stands in the scripts. A `display()` without a name is refused too; it wrote a file that was called `.arrow`.
- **A comment inside a comment** in an SQL text of a program is refused, `TTRP-SQL-025`.
- **A no-break space between two words** in an SQL text of a program, `TTRP-SQL-026`. It often comes with a text that was copied from a page.
- **A letter right behind a number** in an SQL text, `TTRP-SQL-027`: `1e5` or `1_000`. Write `100000`, or `1 AS e5` for a name. This is so in
  a recipe too.
- **A zero character** in an SQL text.
- **A bare SQL, pandas or TTR-B file with three double quotes in a row** is refused at their place, `TTRP-FRG-006`.

### Fixed — each container reads its own rows: some read those of another until now (after grammar 0.23.5)

**Look at the programs with several containers of which one runs in Polars.** These gave wrong rows, and the run ended without an error. It was
so in every version until now. Recipes are not concerned.

- **Two containers whose inputs have one name,** `a(in t)` and `b(in t)`, fed from different places. Both files were called after the input
  alone, so both containers read the one that was written last. The same happened to two containers that read a value of the model, where the
  author sees no name, and to two stored outputs of one name, `rejects` among them.
- **A container in the flow form on PostgreSQL before one on Polars.** Beside the right file a script wrote another with one row, the
  number 1, and that one was read. A `COUNT(*)` over it gave 1.
- **A database's table that is loaded inside a container on Polars** took the rows of another container whose input is called like the table.
  Nobody hands such a table over, so the run ends with an error now.

Now a file is called after its container and its input, `staging/<container>.in.<input>.arrow`, and a stored output is
`staging/<container>.out.<output>.arrow`. Whoever reads such a file beside the run has to take the new name. The displays in `out/` keep theirs.

**What stops at its next build, in `ttrp check` and in the editor,** each with its place:

- **An arrow between two containers for which nobody hands the rows over,** `TTRP-MOV-005`: from a container on Polars, between two databases, and
  on one database from a flow form or to an SQL text. This is so too where the text does not read the input. From Polars to Polars the run ended
  with an error. The others could end without one: the second container read a table of its database that is called like the input, or the first
  text ran on the second database. The three ways that work are on page 25 of the manual.
- **A `load` outside every container that feeds one on a database,** if it is a file, a table that the world puts into another database, or a
  table for an input of another name. The first two read whatever table the database has under the name of the input. A table for an input
  with its own name goes on, as every bare program needs it.
- **Two containers of one name,** `TTRP-CTL-007`. The script of the second took the place of the first and ran twice.

A program whose containers hand rows over in one of the three ways gives the same script as before but for the names of these files. A bundle
that is built already runs on as it is, with the rows that it gave until now.

**Still open: a `numeric` column of PostgreSQL reaches Polars as text.** `MAX`, `MIN`, a sort and a join over it can be wrong, and no error says
so. Compute them in the SQL text on PostgreSQL, or cast the column there: `CAST(amount AS float)`. That costs exact digits.

### Fixed — a step refuses what it does not read: such a text gave wrong rows (after grammar 0.23.5)

**Look at the recipes and programs in TTR-P's own steps that have two conditions in one `filter`.** The second one was not read, and no error
said so:

```
orders -> filter(state = "open", value > 100) -> found
```

This gave every open order. It was so in every version until now, on every engine. SQL, TTR-B and TTR-pandas do not do it. Such a text is
refused now with `TTRP-PRS-014`, its place and what to write.

**These gave wrong rows:**

- **A second condition,** in a `filter` or a `branch`: write `filter(state = "open" and value > 100)`.
- **A word that is no step,** as `fliter(…)`. In a recipe on its database every row went on, with one column called `1`; Polars gave no row.
- **A name that a step does not have.** `join(right: lines, how: left, …)` was an inner join: write `kind: left`. `sort(desc: amount)` sorted
  upwards: write it in SQL, `ORDER BY amount DESC`. `aggregate(by: customer)` made no groups: write
  `aggregate { group by customer  n = count(id) }`.
- **A kind of join that there is not,** as `kind: outer`. It was an inner join. There are `inner`, `left`, `right`, `full`, `cross`, `semi` and
  `anti`.
- **A name that is given twice.** Of `on: …, on: …` the first was read: join the two with `and`.
- **A `join` without `on:`.** A recipe joined each row with each. Write the condition, or `kind: cross` where each with each is meant.
- **A `limit` without a whole number,** as `limit(n: 5)`. A database gave every row: write `limit(5)`. `limit(orders, 5)`, with its table in the
  brackets, had no number either and is right now.
- **A step inside another one.** `orders -> union(filter(late, value > 100))` gave no row of `late`. Give the inner one a line of its own,
  `big = late -> filter(value > 100)`, and write `union(big)`. A `load(…)` may still stand where a table stands; a second table in it,
  `load(a, b)`, was not read and is refused.
- **Braces that a step does not read.** `select(customer) { n = count(id) }` gave no `n`: write `aggregate { group by customer  n = count(id) }`.
- **A `select()` or a `project()` with nothing in it.** It gave no column of the table: write the columns, or leave the step out.

**Some stop although their rows were right,** for they had something that was not read, or nothing at all:

- `filter(where: a > 1)` and `branch(where: a > 1)`: write the condition without a name.
- `sort()` and `calc()` with nothing in them: leave them out.
- `store(t, mode: …)`: write `store(t)`.

**A recipe whose header has `key = …`** is refused too. It was read as a step called `recipe`, and nothing said so: write `key: …`.

### Fixed — a union keeps the rows of every table: rows were lost until now (after grammar 0.23.5)

**Look at the programs that run in Polars and have a `union`.** Where one table stands before the arrow, only those in the brackets were
taken, and no error said so:

```
orders -> union(late_orders) -> found
```

This gave the late orders alone. It was so in every version until now, in the flow form and in the TTR-B sentences `Append that with …` and
`Append … with …`. A `union(orders, late_orders)` without an arrow was right, and so was a `UNION` in SQL.

- **Now the table before the arrow comes first, then those in the brackets.** The result has the column names of the first one.
- **`Append orders with late_orders.` begins with `orders`,** as `Join orders with …` does. It went on with the last result, and `orders` was
  used nowhere.
- **What stops now: the table before the arrow named again in the brackets,** `orders -> union(orders, late_orders)`, with `TTRP-PRS-004`. That
  gave each table once until now, and would give the orders twice. The error shows how to write either.
- **What stops too: a join that names a left table after an arrow,** `orders -> join(left: late_orders, right: lines, …)`, with `TTRP-PRS-003`.
  The orders were read nowhere, in programs on every engine and in recipes, and no error said so. `orders -> join(left: orders, …)` goes on.
  `orders -> load(…)` stops for the same reason.
- **A `union`, an `intersect` or an `except` on a database or in a recipe is refused by `ttrp check` and the editor,** with `TTRP-CAP-006` and
  its place. It never built there. An SQL text of a program on a database may have them, for it runs as it is written.

### Fixed — a `load` in the brackets of a step keeps its `schema:` (after grammar 0.23.5)

`join(right: load(files.lines, schema: lines_csv), …)` was refused, with `TTRP-PRS-008` or for want of a schema. It is the same now as a
variable with that `load`. A schema that is written out, `schema: { … }`, still needs the variable.

### Fixed — a table's full name took the variable that is called like its last part: wrong rows until now (after grammar 0.23.5)

**Such a text gave wrong rows, and no error said so.** Look at the recipes and programs that write a table's full name in the brackets of a
`join`, a `filter` or another step. Of `er.entity.order` only the last part was read there. Where a variable, an input or a part of the recipe
is called `order`, its rows were taken:

```
order = load(er.entity.order) -> filter(status = "open")
load(er.entity.order_line) -> join(right: er.entity.order, kind: inner, on: left.order_id = right.order_id)
```

This joined the open orders alone. It was so in every version until now, on every engine, where the text is written in TTR-P's own steps or in
TTR-pandas. SQL and TTR-B texts did not do it.

- **What stops now: such a name is refused,** with `TTRP-RES-001`, its place and what to write: `right: load(er.entity.order)`, or load the
  table under a name before and use that name. `ttrp check` and the editor say it too, not only the build. In the brackets a name is a
  variable, an input, or a port of one (`b.true`).
- **A bundle that is built already runs on as it is,** with the rows that it gave until now. The error comes with its next build. Whoever
  finds such a recipe has to look at what it decided.
- **Any other name that is found nowhere is refused in the same way.** A `union` left it out without a word. A `join`, a `filter` and the
  start of a chain ended in an error of the build that did not say which table was missing.
- **The name before a `switch` is looked at too.** Where a decision has the inputs `orders` and `lines`, `orders.lines -> switch { … }` took the
  rows of `lines`.
- **What stands after an arrow has to be there.** A chain that ends in a name that is no output, `… -> filter(late) -> fuond`, left the
  output with the rows of the last variable, without the filter. So did an operation without its brackets, which was read as a name:
  `orders -> distinct -> found` gave every order. Both are refused, with what to write. An arrow gives a value no name; `name = …` does.
  Nor does an arrow inside a container lead into another one, `x -> b.i`: write `a.o -> b.i` beside the containers.
- **A port in the brackets is read.** `union(b.true, b.false)` lost both tables, and a `join` with `b.true` ended in an error of the build.
- **`load` in TTR-pandas reads every part of a name.** `load(a.b.c)` read `b.c`.
- A text without such a name gives the same statement and the same fingerprint as before.

### Fixed — a program in Polars gives what a database gives for its text, or it is refused (after grammar 0.23.5)

**Look at the programs that run in Polars.** A database runs an SQL text as it is written. For Polars a script is made from it, and that script
left things out without a word. **The build of a recipe can stop in one case,** the TTR-pandas argument below. No other recipe changes, and
no program on a database but the two kinds that are named at the end.

- **These gave other rows, or ended in an error, and are right now:** `ORDER BY … DESC` and `dir: desc`, which sorted upwards, `COUNT(*)`, `COUNT(1)` and every other
  aggregate of a constant, `SUM(DISTINCT x)`, `NOT IN` and `CONCAT` with an empty value, `ROUND` of a half, `DISTINCT` and `UNION` over groups, `GROUP BY` a column that is not selected or has another
  name in the result, a value beside an aggregate, `UNION` of a `SELECT` with other names, a cast to `bigint`, which gave a text, and
  `o.union(l)` in TTR-pandas, which gave the rows of `l` alone.
- **A cast to a number rounds as in a database:** `CAST(120.5 AS int)` is 121 now and was 120, for the digits were cut off, and so is
  `CAST(120.5 AS decimal(12, 0))`. A half goes away from zero, only a float that is cast to a whole number goes to the even one. The script of
  such a program has a small function for it in its head.
- **A result can have more rows:** a `SELECT` of constants alone, `SELECT 1 AS n FROM o`, gives a row for each row of `o`. It gave one.
- **A result can have a column less:** `SELECT COUNT(x) AS n FROM o GROUP BY k` gives out `n` alone. It gave `k` too. Whoever reads `k` from it
  has to select it. A recipe's rows have `k` as before.
- **What may break: what the script cannot do is refused,** with the place and what to write. The check refuses `GROUP BY` and `ORDER BY` an
  expression or a position, `ORDER BY` a column that is not selected, `NULLS FIRST`, `OFFSET` and two result columns of one name. The build
  refuses `IN (SELECT …)` beside another condition, `EXISTS`, `INTERSECT`, `EXCEPT`, a `CROSS JOIN` with an `ON`, a join without a
  condition, `HAVING` by an aggregate itself, two values without a name that would have the same one, a `SELECT` without a `FROM`, and a cast
  to a type that Polars has not. For every row with every row write `join(right: …, kind: cross)` in the flow form.
- **A build that can stop, also of a recipe: an argument that its TTR-pandas method does not read is an error** (`TTRP-PD-010`). It was
  dropped without a word, so the text said something else than what ran:
  - `.select(n: a + b)` lost the column `n`. Write `.calc(n: a + b)`, and select it.
  - `.limit(5, offset: 2)` gave the first five rows. A recipe and a script have no `offset`.
  - `.join(right: t, type: outer, on: …)` ran as an inner join. The kinds are `inner`, `left`, `right`, `full`, `cross`, `semi` and `anti`.

  A bundle that is built already runs on as it is. The error comes with its next build.
- **An empty value stands last in a downward sort.** PostgreSQL puts it first where the text does not say `NULLS LAST`.
- **A TTR-pandas text for a database is refused by the build.** The database got it as it was and ended with a syntax error.
- **A target that is changed after the check** is refused for an SQL or a TTR-pandas text, if one of the two engines is Polars and the other
  one is a database. Write the target into the program.
- **Still open: a sum of 32-bit whole numbers can turn negative in Polars,** where a database adds them up as `bigint`. These are numbers that
  are written in the text, and an `integer` column that comes from a database. Write `SUM(CAST(n AS bigint))`.
- **The scripts are tried with Polars 1.42.1 and 2.2.0.** Before 1.30 a `ROUND` ends the run with an error, and in 1.30 a cast can
  give another last digit.
- The new page [Engines and targets](docs/manual/en/25-engines-and-targets.md) lists the forms.

### Changed — a recipe does not divide two whole numbers (after grammar 0.23.5)

- **Two whole numbers divided in the text of a recipe are refused,** with `TTRP-EXP-008`: `quantity / 2`, `sum(quantity) / count(*)`,
  `age(since: sold_date) / 7`. PostgreSQL and SQL Server cut the quotient off and DuckDB does not, so 7 / 2 was 3 or 3.5 by where the text
  ran, and a rule set got one or the other. SQL, TTR-pandas, TTR-B and TTR-P's own steps are checked alike, in results, conditions, keys and
  aggregates.
- **Write a cast to one side:** `cast(quantity as decimal(19, 2)) / 2`, or `quantity * 1.0 / 2` in TTR-B, which has no cast. A cast or a
  `round` around the quotient comes too late. For a whole number round that quotient and cast it:
  `cast(round(cast(quantity as decimal(19, 2)) / 2) as int)`.
- **Not touched:** a quotient with a decimal or a float on one side, a rule set and a workflow, whose quotient has six digits, and a program,
  which gives what its engine gives. Where the build does not know the type of a side, it says nothing.
- No statement and no fingerprint of a recipe that still builds moves by this check.

### Changed — rounding means one thing in a recipe, whichever engine runs it (after grammar 0.23.5)

**Look at the recipes that round a `float`, a quotient or an average, or that run on SQL Server.** `round`, a cast to a whole number or to
fewer digits, `avg`, and a number that a `because:` shows gave different values by where the text ran. A half now goes away from zero
everywhere, a cast to a whole number rounds and never cuts off, and the average of whole numbers has its digits.

- **What changes a value:**
  - On PostgreSQL a `float`: `round(x)` and `cast(x as int)` of 2.5 were 2 and are 3, and a whole number of 16 digits stays as it is.
    `round(x, 2)` of a `float` ended with an error and runs. **`round(1e20)` ends with an error now:** a rounded `float` has room for a
    `bigint`, up to about 9.2e18.
  - On DuckDB a quotient, an average and what is computed of a `float`: `cast(… as int)` of 2.5 was 2 and is 3, and 1.005 to two digits was 1.0
    and is 1.01. In a `because:`, a share of 0.00015 was shown as 0.0001 and is 0.0002. A quotient by zero inside a `round` or a cast to a
    decimal was infinite and ends with an error now, as it does on PostgreSQL; so does a number from 1e26 upwards.
  - On SQL Server: `cast(x as int)` of 2.7 was 2 and is 3, and `avg` of 3 and 4 was 3 and is 3.5. These statements are compared by their text;
    they were not run on a SQL Server.
- **On PostgreSQL behind a query server, `cast(avg(quantity) as bigint)` of whole numbers** was 3.5 for 4: the server took the average for a
  whole number and left the cast out. The cast has a `ROUND` inside now, which stays: `CAST(ROUND(AVG(quantity)) AS BIGINT)`. The same goes for
  every cast to a whole number, or to a decimal without digits, of a number that the recipe computes, `cast(price * 2 as int)`: another text
  with the same value. The `avg` itself keeps its text on PostgreSQL. **Not repaired:** behind such a server `coalesce(avg(quantity), 0)` still
  gives 4 for 3.5.
- **Not one value on every engine yet:** a `float` that was computed and lies on half a cent can still round differently on DuckDB and
  PostgreSQL, from about a thousand upwards. Amounts that have to hold are a `decimal` in the model.
- **In Polars, where `ttrp conform` compares a recipe with its databases,** a `round` and a cast now give the same as there. A cast cut the
  digits off. Polars has no `round(x, -1)`, so such a recipe cannot be compared in it.
- **What may break: a `round` whose digits are no number in the text is refused,** with `TTRP-EXP-009`, where the value is a `float`, a
  quotient, an average or a `decimal` whose digits the model does not say. Such a recipe was built before. Write the number in the recipe,
  `round(x, 2)`, or give the value its digits first, `round(cast(x as decimal(19, 4)), :digits)`. For a column, the model can say them:
  `{ type: decimal, length: 12, precision: 2 }`.
- **A recipe with one of these values gets another statement and another fingerprint,** so its approval has to be given anew. A `round` or a
  cast of a column whose length and digits the model says keeps its text on PostgreSQL and DuckDB, and a recipe without any of these forms
  keeps it everywhere.
- **A `because:` that shows a decimal rounded to tens,** `round(x, -1)`, says "10" now and said "10.0000".
- **In a recipe with a Python step** a statement that a storage's own engine runs is rounded for that engine.
- **Not touched:** a rule set, which rounds so already, and a program, whose text runs as it is written. Where the build does not know the
  type of a value, the engine rounds in its own way.

### Fixed — `round(x)` on SQL Server (after grammar 0.23.5)

- `round(x)` with one argument is written `ROUND(x, 0)` for SQL Server. Its `ROUND` wants the number of digits, so the statement ended with an
  error when it ran. The text for the other databases stays as it is, and so does a `round` with two arguments. A bundle whose SQL Server text
  has such a `round` gets another fingerprint.

### Fixed — a load that met Git at work in the checkout failed (after grammar 0.23.5)

`LocalFsStorage` and `GitArchiveStorage` walked through the folder `.git` too. Git makes files there and removes them at any time, and JGit does
so after every fetch, on a thread of its own. A walk that had just seen such a file ended with a `NoSuchFileException`, and with it the load.
Now both pass over every folder `.git`.

- **Who could meet it:** a source that reads a whole checkout. One that names a folder in it, as `model`, could not.
- **A branch that is called like a model file, as `fix.ttr`, was read as one:** Git keeps a file of that name in `.git`. No more.
- A walk that ends with an error leaves no folder open. Until now it could leave some open until the process ended.
- An error anywhere else in the checkout still ends the load. No load has fewer files without a word.

### Fixed — a step in Polars read a column that two joined tables both have from the first one (after grammar 0.23.4)

**Look at the programs that run in Polars and read `right.x` after a join.** Where both tables have an `x`, the script took the left one's,
and no error said so. After `a -> join(right: b, …)`, `select(right.email)` gave the addresses of `a`. A `filter`, a `sort`, a `calc`, an
`aggregate` and the condition of a later join did the same, also in TTR-SQL (`b.email`) and in TTR-pandas.

- **What may break: a program in Polars that names a column whose table is gone by then is refused,** with `TTRP-EMT-007`, where a column of
  another table has the name. The script read that one. Examples are `select(left.email, right.order_id) -> filter(right.email = 'x')`, a
  word after a `union` or a semi join that does not keep its table, `SELECT a.email … ORDER BY b.email`, and `SELECT b.*` after a join. Give
  the column a name of its own right after the join, `select(…, b_email = right.email)`, and read that name. Where the build cannot know
  which columns there are, as after a `union` of tables from a database, the name alone is still read.
- **A join whose condition compares two columns of one side,** `on: left.x = left.y`, is refused in Polars. It compared them across the sides.
- **After a left join the right key is empty in the rows without a partner.** It was the left one's value.
- **A right join runs in Polars as a left join with its tables exchanged, and `left.` and `right.` mean those of the text again.** They read
  the table on the other side, or the same one twice.
- **Three joined tables may have a column of one name** where the program reads the second or the third one's by its table. The run ended
  with a `DuplicateError` of Polars, and it still does where nothing of them is read, or of four tables only the last one's.
- **A result that shows every column of such a join** calls what the last table adds `email_right_` and the name of the join, where it was
  `email_right`, also if only two of the three tables have an `email`.
- **Which scripts change:** those of the programs that name the right table's column after a join. Every other script keeps its text.
- **A name without its table is still taken without an error in Polars,** where both tables have it. It is the left table's column, and
  after a right join the right one's. That goes for the `left.x` of a later join too, where both tables before it have an `x`. Write the table
  to it.

### Changed — a bundle comes to its place whole, whichever command builds it (after grammar 0.23.4)

- **`ttrp build` of one document or of a page writes the bundle aside and moves it to its place when it is complete,** as the build of a
  project does. So do `ttrp run`, `ttr deploy` and the language server. A build that has an error leaves the earlier bundle as it was, and
  one that is stopped leaves no part of a bundle there; both could leave a mixture of the old and the new one. A page moves the bundles
  of all its recipes, or none.
- **A file of the earlier bundle that the new one does not have is gone.** It stayed in the folder.
- **A file that the earlier bundle's manifest does not name is taken along,** and the command names it on its error output, but for what a
  run left in `logs/`, `out/` and `staging/`. The build of a project deleted such a file without a word, also an input that somebody had
  put there. A link is not taken along; it is named too.
- **Two builds of one place lose no such file.** When one changes while a build is at work, or something else comes to the place, the build
  stops with exit code 3, leaves what is there and says so. An earlier bundle that cannot go back to its place is kept, and the message
  says where; the build of a project deleted it.
- **Do not build a program while it runs in its bundle:** the folder is a new one after each build, and the run can lose it. The language
  server refuses to build or to run a program while a run that it started is at work there.
- **What stands at the place of a bundle and is none is refused** with exit code 2: a link, a file, or a directory with files and without a
  bundle's `manifest.json`. The build of one document wrote into it.
- **The build of a project leaves the compile record of a program,** `<program>.compile-record.json`, beside its bundle, as the build of the
  program alone does. It was lost.

### Added — a recipe can say which package it belongs to (TTR-P grammar 0.12)

- **`package <name>` as the first line of a recipe's document,** or the key `package` in YAML. What is generated for the recipe stands
  in `<name>.generated` then, so two parts of an organisation can keep their verdicts apart. Without the line everything is as before.
- **Do this first:** a TTR Server translates the queries of placed packages only. Add `<name>.generated` to its
  `TRANSLATE_PLACED_PACKAGES` before the recipe with the line is published, or a query of its verdicts is refused.
- No fingerprint moves. A recipe that gets the line has another generated catalog, and is not approved anew.
- Two texts of one recipe in two languages have to name the same package. On a Markdown page the package that the first lines name is that
  of all its recipes; another one in a later preamble is an error.
- A part of the name cannot be a word that the model's language keeps for itself, such as `staging` or `search`.
- `RecipeModel.programPackage` is `RecipeModel.packageName` now.

### Changed — two mistakes that built without a word are errors (after grammar 0.23.4)

- **A name alone at the top of a document** (`TTRP-PRS-013`), in a recipe, a program, a workflow and beside rule sets, also one
  that is left over behind a statement. It did nothing. So `imports hartland.model` was read as two names and imported nothing. Write
  `import hartland.model`, or take the name out.
- **A text with a blank at its end that the service compares with** (`TTRP-EXP-007`): in a condition and in a cell of a rule set, in what
  one rule set gives to another, in an `if` and a `case` of a workflow, and in a statement of a recipe that joins two databases. The
  service reads every text without the blanks at its end, so nothing is equal to `"open "`: it refused the step, or the rule never matched
  and nobody was told. Write `"open"`.
  `case "open "` of a workflow did run, as `case "open"` does, and has to be written so now. A text that is only written out, such as a
  reason or a `set`, keeps its blanks, and so does an SQL text that a database runs.

### Fixed — NOT IN with empty values, and a sort or a select that lost an expression (after grammar 0.23.4)

- **`x NOT IN (SELECT …)` means what it means in SQL,** in a recipe: no row where the subquery has an empty value, and none for an empty
  `x`, unless the subquery gives no row at all. `NOT EXISTS` is as before.
- **`sort(a - b)` and `select(a - b)` are errors in the flow form,** in a program and in a recipe (`TTRP-EXP-002`, `TTRP-EXP-004`). The
  key was left out, and so was the value. Write `calc { k = a - b } -> sort(k)` and `select(short = a - b)`.
- **Two columns with one name are an error in a recipe** (`TTRP-EXP-006`): two aggregates, as in
  `SELECT customer, COUNT(order_number), COUNT(value) …`, an aggregate with the name of a grouped column, and two columns of a `select`,
  of a `calc` or of a grouping, as in `select(left.customer, right.customer)`. Such a recipe built before, and one of the two was lost.
  Give each a name: `COUNT(value) AS m`, `select(left.customer, asked_by = right.customer)`.
- A recipe with a `NOT IN (SELECT …)` has another statement, so it has to be approved anew. Every other piece keeps its statement and its
  fingerprints.

### Fixed — a column that two joined tables both have was read from the first one (after grammar 0.23.4)

**Look at your own recipes when you build with this version.** Where two joined tables have a column of one name, a later join, a
`GROUP BY` and an `ORDER BY` took it from the first table, whichever one the text names. No error said so. With a `customer` in the return
lines and one in the requests, `LEFT JOIN customer c ON c.sk = r.customer` found the customer of the line and not the one of the request:
a mail address, a name or a sum could be another customer's.

- **Which recipes are touched:** two joined tables or inputs have a column of one name, and a later `ON`, a `GROUP BY` or an `ORDER BY`
  takes it from the second one. Also those that read `right.x` after a `within`, a `latest` or a left join on `x`, and those that join a
  relation or an input with a `WITH` made from it, or one `WITH` twice.
- **How to find them without a run:** build the recipe again and compare `fingerprints.text` in the `manifest.json` of its bundle, or in
  what `ttrp explain` prints. A recipe that is touched has another one and has to be approved anew. Any other recipe keeps it.
- **Whether its rows were wrong is a question to your data.** Where the two columns always hold the same value, the rows stay the same.
- **A program's SQL statement made from the graph had the same fault** and is repaired too. So is a step that runs in Polars: see the entry
  about it above.

What else is right now:

- **`right.x` is the right table's column after a `within` over a key of the calendar and after a `latest`.** After a left join it is
  empty in the rows without a partner. It was the left table's column.
- **A relation or an input joined with a `WITH` made from it, and one `WITH` joined twice, are two tables.** After a `LEFT JOIN` a column
  was empty in the rows without a partner, or both came from the first. The names of their own that the last release asked for are not
  needed any more, and do no harm.
- **`ORDER BY n DESC` sorts downwards in a recipe.** It was refused (`TTRP-SQL-018`, which is gone). In TTR-pandas
  `.sort(by: n, dir: desc)` does so too: there `dir: desc` was dropped without a word, so such a recipe gives other rows now.
- **A grouped `SELECT` gives out what it says:** constants, expressions of a key, and a grouped column under its `AS`. `SELECT DISTINCT`
  may leave a grouped column out, so `TTRP-SQL-021` is gone.
- **The checks of a recipe read the type of the column that is named,** not the first table's (`TTRP-REC-004`, `-103`, `-105`, `-106`).

**New errors in a recipe, for texts that built before.** Each names the place, and the page on recipes says what to write instead:

- `TTRP-EXP-003`: a name that two joined tables have, without its table, where the join does not make the two equal.
- `TTRP-EXP-005`: a column with the name of a joined table that does not have it, while another one has.
- `TTRP-SQL-022`: two selected or grouped columns of one name that the `SELECT` does not name apart.
- `TTRP-SQL-023`: a column in a grouped `SELECT` that is outside the `GROUP BY` and outside an aggregate.
- `TTRP-SQL-024`: an `ORDER BY` of a column that the `SELECT` does not give out.
- `TTRP-PD-011`, `-012`: in TTR-pandas, a key that is an expression, and an order that a recipe has not.

### Changed — a rule set refuses a decimal that it would have to round (after grammar 0.23.4)

- **An `int` parameter of an LLM call takes no `decimal`, `numeric` or `float` column any more** (`TTRP-REC-107`), also none without
  digits after the point. It was taken without a word. Write `cast(round(x) as int)` in the recipe.
- **A key by a function that nobody knows is an error,** such as `trim(code)`. It was `text`. Say the type: `cast(trim(code) as text)`.
- **A decimal with more digits after the point than the input of a rule set has is an error,** `TTRP-REC-103`. It was rounded without a
  word, so 100.004 against a limit of 100 was no longer above it. The message says both types. Write `round(x, 2)` in the recipe, or give
  the input more digits. That goes for a column of a table, an attribute of an entity, a column of a given set and a computed value.
- **A computed value has the digits that a rule set's own expressions give it,** by the same rule: a product has those of both factors.
  A column for which the model gives no digits, a quotient and an average have none. They are taken at their word, as every decimal was
  before. A column of a `UNION` has the most digits that it has in any input. It had the type of the first one, so `0` above a decimal was
  a whole number.
- **A value that nobody knows is not known beside a whole number either:** `coalesce(power(x, 2), 0)`, `CASE … ELSE 0`, and
  `nullif(power(x, 2), 0)`. It was an `int`, so its digits were lost without a word. A rule set, an `int` of an LLM call and a key refuse it
  now, as they refuse `power(x, 2)` alone. Write `cast(… as decimal(12,2))` around it.
- **`numeric` is `decimal`,** also in `CAST(x AS numeric(12,4))`. It was refused by rule sets and LLM calls, and such a cast lost its
  digits: its statement cast to the type without them. A `money` key beside a `numeric` or a `decimal` one is one key now. `money` is
  `decimal(19,4)` for the compiler, so it has four digits.
- **`number` with digits is a `decimal` with these digits,** in the model and in a cast. They were lost, and with them the check.
- **A `because:` prints a decimal with the digits that it has,** also a computed one and one from a table. It had four places there, so
  `{share}` can read `0.50` where it read `0.5000`. Where nobody can know the digits it still has four.
- **A key that the candidates compute from a `bigint` is `bigint`** in the generated catalog and in `recipe.verdictSchema`: `id * 10`,
  `coalesce(a, id)`. It was `int`. A `bigint` counts days and minutes, and leads to the calendar, as an `int` does.
- A cast takes a `bigint` and a `money` column into `decimal`, `int` and text. It was refused with `TTRP-TYP-002`.
- **`ttrp build x.ttrp` refuses a parameter whose value does not fit its type,** such as `type: int, value: 1.5` (`TTRP-REC-021`), in
  the words that the build of the whole project has.
- `DbColumn` in `ttr-metadata` has `length` and `precision`, as `Attribute` has them.

### Changed — the target of a binding may stand in quotes, and one that leads nowhere is refused (after grammar 0.23.4)

- **A column, a view and a query in quotes are found,** `target: { column: "shop.db.dbo.CUSTOMER.EMAIL" }`, and a table in quotes with its
  kind, `"shop.db.dbo.table.CUSTOMER"`. They were lost without a word: the attribute led to no column. `ttr import-pdm` writes every target
  so, and the profile of a YAML dialect may. In canonical YAML it is a plain text after `table:`, `view:`, `query:` or `column:`.
- **Whoever takes this version of `ttr-metadata` finds these columns too,** so a service that serves such a model can answer more than before.
  So a rule that closes a column has to name it, as for any other column. A model without a target in quotes is read as it was.
- **A text that cannot be a name is an error of the load,** `ttr/binding-target-name`, with the line: an empty part, a blank, a hyphen or a
  digit in front. So is a value that is no text.
- **`ttrp build` refuses a recipe that reads an entity whose binding names no table, view, query or column of the model** (`TTRP-RES-005`).
  It does so for the entities behind a query too, with the way there, "`open_invoices` reads `invoice`", and there also for an entity without
  a binding. Before, the statement failed in the service. A column is compared letter by letter, as the statement does, and only
  where the model has the table with its columns. The saved query of a workflow is checked in the same way, for the names after `from`
  and `join`.
- No fingerprint moves, except that of a piece which reads an entity with a target in quotes.

### Changed — one name in two packages is a warning, for the model has one of the two (after grammar 0.23.4)

- **A strict load names each table, view, procedure, foreign key, entity, relation, query, role, drill map and area that two packages
  define** (`duplicate-qname`, a warning), as `ttr-metadata load`, `ttrp check` and `ttrp build` of a project do. The model keeps no
  package in such a name and has one of the two. No command said so.
- The message names both packages and both files: "the package `east` and the package `west` each define the entity `item` …". Give one
  of them another name. What refers to it, a binding or a graph, takes the new name too.
- A query of a project in two packages stays the error `duplicate-query`, and what is an error between two sources stays one.
- No model changes by it, and no load that passed fails.

### Changed — a recipe that is built alone refuses a parameter that has none of the seven types (after grammar 0.23.4)

- **`ttrp build x.ttrp` refuses a recipe with a parameter whose type is not `decimal`, `int`, `text`, `date`, `days`, `working_days`
  or `bool`,** or that has no type or no value (`TTRP-REC-021`). The build of a whole project and the editor have refused such a
  `def parameter` since grammar 0.16, but the build of one document does not read the errors of the model. It took an unknown word for
  `text`, so a number was compared as a text, or the step failed in the service.
- **`integer`, `boolean`, `timestamp`, `datetime` and a type with capital letters are refused there too.** They were understood.
- No fingerprint of a recipe that still builds moves. Who changes a type, for example `integer` to `int`, approves the values again.

### Changed — three names that led to something else, or to nothing, are errors now (after grammar 0.23.4)

- **A route under `review:` of a deployment that nothing decides is refused** (`ttr/automation-unknown-reference`) when a whole
  project is checked or built. `review: { released: … }` beside a recipe that decides `release` was accepted, and no answer was ever
  reviewed. The routes of a workflow are those of every recipe that it asks, also in a loop and in the workflows that it runs with
  `do`; the message lists them. Nothing is said while one of these pieces has an error of its own.
- **A parameter that several packages define is refused where it is named without its package:** `TTRP-REC-021` where a recipe that
  imports these packages lists it, `ttr/automation-invalid-value` where a `review:` names it. The compiler took one for the type and
  could take the other for the value. The validator for the editor says the second one too.
- **The target of a binding that is written with a package is the table, the view or the query of that package.** The package was not
  read, so `bank.db.dbo.CUSTOMER` led to the `CUSTOMER` of any other package. It is an error now where a program or a recipe reads the
  entity, and the message names both packages. If both packages declare the table, the message says which of them the model keeps:
  it has one table of a name. A target without a package, and a table in a file without one, are read as before.
- `Model.sharedNames` in `ttr-metadata` is new: the packages that define a table, a view or a query of one name.

### Fixed — `ttrp checks` says why the service refused (after grammar 0.23.5)

- **The code and the sentence of a refusal are in the message,** such as `the service answered 404: it refused (piece_unknown · …)`. The
  command looked for them in the wrong place of the answer and said only `it refused`. The exit code is 2 as before.
- **A token that is not taken has its reason,** such as `expired`.

### Changed — `ttrp checks` ends with 0 when a branch changed nothing that is checked (after grammar 0.23.4)

- **`ttrp checks` without `--piece` ends with 0 when no piece and no case of the branch differs from `main`'s,** and says `nothing to check`
  with the bundle that was compared. It ended with 1, so a pull request that only changed a page or a grant was red.
- **`--slot main` without `--piece` ends with 2,** before the service is asked: `main` does not differ from itself.
- **A changed piece whose bundle the service cannot read** is said as `NOT READ`, and the command ends with 1.
- **An answer that the command cannot read ends with 2,** such as one without `scores`. It was taken for an empty one.
- **A pipeline that asks for the check has to build and commit the bundles first,** and to let the service load that commit. A branch with
  a changed text and an old bundle has nothing to check either.

### Fixed — `ttr deploy` sends the bundle and not its folder (after grammar 0.23.4)

- **The package is `manifest.json` and the files that it names.** The command packed every file of the folder, also what the last run had
  left in `logs/`, `out/` and `staging/`, which can be rows of a database, and the content behind a link. A `manifest.json` in a folder
  below, such as a copy of an earlier bundle, could even be taken for the plan. **Look at what you deployed after a run in the same
  folder:** the receiving service keeps a package. The package of a bundle in whose folder nothing else lies has the same bytes and the
  same sum as before.
- **What is not sent is named** in one line on the error output, but for what a run left. An input that somebody put into the folder by
  hand is not sent any more: put it into the project and build again.
- **A bundle that is not whole is refused** with exit code 2, and nothing is sent: a named file is missing, is a link or behind one, lies
  outside the bundle, or has been changed since the build; or `manifest.json` is missing or names no file. Build it again.
- **A bundle whose folder is reached through a link is packed whole.** The package was empty.

### Added — golden cases of recipes, workflows and LLM calls

- **A file `tests/*.yaml` that begins with `piece:` holds, in YAML or in JSON, the cases of a recipe or a workflow, or the golden set of a
  `def llm_call`.** `ttrp build` holds each case against the piece and names the file and the line of what does not fit: a step, a
  column, the outcome of a write (`TTRP-CASE-001` to `-007`). `CaseFile` in `ttrp-emit` reads such a file for other programs too.
- **In a golden set, a template's parameter has a value of its type,** as an `automation` service reads an answer: `quantity: five` and
  `quantity: "5"` are refused for an `int`, a day that does not exist for a `date`, a time without its offset for a `timestamp`.
- **A workflow's bundle has its cases now,** unchanged, in `tests/`, with their checksums in the manifest. No fingerprint moves.
- **`ttrp checks` asks an `automation` service to run the cases of a branch** and keeps its answer. It ends with 0, 1 or 2.
- **Changed for recipes:** a file with `piece:` goes only into the bundle of its own piece, where every YAML file of `tests/` went
  before. A file without it still does. `ttrp test` runs the cases of rule sets as before, and says of the others that the
  service runs them.

### Fixed — a workflow whose LLM call names a list that does not exist

- **It is refused, and the build of the whole project says the file and the line.** Before, `ttrp build` ended with a stack trace.

### Changed — a verdict's columns hold every value, and a rule set reads whole numbers of every width

**Before you build with this version: a verdict table that stands already has to be widened.** Its columns for whole numbers go from
`int` to `bigint`, and `automation` refuses a bundle that changes the type of a column in a table, unless it is a version that widens
one by itself. Its changelog says which. The bundle before stays served.

- **A whole number that a rule set sets is `bigint` in the generated catalog and in `recipe.verdictSchema`,** and so is a key over a
  column that the model has as `bigint` or `long`. They were `int`, so the service could not write a value above 2 147 483 647.
- **A key of the type `number`, `money`, `smallmoney` or `real` is `decimal` there, `bit` is `bool`, `datetime2` and `smalldatetime`
  are `timestamp`.** They were `text`: a verdict table with such a key has to be made anew.
- **A key of a type that no column has is an error,** `TTRP-REC-004`; `time` too. It was `text`.
- **A rule set reads `bigint`, `long`, `smallint` and `tinyint` where it reads `int`,** `money` and `smallmoney` where it reads a
  `decimal` with four digits after the point or more, `real` where it reads a `float`, and `nvarchar`, `bit` and `datetime2` where it
  reads a `text`, a `bool` and a `timestamp`. They were refused, with `TTRP-REC-103`. An LLM call takes them for its parameters too, for
  an `int` only the whole numbers (`TTRP-REC-107` before). A `numeric` is refused by both, as before.
- **A key may be a whole number of another width than the candidates',** in a given set (`TTRP-REC-106` before) and in the query of a
  shared context (`TTRP-REC-105` before). So may two names of one type be, for example `text` beside `nvarchar`, `bool` beside `bit`
  and `timestamp` beside `datetime2`.
- **Such a key beside a text or a number with a point is an error now,** for example `bigint` beside `nvarchar` or `money`. Two types
  that only a model writes were taken for the same key, whatever they were.
- No fingerprint moves, so nothing has to be approved again.

### Changed — four texts that built and did something else are errors now

- **A workflow that compares the answer of a template with the template's name is refused** (`TTRP-WF-032`). The step holds the
  whole answer, `{"template":"…","params":{…}}`, or `unknown`, so `if typed.change = "change_quantity"` was never true. A
  comparison with `unknown` stays right, and in a recipe the column holds the name as before.
- **A parameter of a `def template_list` is `int`, `decimal`, `date`, `timestamp` or `bool`.** `text` is refused now, because
  it is free text that an LLM fills in, and the message no longer offers it. Where one document is built alone, a call that may
  answer with any other parameter cannot be asked: `TTRP-WF-005` in a workflow, `TTRP-REC-107` in a recipe. An item of a closed
  list was sent to the model as a list and an unknown word as a `string`, both in silence.
- **An attribute of an entity over a query that is bound to an expression** read the query's column of its own name. It has no
  column now, as over a table: it is absent from the row, and `TTRP-RES-005` says that the expression is not carried out
  yet, wherever an operation of a program names it: a `filter`, a `select`, a `calc`, an `aggregate`, a `join`, or a
  text in SQL that names it with its table. A rule set that needs it from a context is told that the rows do not have it.
  An attribute that no binding names still reads the column of its own name.
- **A package whose second or later part is a schema's name, such as `shop.db`, fails the load** (`ttr/package-schema-word`), and
  the editor marks its declaration. A path with such a package in front was read as another name. In a folder
  such as `model/er/` the tools write no declaration any more: the fix for a missing one, the two suggestions to rewrite one,
  the completion after `package`, `migrate-to-packages` and the edit operations gave `package model.er`. None is called
  missing there now, and the edit operations write the short path, `er.entity.order`.

### Changed — a recipe's manifest says every type, and what a template list may answer

**Update `automation` first, to a version after 0.13.0, if a recipe's LLM call answers from a template list: it has to take both forms
of the schema.** `schemaVersion` stays 5.

- **The schema of an answer from a template list (`recipe.llmCalls[].schema`) has the template `unknown`,** last and without
  parameters, and every parameter may be null: `"type": ["integer", "null"]`, still required. No fingerprint
  moves by it.
- **`recipe.given[].columns[].type` and the type of a key in `recipe.llmCalls[].out` know every type of a column.** `smallint`, `tinyint`
  and `long` are `int`; `money`, `smallmoney` and `real` are `decimal`; `bit` is `bool`; `datetime2` and `smalldatetime` are `timestamp`.
  They stood there as `text`. The workflow's manifest had them right.
- **Approve again a recipe with a given schema that has a column of one of these types:** its `text` fingerprint changes. No other
  fingerprint does.
- **A type that is none of a column's is an error there and no `text`:** `TTRP-REC-106` for a column of a given schema,
  `TTRP-REC-107` for the key of a recipe with an LLM call. `time` is refused too, as a rule set and a workflow refuse it.

### Added — a rule set's table in the manifest of a recipe

- **`recipe.decision.ruleSets[].table` has what the rule set decides by:** its inputs, named values, columns, mode and rows, with the
  cells, the route, the reason and the values of each, in the language's own spelling
  ([Recipes, The bundle](docs/manual/en/18-recipes.md#the-bundle)). A reader of the bundle can show a rule set without its text.
- No fingerprint changes by it, and `schemaVersion` stays 5. The service `automation` takes the field without an update.
- The schema file has the field too: whoever checks a manifest against the file of an earlier version, or reads it with
  `RunManifest` of an earlier version, has to update first.

### Fixed — DISTINCT, UNION and NOT BETWEEN lost a word on the way to the statement

These run as a statement or a script made from the graph: a recipe, a program in the flow form, and a program's TTR-SQL or TTR-pandas in
Polars. A program's own SQL on a database runs as it is written, so there these three were right.

- **`x NOT BETWEEN a AND b` keeps its `NOT`, in TTR-SQL and in TTR-pandas.** It was read as `BETWEEN`: a recipe, or a program
  in Polars, took exactly the rows that its text leaves out, and left out those that it asks for.
- **`SELECT DISTINCT` and `distinct()` give each row once, with its columns.** The statement had none of the columns: it gave one row with a
  column `dummy`, and in Polars a table without columns. Where the columns are not known, or two of them have one
  name, the build stops.
- **A column written to `distinct` is an error now** (`TTRP-PRS-011`): `distinct(customer)` left the column out without a word. For
  one row for each customer write `aggregate { group by customer, largest = max(amount) }`; for the values alone,
  `select(customer) -> distinct()`.
- **`UNION` in TTR-SQL gives each row once where it runs in Polars.** It kept every row, as `UNION ALL` does.
- **A recipe's `SELECT DISTINCT` over a `GROUP BY` has to select every grouped column** (`TTRP-SQL-021`), for one that is not selected would
  be compared too. Group in a `WITH` instead and take the `DISTINCT` over that. In a program in Polars this is not refused yet, and a row
  may come twice, and so may one from a `UNION` of such groupings.
- **Still open:**
  - In a recipe, where two joined tables have a column of one name, a `GROUP BY` or an `ORDER BY` of the second one's column and
    the `ON` of a later join may read the first one's. Until then, give the column a name of its own in a `WITH`,
    `r.customer AS buyer`, and group or sort by that name.
  - `x NOT IN (SELECT …)` keeps rows that a database leaves out, where `x` or a value of the subquery is empty.
  - In a recipe, one `WITH` name joined twice (`FROM a p JOIN a s`) gives the columns of both from the first.
  - In a recipe's `SELECT` with a `GROUP BY` or an aggregate, a constant, an expression of a key and a column that is not grouped
    are missing in the result, and a grouped column comes out under its own name, not under its `AS`.
  - In the flow form, `select(…)` drops an expression without a name. Alone, it gives a column `1`.
- A text without these words keeps its statement and its fingerprints. A recipe with a `DISTINCT` or a `NOT BETWEEN` has another statement,
  so it has to be approved anew.

### Fixed — a recipe that groups or sorts by an expression, or sorts downwards, is an error now

- **`GROUP BY` and `ORDER BY` in the SQL of a recipe take columns only** (`TTRP-SQL-016`, `TTRP-SQL-017`). Anything else was left out of the
  compiled statement without a word: an expression, a function, a `CASE`, an aggregate such as `ORDER BY COUNT(*)`, and a position such as
  `GROUP BY 1`. `GROUP BY customer, upper(channel)` grouped by the customer alone, and a `LIMIT` after such an `ORDER BY` took any rows.
- **`DESC`, `NULLS FIRST` and `OFFSET` were left out in the same way** and are errors too (`TTRP-SQL-018` to `-020`). `ORDER BY value DESC LIMIT 10`
  took the ten smallest. A recipe sorts upwards, with empty values last; `ASC` and `NULLS LAST` may be written.
- **Look at your recipes for such a text,** for the results of such a bundle were wrong. It does not build any more. Name the expression in a
  `WITH` and group by that column, or name it in the `SELECT` and sort by that name. For the largest first, name the negative and sort by it
  ([Recipes, Expressions](docs/manual/en/18-recipes.md#expressions-in-recipes)).
- Every other recipe compiles to the same statement as before. The SQL of a program is taken as before: on a database it runs as it is
  written.
- **A program that runs in Polars still loses all of this without a word,** for its TTR-SQL is made from the graph too. So does TTR-pandas
  there: a `.sort` with `dir: desc` or `nulls: first`, and a key that is an expression.

### Fixed — a binding may write the package of what it binds

- **`shop.er.entity.order` in an `er2db` binding is the entity `order` of the package `shop`** wherever a program or a recipe is
  read, and the package may have several parts, `shop.model.er.entity.order`. Such a text was refused with `TTRP-RES-005`. It
  builds now, with the same result as without the package. A service that runs recipes must read such names too, so update it
  first.
- **A target may write its package and its kind, `shop.db.dbo.table.orders`,** and so may that of a text without any package,
  `db.dbo.table.orders`. A program or a recipe on such an entity was refused too. The entity can now be writable, and an indexed
  column behind an indexed attribute is no member vocabulary of its own any more. `MetadataQuery.erToDb` gives the name of the
  table, `orders`, and no longer `table.orders`.
- **Build again what reads an entity that the world declares `writable`, if its binding writes a package.** Such a text was not
  refused: it read a table of the entity's own name in place of the one the entity is bound to.
- **If a binding, a relation or a foreign key of your model names something with a package of several parts, such as
  `shop.model.db.dbo.orders`, build again what reads it and approve it again:** a recipe, a shared query, and a workflow with an
  operation whose query reads it. It has another fingerprint, whether the entity is `writable` or not.
- **In a program, too, two bindings of one entity or attribute with different targets are an error** (`TTRP-RES-005`), and so is a
  binding that means the entity or attribute and does not lead to it. One table with two different `whereFilter`s is two targets.
  Until now a program took the last of two. The error names both bindings, in a recipe as well.
- `EntityBindings` in `ttr-metadata` is the one lookup in a loaded model: `MetadataQuery.erToDb`, the writability classes, the
  member vocabularies, the model handle of `ttr-concept` and `ttr-report-cli` ask it. `Reference.toQname` reads a package of
  several parts.

### Changed — ttr-translator 0.16.0: a table's own schema in the SQL for PostgreSQL

**A table whose model names its database schema is written with it for PostgreSQL too, so a table outside the connection's search
path can be read and written.** The SQL of such a table changes from `"ITEM"` to `"Sales"."ITEM"`, in reads, in row writes with their
prior read, and in the target of a store.

- **Look at `db-schema` in `modeler.toml` before you take this version.** The schema is quoted, so it must be its name in the database
  letter by letter. PostgreSQL ignored a wrong one before; now it does not find the table.
- A table without a schema in the model keeps its bare name. SQL Server, MySQL/MariaDB and DuckDB are as before.

### Changed — what a fingerprint covers

**Every recipe, every shared query and every operation that names a schema or a query gets a new fingerprint with this version and
needs a new approval, and so does each workflow that calls such an operation.** Build the bundles again. The fingerprints of rule
sets, LLM calls and lists stay.

- **The fingerprint of an operation covers the content of what it names:** its `def query` (language, dialect, text, parameters,
  `skipSecurity`), the columns of the `def schema`s under `request`, `response` and `body`, and the operation under `status:` with
  what that one names. A `description:` and a `label:` are covered nowhere.
- **The fingerprint of a recipe, a shared query and an operation covers what the entities it reads are bound to:** the table, view or
  query, the binding's `whereFilter`, and the column behind each attribute that a statement names; of such a query its content and
  what it reads, and so on through. Of an attribute that counts, its type, `optional` and `isKey` do, and the type and `optional` of
  its column. The key's attributes always count, and so does one with the name of an attribute that a join goes by. With `*` every
  attribute counts, and their order, and so it is where the text does not show which attributes it reads. A relation or a foreign key
  between two things that are read is covered too: a new one or a changed one asks for the approval again. Queries that read each
  other are an error, and so is a name written with escapes (`U&"…"`). Two different bindings of one entity or attribute are
  an error, and so is a binding of something that is read when its name leads to nothing in the model. The byte recipes are
  `ttrp-recipe-text/6`, `/7` with a foreign island, and `ttrp-shared-context/2`; the evidence of a foreign island has `bindings`.
- **`AutomationFingerprints.operation(o, model)` in `ttr-metadata` takes the model** that holds what the operation names. A name
  that leads to nothing, or to two, is an error; in a build it is `TTRP-WF-005`.
- **`recipe.decision.ruleSets[].lists` in a recipe's manifest** names the closed list that an input of the rule set is an item of.
  `schemaVersion` stays 5 and the field is optional, so a manifest built before stays valid. In `ttrp-emit` the entries are
  `RecipeRuleSet`.

### Changed — one verdict entity per recipe

**The service must read this shape before a model is built with this version, and the verdict table must have it.** A service of an
earlier version writes its verdicts in the old shape, to three entities. A service that serves a recipe which reads verdicts must write
the new shape before such a recipe is built with this version.

- **`<recipe>_verdict` is the only entity a build generates for a recipe.** `<recipe>_verdict_detail` and `<recipe>_verdict_current` are
  gone. A recipe that reads one of them is refused as for any unknown entity (`TTRP-RES-001`). A route's `detail:` stays in the
  language and in the manifest.
- **Its key is `run`, `step`, the recipe's key and `ordinal`**, in this order. `route` is no key any more and may be empty; `refused`
  says why a candidate got no route. The named values stand before `parameters_fp`; they were last.
- **`recipe.verdictSchema` has `entity` and `columns`** and neither `detail` nor `current`. `schemaVersion` stays 5; the schema still
  allows the two, so a manifest built before stays valid. In `ttrp-emit` `VerdictSchema.detail` and `.current` may be null, and
  `RecipeCatalogEmitter.emit` takes no key types and nothing of the detail.
- **Names of key columns and named values:** `step`, `ordinal` and `refused` are the entity's own now, and a key column named as any
  of its attributes is refused (`TTRP-REC-000`). A key column named `step`, `ordinal` or `refused`, which the version before built, is
  refused from this version on. `row_no` and `truncated` are free again; `context` stays refused for a key column,
  because the statement of a route's `detail:` writes a column of that name.
- **In a recipe that names a rule set a key column cannot be named `because` or begin with `ttr_`** (`TTRP-REC-000`). Such a recipe
  was built before, with two columns of one name.
- **A key column's name is compared with the refused names without regard to case:** `Context` is refused as `context` is.
  A value of a rule set is compared with the key columns in the same way (`TTRP-REC-104`).
- **The `text` fingerprint of three kinds of recipe changes, so they need a new approval:** a recipe that reads its own past
  verdicts, and one that reads another recipe's verdicts, once it is built with the other's new catalog, because the statement
  names every column of the entity; and a recipe with a foreign island, because its evidence covers the verdict schema.

### Added — recipes that are deployed by themselves, agents that are asked, and decimals with their digits

**The `manifest.json` of a workflow that holds a decimal changes with this version; its fingerprints do not.** A `decimal` column of
`request`, `result` or a step's `out` has `precision` and `scale` beside its type, `19` and `2` when the text names none. Before, it
was written as a float is. A decimal in a `let` has them too, so a `number` without the two keys is a `float`. A `let` that
hands a decimal on, picks one of several of the same type or changes only its sign keeps that decimal's digits; any other has `38` and its scale.
`schemaVersion` stays 5, and `bundle-manifest-v5.schema.json` knows the two keys and takes neither alone.

**The service that serves a project must know this version before the project uses it.** A service of an earlier version refuses a request
with a declared decimal, and it refuses the whole project when that holds a deployment with `recipe:`, a grant as `caller` or
`on_behalf_of`, or a `golem` operation without `response:`.

What is new:

- **A deployment takes `recipe:` in the place of `workflow:`**, for a recipe that is asked for by itself. In `ttr-metadata`
  `WorkflowDeployment.recipe` holds it, and **`WorkflowDeployment.workflow` may be null now**.
- **A grant's `as:` takes the four values of `run_as:`**: `identity.<n>`, `on_behalf_of`, `caller` and `author`. **The type of
  `WorkflowGrant.runAs` is `WorkflowRunAs`**, that of a deployment; it was `RunAsRef`.
- **An operation of the kind `golem` has `agent:` and `question:`**, a text with `{name}` slots. Its `response:` may be left out; it
  then answers one row with the agent's words, in the column `text`.
- **A write may follow what an `llm` step picks out of free text.** The step's answer is of the class its `def llm_call` declares, with the
  conditions and the loops around the step. Before, the class of its arguments counted too, and such a write was `TTRP-WF-021`
  or `TTRP-WF-022`. The same holds when a template went into the step, with two effects on workflows of `llm: closed_list_with_params`:
  - **a write that follows an item picked from a closed list asks for no approval any more.** It did when the step had read a template. The
    manifest says `"approval": "none"`, and no fingerprint changes. A write that takes the template itself waits for an approval as before;
  - **a workflow that hands a template to such a write through a `do` is refused** (`TTRP-WF-025`); it was built before.

What is a warning:

- A `golem` operation without `agent:` or `question:` (`ttr/automation-golem-incomplete`): the service refuses a workflow that calls it.
- A deployment as `caller` or `on_behalf_of` whose workflow asks an agent, itself or through a `do` (`TTRP-WF-031`).
- A client with `may_impersonate: true` and no `user_roles:` (`ttr/automation-no-user-admitted`): no user can use it.
- `user:` or `dry_run:` beside `recipe:` in a deployment, for a recipe writes nothing.
- `TTRP-WF-030` for every output of a write but its `effect`, not only for `refusedBy` and `reason`, and now also in a `return` onto a column
  that the result requires. `coalesce` quiets it, and `if release.effect = "done_confirmed" { … }` does for the columns of the `response`.

What is an error, in texts that use the new properties:

- A deployment with both `workflow:` and `recipe:`, `agent:` or `question:` on an operation of another kind, a slot of a `question:` that
  is no column of the `request:`, and an `agent:` or `question:` that is blank or no text. Before, the four were warned of as unknown
  properties.

### Fixed — one piece, one text (after grammar 0.23.0)

Three things are errors now, each where a command took one of two texts and did not say so:

- **Two Markdown documents that derive different recipes of one name**, such as a recipe in two languages (`TTRP-DOC-002`).
  `ttrp build` compares the documents and names both; `ttrp check` compares what stands derived. Before, the second build replaced
  the first one's recipe and bundle. Documents whose recipes have the same fingerprints and use the same pieces stay one piece,
  now also when each has a directory of its own for it, and a workflow may decide by it: a comment in the SQL may be translated,
  a reason may not. **Not seen:** two documents in two directories with one `--out`, when the one built last is changed and built
  again; it replaces the other's recipe and bundle until the other is built.
- **A recipe written by hand beside a derived one of its name** (`TTRP-PRS-010`), also when the recipe is checked or built alone.
- **A shared query that is written twice**, when a recipe that names it is checked or built alone (`TTRP-REC-105`). The check of
  the project refused it before.

One thing is a warning, and will be an error in a later version:

- **A name that one model text defines twice** (`duplicate-qname`), for every kind of definition,
  but not for what stands inside one, such as an attribute. The model has one of the two. A schema stays the error it is, and a
  query stays the error it is (`duplicate-query`). `ttrp check` and the strict load of `ttr-metadata` say it.

The rest:

- `ttrp test` names a rule set that cannot be read, also one without a golden file. A file or a directory that may not be read,
  and a text that is no UTF-8, is a line with its name and exit code 1; it was a stack trace. A project given through a link has
  its golden cases. `ttrp check`, `build` and `impact` of a project name a document or
  a model text that is no UTF-8 too. A command given one document names that one, and a model text
  in the directory `models`; of one below another model root it says as before that there is no model.
- `ttrp build` of a Markdown document shows what to do beside what is wrong, with `--json` as `suggestion`.
- `ttrp impact` of a shared query has a recipe that names its entity only in `key:`, and a query over tables whose text names
  `er.entity.<name>`.
- `TTRP-WF-030` knows that a value is there in a `case` of a `switch` on it. `TTRP-WF-029` says that `<step>.<column>` alone is
  allowed where `the(<step>.<column>)` is not, and a set used as one value is one finding.
- The YAML linter and the editor leave a `.ttrp.yaml` in a YAML model tree to `ttrp check`.

### Removed — the exporters of recipes (breaking)

A workflow's bundle holds its process, so nothing is exported to another engine any more. What is published already stays
where it is; these get no new version. **Stay on the 0.22 toolchain if you need an export.**

- **Three artifacts are no longer published: `org.tatrman:ttr-emit-n8n`, `org.tatrman:ttr-emit-python` and
  `org.tatrman:ttr-emit-sql-job`.** Remove the dependency; `ttrp-cli` does not bring them along. The last one never exported
  anything: its target `sql_job` always refused. The name is still valid in a world.
- **The command `ttrp emit`** with all its options, `--deploy` included, and **`ttrp conform --replay`** with `--cells`,
  `--server`, `--export` and `--driver`. `ttrp conform` for programs and recipes stays.
- `ttr-emit-camunda` stays with the target `workflow_engine` alone. The targets `camunda_7`, `camunda_8` and `process_engine`, the
  element templates and the DMN skeletons are gone. The names are still valid in a world.
- `ttrp-emit-spi`: `TtrEmitPlugin.supportsRecipes` and `emitRecipe`, `RecipeGraph` and the types beside it. A plugin for programs
  or workflows that was built against the last revision still loads.
- `ttrp-emit`: `RecipeGraphProjector`. `ttrp-graph`: `RegistryGrid`, `RegistryRecipe`, `RecipeExecutorManifest` and
  `ExecutorManifestGate.checkRecipe`. `ttrp-conform`: the package `conform.replay`, the drivers for n8n, Python and Camunda, and
  `EmitDeterminismKit.checkRecipes`.
- The diagnostics `TTRP-TGT-001…005`. `TTRP-TGT-006` stays.
- A bundle has no `recipe.deployments` and no `recipe.executors`, and `bundle-manifest-v5.schema.json` refuses them; `RunManifest`
  still reads them in an older one.

### Added — commands over a whole project

- **`ttrp build <directory>` and `ttrp check <directory>`** take the directory of a `modeler.toml`. The build writes one folder
  per recipe, workflow and program, or no bundle at all when any text of the project, a model text included, has an error.
  A project in which nothing is read is an error, not "0 errors": a model outside `models/` needs `extra-model-roots` in the
  `modeler.toml`. The last line of a check says how much was read, and a text that is passed over is named.
- A build replaces earlier bundles and nothing else, and it follows no link when it clears one. Exit code 3 says that the
  disk refused.
- **`ttrp impact <piece>`** lists every piece that uses one, directly or through others (`--json`), says how each is reached
  and what it did not look into, and **`ttrp test --impact-of <piece>`** runs their golden cases. See `docs/manual/en/23-projects.md`.
- A table of a rule set that is too large to check says so in about a second (`TTRP-RUL-024`). Rows compared in pairs count
  too; before, such a table could run until the memory was used up.

### Added — a piece in YAML

- **A workflow, a recipe or a rule set can be written in YAML**, one piece in a `<name>.ttrp.yaml`. It is read into the same tree
  as its TTR-P twin, so the bundle and the fingerprints are the same. `ttrp build`, `check`, `test`, `impact`, `explain` and the
  other commands take it, also in a project that mixes both forms. See `docs/manual/en/24-pieces-in-yaml.md`.
- **`ttrp print <file>`** writes canonical TTR-P from either form, and with `--yaml` canonical YAML.
- A text that YAML folds into one line and that has a comment is refused: the comment would take the rest with it. Write the
  text after `|`. A value that YAML reads as something else, an anchor, an alias, a tag and a key written twice are refused too.
- `ttr-metadata`: the YAML source leaves `.ttrp.yaml` and `.ttrp.yml` files out; it does not report them as dropped.

### Changed — ten things are errors now (breaking)

A project that checked before may meet one of these with this version:

- **A `decimal` parameter without a scale that a rule set takes as a decimal** (`TTRP-REC-103`). Write the scale:
  `type: { type: decimal, length: 12, precision: 2 }`.
- **A parameter's value with more digits after the point than its scale**, where a rule set takes it (`TTRP-REC-103`). Before,
  it was rounded.
- **A parameter whose scale is larger than the one of the rule set's input** (`TTRP-REC-103`), such as `precision: 3` for a
  `decimal(12,2)`, whatever its value is. Give it the input's scale or a smaller one.
- **A query name that two packages have** (`duplicate-query`, and `TTRP-REC-105` in a recipe that names it). Give one of the
  queries another name. Before, one of the two was read and nothing said which, or the recipe was refused for another reason.
- **A grant of a recipe that no document writes** (`TTRP-WF-027`, and `ttr/automation-unknown-reference` in a check of the
  project). `AutomationValidator.validate` and `validateAutomationProject` take the recipes' names beside the workflows'.
- **A shared query without a column that its entity has, and an entity whose query cannot be read** (`TTRP-REC-105`). Before,
  the first failed when the recipe ran, and the second left a gap in `recipe.objectsRead`. This holds for a query behind another
  query too.
- **A recipe that takes a rule set whose document has an error, or one that is written twice** (`TTRP-REC-100`). Before, the
  recipe was compiled with what could be read of it, or with the first of the two.
- **A rule set that uses a rule set written twice in the project** (`TTRP-RUL-019`). Before, it was given one of the two.
- **A recipe name that the project has twice**, in whatever directories (`TTRP-PRS-010`, and `TTRP-WF-006` in a workflow that
  decides by it). Before, only the build refused it, or the workflow took one of the two.
- **A query that one model text writes twice** (`duplicate-query`). Before, the last one was read and nothing said so.

A refused parameter that an input takes by its name alone is now reported; it ended the command with a stack trace.

### Added — workflows (TTR-P 0.11)

- A `.ttrp` document may hold workflows: `workflow <name> { request: … result: … }` with steps that call operations, ask
  recipes, run other workflows, branch and loop. `ttrp check` and the editor check them, `ttrp explain` prints their steps, and
  `ttrp build` writes a bundle. Diagnostics `TTRP-WF-001…030`. See `docs/manual/en/22-workflows.md`.
- A `call` may have its own `timeout` and `retry`; the manifest has the values in force. The `out` of a `decide` is `{ schema, set }`, as
  that of a `call`.
- A set is read as a whole only where its step has certainly run. A value that may be missing, given where one is required, is a
  warning. A step's name holds no `__`; it and a workflow's name have at most 64 characters,
  each of which an id in XML may hold.
- The compiler follows an LLM's answer to every write: free text never reaches one, and a template needs an approval.
- A workflow's bundle has its process, `bpmn/<workflow>.bpmn`, for the automation service (`binding: 1`). It is written by the new
  target `workflow_engine` of `ttr-emit-camunda`. `TtrEmitPlugin` has `supportsWorkflows` and `emitWorkflow`; a plugin built against
  the last revision still loads.
- `bundle-manifest-v5.schema.json` takes `kind: workflow`. A workflow bundle has no program, islands or waves.
- `AutomationValidator.validate` (and `validateAutomationProject` in `@tatrman/semantics`) takes an optional set of workflow
  names; with it, a deployment or a grant of an unknown workflow is an error.

### Fixed — a slow connect to the member catalog

- `ttrp build --connected` gives the member catalog its whole 30 s to answer. Until now a connection that took more than 5 s
  failed the build. A host that never answers therefore fails it after 30 s, not 5 s. The 30 s hold for each reading: one for the list
  of domains and one for each domain. When the catalog cannot be read, the message says why and names its address, without a user,
  a password or a query.

### Changed — names in the automation model are looked up (breaking)

- **A model whose operation names a column that its schemas lack no longer validates**, nor does a prompt that reads an
  undeclared parameter (`ttr/automation-unknown-column`).
- **`def approval program` is refused** (`TTRP-CUT-026`): write `def approval workflow`.
- **In a project with a `modeler.toml`, a deployment or a grant of a workflow that no document writes is an error**
  (`TTRP-WF-027`) in every `ttrp` command that checks a document.

### Changed — grammar 0.23: programs and services are refused (breaking)

- **A model with `def program` or `def service`, a deployment with `program`, `startable_by` or `debug`, a grant with
  `program:`, or a recipe with a `call` island no longer checks.** Each is refused once with `TTRP-CUT-017…023`, which
  names what to write instead. They still parse and load (`AutomationProgram`, `AutomationService`), and no public class
  was removed.
- Canonical YAML documents need `ttr: "0.23"` (`migrate-yaml --from 0.22 --to 0.23`).

### Changed — a recipe ends with its decision (TTR-P 0.9, breaking)

- **A recipe with an `actions` block or a `turn` island no longer checks.** Each is refused once, with `TTRP-CUT-024` or
  `-025`. The diagnostics that only actions could raise are gone: `TTRP-REC-001`, `002`, `003`, `006`, `007`, `030`, `040`.
- **The compiler writes one bundle manifest, `schemaVersion: 5` with `kind: recipe`** (`bundle-manifest-v5.schema.json`), with a
  foreign island too. Its head has `name`, `fingerprints`, `uses`, `tests` and `files` as a list; `recipe.wiring`,
  `recipe.actions` and `recipe.approvalDependencies` are gone, and so is the writer inside `recipe.foreignEvidence`.
  `RunManifest.fromJson` reads versions 3 and 4 as before. A reader of bundles needs an update before it loads a new one.
- **The text fingerprint of every recipe moves once** (byte recipes `ttrp-recipe-text/4`, and `/5` with a foreign island).
- `RecipeModel` has no `wirings`, `dryRuns` or `actionObjectsRead`; `RecipeManifest.wiring` may be null.

### Added — rule sets, shared contexts and LLM calls in a recipe (TTR-P 0.9)

- A decision may be one call of a rule set: `rules overdue_invoice(overdue: overdue, tolerance: :tolerance)`. It is lowered to
  DuckDB, and the verdict carries the rule set's values and explanation. Diagnostics `TTRP-REC-100…104`.
- A context may be a query of the model read per key of the entity that describes it (`query open_invoices per customer`), a set
  the caller hands over (`given schema …`), or the answers of a `def llm_call` (`llm … per candidate (…)`). Diagnostics
  `TTRP-REC-105…109`.
- The manifest names every piece a recipe uses with that piece's own fingerprint, and the JSON schema an LLM answer must fit.
  A new attribute on a shared context's entity also moves the text fingerprint of the recipes that read it.
- `recipe.objectsRead` has the entities that the query behind an entity reads as well.
  See `docs/manual/en/18-recipes.md`.
- `IslandForm` (`ttrp-frontend`) has the new subclasses `SharedQuery`, `Given` and `Llm`: a `when` over it needs their branches.

### Added — rule sets (TTR-P 0.8)

- A `.ttrp` document may hold `rules <name>(…) { … }`: typed inputs, named values and one decision table or `if`
  (`ttrp-frontend`: `RulesDecl`, `RuleSetChecker`, diagnostics `TTRP-RUL-001…024`). Rule sets use each other across the
  documents of a project, and each has a fingerprint.
- `RuleSetSql` (`ttrp-emit`) lowers a rule set to one SELECT over its candidates, the same text for DuckDB and PostgreSQL.
- An `exclusive` table is checked for gaps and overlaps, a `first` table for rows that can never fire. At run time a
  candidate that not exactly one row matches is refused with `no_row` or `two_rows`, and every candidate gets an
  explanation as JSON (`ttr_explain`).
- `ttrp test <path>` runs the golden cases beside a rule set on an embedded DuckDB. See `docs/manual/en/21-rule-sets.md`.
- `Statement` (`ttrp-frontend`) has a new subclass, `RulesDecl`: a `when` over every statement needs a branch for it.

### Added — operations, LLM calls and clients

- `def operation`, `def llm_call`, `def closed_list` and `def template_list` in `model automation`, `def client` in a world,
  and deployments and grants of workflows. `ttr-metadata` loads them as `AutomationOperation`, `AutomationLlmCall`,
  `AutomationClosedList`, `AutomationTemplateList`, `WorldClient`, `WorkflowDeployment` and `WorkflowGrant`, and
  `AutomationFingerprints` covers operations and LLM calls. See `docs/manual/en/19-automation.md`.

### Added — stored procedure calls in the plan (ttr-plan-proto, ttr-translator)

- `PlanNode.procedure_call` (field 19) with the messages `ProcedureCall`, `ProcedureArg` and `ProcedureOut`: one call of
  a stored procedure with bound arguments, its declared outputs and the output that holds its code. The bytes of existing
  plans do not change.
- `Translator` returns such a plan as it came. It refuses one under another node (`procedure_call_nested`) and one that is
  to become SQL, TransDSL or DataFrame DSL text (`procedure_call_no_text`).
- A Kotlin `when` over `PlanNode.NodeCase` without an `else` needs a branch for `PROCEDURE_CALL`.

### Changed — Kotlin 2.5 and library updates

- **The artifacts are built with Kotlin 2.5.0 (from 2.4.21). A project that uses them needs Kotlin 2.4 or later:** 2.3
  cannot read them. With Gradle they raise `kotlin-stdlib` in your build to 2.5.0. No public API changes.
- Updated with them: commonmark 0.33.0 in `ttrp-doc`; SnakeYAML 2.7 in `ttr-metadata`, `ttr-lexicon` and
  `ttrp-frontend`; JGraphT 1.5.3 in `ttr-metadata`; commons-compress 1.28.0 in `ttr-metadata-git`; SLF4J 2.0.20; Clikt
  5.2.1 in the command-line tools, which now also suggests an option when you forget its `--`; the SQL Server driver
  13.6.3 and HikariCP 7.1.0 in `ttr import-schema`.
- `snakeyaml-engine` stays at 3.0.1. Later versions accept a DEL character in quoted text and tabs as white space, so the
  canonical YAML reader would take documents that it refuses today.

### Changed — security updates of JVM libraries

- **An unclear `ssl` value in a PostgreSQL address is now refused.** This concerns addresses you give to a tool, such as
  `ttr import-schema --jdbc-url`. Until now `?ssl=1`, `0`, `yes`, `no`, `on`, `off`, `require` or ` true` (with a space)
  was ignored: the connection was encrypted only if the server offered it, and nothing said which. Now it fails with
  `Invalid ssl value: yes`. Write instead:
  - `sslmode=require` to insist on encryption. The server's certificate is not checked.
  - `ssl=true` to insist on encryption and check the server's certificate. This needs the root certificate, in
    `~/.postgresql/root.crt` or named with `sslrootcert`.
  - `sslmode=disable` for a connection without encryption. **`ssl=false` does not switch encryption off**, before or now: it
    does the same as no parameter.

  `true` and `false` in any case, `?ssl` and `?ssl=` (both mean true) and every `sslmode` work as before.
- PostgreSQL JDBC driver 42.7.15 (from 42.7.4), Ktor 3.6.3 (from 3.6.2), BouncyCastle 1.87 (from 1.85). Signatures of emit
  plugins made with GnuPG, RSA and Ed25519, verify as before.
- Four libraries that only arrive through others now have a lowest version: Jackson 2.23.1, Guava 33.8.0-jre, json-smart
  2.6.1 and HttpCore 5.5.1. Jackson brings SnakeYAML 2.5. With Gradle, depending on `ttr-yaml`, `ttr-metadata`,
  `ttr-report` or `ttr-translator`, directly or through another artifact, raises them in your build too. Maven does not
  apply such limits from a dependency's POM: set the versions in your own `dependencyManagement`.

### Added — native foreign Python recipe bundles

- A single per-candidate Python context can be checked and built with named typed frames and a materialized downstream decision. Foreign recipes use bundle v4 with exact-body text/3 approval evidence; ordinary SQL recipes retain v3 bytes and fingerprints. The initial boundary uses checked Int64/Float64, unique non-null keys and nullable required non-key columns. Server execution, isolation and adoption are separate.
- JVM consumers must rebuild for the additive pipeline graph and manifest APIs. No grammar syntax or grammar minor changes.

### Added — `[schemas]` bindings in ttr-metadata (SB S1.1)

- `SchemaBindings.read(manifest)` reads a `modeler.toml`'s `[schemas.<handle>]` (`database`, `db-schema`, `dialect`).
  `FileBasedSource` takes them as `schemaBindings` (default none), and each `DbTable` gains `database` / `dbSchema` from the
  binding of its own namespace (a blank value reads as absent); a namespace whose tables get no `db-schema` beside a
  bound one is one INFO notice per source.
  `ttr-metadata load` and `lint` pass their checkout's bindings, so `lint --strict` on a `.ttrm` checkout stays
  `load --strict`; `export` does not, as its outputs carry no address.
- Without bindings, or without `[schemas.<handle>]`, every table stays unbound and the load, `load --json` and `export`
  are unchanged. The 0.22.18 JVM constructors of `DbTable` and `FileBasedSource` remain; `DbTable.copy` gains the two
  parameters, so rebuild callers of `copy`.
- Still not read in Kotlin: package `default-schema`, `[defaults].schema` and slot resolution. Refs and qnames keep the
  handle (`db.dbo.Studium`).

### Changed — Kotlin/JVM dependencies (CR1)

- Upgraded to Kotlin 2.4.21, kotlinx-serialization 1.13.0, coroutines 1.11.0, Ktor 3.6.2, and the Kotlin MCP SDK 0.16.0.
  JVM consumers should rebuild when adopting the next artifact cut.

### Added — ttr-translator 0.14.5: a table's physical schema in the SQL (SB S1.2)

- `ModelTable.physicalSchema: String? = null` is the SQL schema a db table really lives in (its source's
  `modeler.toml` `[schemas.<handle>] db-schema`); `null` or blank is unbound. For the dialects that keep the
  namespace, SQL Server and MySQL/MariaDB, a bound table is written `[<physicalSchema>].[<table>]` and an unbound one
  `[<handle>].[<table>]` as before; Postgres and DuckDB drop the namespace, bound or not. The orchestrator reads the
  binding from its model through the new overload `RelToSqlUnparser.unparseWithParams(rel, dialectCode,
  physicalSchemaOf)`; every existing `unparse` / `unparseWithParams` signature keeps today's output.
- **Binary-incompatible with code compiled against ≤ 0.14.4:** `ModelTable`'s constructors and `copy` changed. The
  grammar-bundle modules that build a `ModelTable` (`ttrp-emit`, `ttr-concept`, `ttr-report-cli`, `ttrp-cli`) work
  with 0.14.5 only from the first grammar tag cut after this one (planned: 0.22.19). Move the translator pin only
  together with that grammar, in one pin move. This is a patch by ruling ✅R559-A (2026-12-05), an exception to
  PUBLISHING.md's "no public API surface change", because every consumer moves in lockstep.

### Added — OpenMetadata snapshot capture (MW P5 S5.5)

- `snapshot --from openmetadata` captures tables or glossary terms as deterministic JSON, applies profile ignores, and records the current batch so recapture can retire removed schemas. The bearer token comes from the environment.
- `import-schema --from file:<directory>` reads captured schema files and resolves composite foreign keys by OpenMetadata column FQN.
- `import-schema --from openmetadata --url … --token-env …` imports live tables and retains the sanitized capture at `<out>/.openmetadata/<snapshot hash>` for generated-file provenance. Dry runs preview the same output paths without retaining a capture.
- `import-glossary` uses the full OpenMetadata FQN for REST term identities and links. Existing raw JSON and CSV imports remain supported.

### Fixed — PowerDesigner real-file imports (MW-P5 S5.4c)

- `pdm/16` disambiguates duplicate relationship Codes by ObjectID order, with located
  rename warnings; the public PD 16.7 `project.cdm` imports and strict-loads in the
  opt-in `TTR_PDM_PUBLIC_CDM` test (input SHA-256 checked; no third-party fixture committed).
  Source: https://github.com/DeytaLevel39/PowerDesigner_Docs/blob/master/src/testpdm/project.cdm
  SHA-256: `e4448550a611932e00e122c381b802a74d052c4ba3bf0c8bef0970ab12873bf5`.
- Input labels stay relative to each `--from` directory; overlapping labels are refused
  with both absolute paths. Package case collisions are checked per output model.
- Unavailable shortcut ends preserve conceptual relation types. An LDM relation with
  an unavailable shortcut end is omitted with one located warning and ignored entry;
  its generation bindings are skipped too (R396-A). Generation links check both ends.
- Skipped foreign keys do not claim duplicate Codes. Shortcut-end joins get one ignored
  entry each, diagram symbols stay under one diagram ignore, and an unreadable lexicon
  is skipped individually without hiding readable owned lexicons.
- SQL type spellings include multi-word names, character units and unbounded precision;
  display widths and fractional-second precision never become TTR integer/date lengths.
- Empty foreign keys are skipped; incomplete joins get one readable located entry each.
  Emptied-package lexicons must carry this input's generated header. Shared XML errors
  retain concise messages and positive positions, including provider failures.

### Added — YAML editor and lint support (MW-P7 S7.3)

- Desktop LSP discovers nearest profile markers and per-file dialect headers,
  indexes the profile engine's canonical ASTs, and provides diagnostics, hover,
  symbols and cross-file definition targets on authored YAML ranges.
- VS Code contributes `ttr-yaml` without global YAML filename associations,
  activates on `ttr.yaml`, and reuses the YAML grammar. Profile changes invalidate
  the index; manual language choices are preserved, and dialect write-back remains unavailable.
  Renames touching YAML explain the refusal; native-only renames continue to work.
- `modeler-lint --profile [reference]` reads YAML roots and runs schema/profile
  `ys/*` and link `xm/*` diagnostics through its configurable rule runner. The loader
  honours tree exclusions and caches unchanged groups; editor refreshes are debounced.
  Explicit profile paths resolve from the working directory, as in Kotlin.
- Closed review-334 parser carry: position-independent concept fingerprints,
  quoted SQL locations, call-entry projections, precise bridge failure paths and
  unknown expression tags read as plain text. Profile type refusals match Kotlin
  on three new shared vectors replayed in both engines.

### Fixed — 0.22.12: YAML layout carry-over (MW-P4 S4.3c, review-388)

- Closure card ids use the captured storage-path package provenance, including the `#<model>` suffix
  of a dialect file's second model, and agree with the catalog and authored layouts (F1).
- YAML sources retain `.ttrg` graphs and their `.ttrl` sidecars alongside native YAML layouts (F2).
  Duplicate names across formats reject both layouts through the existing duplicate-name issue.
- Layout collection honours the prepared `model.ignore` matcher and the tree profile's whole-file
  `ignore` selectors. An invalid or unreadable `model.ignore` fails closed for layouts too (F4).
- The exact 0.22.10 `LayoutFileRef` constructor and its default-argument JVM bridge are restored,
  delegating to format `TTRG`. The constructor is restored; `copy` with the old arity is not (F5).
  Kotlin/JVM consumers must still rebuild together with this grammar-family patch; grammar stays 0.22.
- Newer-format diagnostics preserve the authored version (`layout format 2 is newer than this reader`),
  and schema error locations guard nullable property names (F6/F7).
- In a YAML model tree, top-level `layouts/` is reserved for layouts and is never model content,
  even when layout serving is disabled (F8).
- Known limit — F3 is carried by ✅D-MW-112 to S4.3d / 0.23.0: with `layouts = false`, a YAML layout
  write still changes a filesystem YAML source's version and can produce a spurious `modelChanged`.
  The model data is unaffected. No storage SPI or version hashing changes in this patch.

### Fixed — TS profile operands match Kotlin (MW-P7 S7.2b)

- `@tatrman/profile` resolves links from live run records first, falling back lazily
  to sidecars only when no record matches the key and kind. Stale names and packages
  no longer make renamed or moved records ambiguous.
- `link … as: ref` emits qualified `{ref}` values without adding package imports.
- `package: {at, verbatim: true}` keeps the written path, converting `/` to `.`;
  invalid paths raise located `ys/package-invalid` errors.
- `rename`, `shape` and `link` honour `required: warn` for absent or explicit-null
  inputs, reporting located `ys/key-missing` warnings while continuing the run.
  Shared Kotlin-produced operand vectors include the captured sales/billing XMI
  records, warning reports and refusal positions. Both Kotlin and TS replay the
  exact operand roster in CI, including full refusal messages. Profile schema
  negations and canonical type refusals now use Kotlin's diagnostic text in TS.

### Added — Native YAML layouts (MW-P4 S4.3, library reader)

- `YamlFileSource(layouts = true)` reads authored `layouts/**/*.yaml` / `.yml` as VL format-1 layouts,
  resolved against the same loaded model as `.ttrg` layouts. `layouts/agent/**` is ignored. Layout files
  are excluded from model/profile parsing, including when layout serving is disabled.
- Invalid layouts are isolated from model loading. Missing or ambiguous cards are omitted from the
  served objects and positions and reported with `vl/layout-unresolved` at the authored YAML span.
  The existing missing/ambiguous response fields retain the unresolved refs.
- `closureLayout(snapshot, closure, schema = "er")` projects a resolved tag closure onto ER entity
  cards or DB table/view cards (`schema = "db"`), with deterministic grid placement grouped by package
  (D-MW-108). It uses the captured snapshot's package provenance and adds no cards outside the closure.
  The HTTP route and its server pin adoption are MW S4.3b.
- JVM compatibility: `LayoutFileRef` gains a format parameter. Rebuild Kotlin/JVM consumers together
  with this grammar-family patch; already compiled consumers are not binary compatible. Grammar stays 0.22.

### Added — `package: {verbatim: true}`; `import-xmi` makes one TTR package per UML package (MW-P5 S5.3a, ✅D-MW-91)

- The profile engine's `package` op takes `verbatim: true`: the string at `at` is the package path as written, `/` → `.`
  the only change. Beside `mapping`/`default`, or without `at`, the profile is `ys/profile-invalid`; a path that is no
  TTR package path is the new `ys/package-invalid`, at the tree's first record.
- The `xmi` front-end reads one tree per UML package; `ttr-mdg/1` and `ea-erd/1` take the package from it, so
  `import-xmi` without `--package` writes each UML package as its TTR package (`--package` still puts all in one).
  An EA root package such as `Orders` is no TTR package path: rename it, or give `--package`.
  The document is parsed once and each package's tree is a view of it, so time and memory grow with the document,
  not with packages × document; the 6M code-point input budget is per input, as before. A UML package above an
  element whose name is empty or contains `/` is `ys/profile-invalid` at that package (it would merge with another).
  A `package` `mapping` without `at` keys on the input's stem; a `files:` glob sees `<stem>/<package path>`.
- A child profile that restates `cn-from-uml: false` no longer fails inside its parent (review-372 N1).
- `link` resolves among the run's records first and reads the root's sidecars only when none matches, so a renamed or
  moved record's stale sidecar entry no longer makes its link ambiguous (✅D-MW-100).
- `link` takes `as: ref`: each result is written `{ref: <qualified qname>}`, a reference the loader resolves, and no
  package is imported (✅D-MW-101). Without it the qname stays a string, as before.
- `ea-erd/1` links a relation's ends by the end class's `xmi:id` (`as: ref`), so every end is a qualified reference and
  an end in another UML package resolves. `ttr-mdg/1` still resolves every reference by name, so a multi-package XM
  world splits but does not link across packages.
- The reader's rename delta reads the previous `<package>.sources.json` files under `--out` that were generated from
  the same input (their `generated-from` path; the hash is not compared), and pairs foreign ids across packages: an
  element moved between UML packages is a `delta.renamed` entry with `package: {from, to}`. Another input's sidecars in
  the same `--out` are not compared, and a renamed input starts a fresh generation. A previous package the run emits
  nothing for is listed in `delta.emptied` with its two paths, and its entries that went nowhere are `delta.removed`
  (`{qname, foreignId?}`); the run does not delete that package's files.
- `rename`, `shape` and `link` take `required: warn`: a record where `at` selects nothing or `null` gets one warning, the new
  catalogued `ys/key-missing`, located at the record and naming the property not written; the run goes on
  (✅D-MW-98). `ttr-mdg/1` and `ea-erd/1` declare it on a relation's two ends, so an association without EA's
  connector ends is reported instead of passing silently.

### Fixed — 0.22.10: an obligation action's `working_days` due declares the calendar read (AU-core S2.4f, D-249/D-251)

- `ttrp-graph` `ActionCalendarReads`: the Server counts an obligation action's due date over the governed calendar,
  so a `due` in working days now makes the recipe read the model calendar. An obligation action is one with
  `sinks: { native: obligation }`, such as `expect`. `objectsRead` gains the world's calendar entity
  (`er.entity.date_dim` on the fixture world), as `working_days(between:, and:)` already did, and the D-94
  declared-scope check now admits the read. Two sources count:
  - the wiring's `due:`, when it types as working days: `3 working_days`, `working_days(:settlement)`, a
    working-days parameter `:settlement`, or a `case` of those, including in a wiring selected by `when:`;
  - the action's own `due: <n> working_days`, even when the wiring sets a `due` of its own (`2 days`,
    `:as_of`), as writer defaults already do.
- An approval action's `due` (`approval: required`, `by:`, `due:`) is the process engine's user-task date and
  declares nothing. `days`/`weeks` dues read no calendar. Nothing is lowered and no SQL changes.
- Out of scope: a `due` inside a nested action call (`action: x { … }`) and the callee's default. They stay outside
  the class's direct-action contract.
- Bundles that move: a recipe that wires an obligation action with such a `due`; in the fixtures, decide_return
  (`objectsRead`, the README's "What it reads", the manifest hash). hartland must rebuild and re-approve
  `decide_return` (`approve-all`).

### Changed — 0.22.10: an obligation action's working-days due needs a unique calendar (AU-core S2.4f)

- A recipe that wires an obligation action with a working-days `due` (its own or the action's default) now needs
  exactly one entity with `semantics { role: event_date }`. With none or several, the build fails with
  `TTRP-FN-002` "a `due` in working days needs the model's calendar …". The error points at the `due:` argument, or
  at the wiring's action when the `due` is the action's default. Before 0.22.10 such a recipe built and the Server
  refused its due date at run time.
### Fixed — 0.22.10: perform bodies send key objects (AU S1.5.10, ttr-server §1.2)

- `ttr-emit-camunda` (C7 Spin and C8 FEEL) and `ttr-emit-n8n`: every emitted `perform` body sends
  `keys: [{<key column>: value, …}]`, one object per row naming every recipe key column, for a one-column key too.
  Before, a one-column key sent the bare value (`{"keys":[4711]}`), which the Server refuses with 400: its
  `PerformRequest.keys` is a list of objects (contracts §1.2, R254-A). Camunda two-column keys are
  unchanged. n8n's two-column `perform` body was a JavaScript syntax error (`r => {…}` read as a block, so the perform
  node could never run) and now sends the object.
- The `outcome` body's `key` takes the same object, for the same reason (`OutcomeItem.key` is an object): the mail
  delivery outcome in both Camunda dialects and both n8n mail paths (per row and digest).
- Unchanged: the Open's `port.key` (the caller's key; the answer Open's column-named object), the engine-local
  `ttrKey` (the approval user task and the mail worker read it bare), the python client (already sent objects).
- Exports that move: every Camunda/n8n export with a one-column key and a Server-performed or mail action, and every
  n8n export with a multi-column key and a Server-performed action. hartland
  must re-export, re-approve (`approve-all`) and redeploy.

### Added — `import-xmi`: the `xmi` front-end, `ttr-mdg/1`, `ea-erd/1`, the sidecar rename diff (MW-P5 S5.3)

- `ttr-import` gains the `xmi` front-end: XMI 2.1 (Enterprise Architect flavour) through StAX, no DTD or external
  entities, in the declared encoding. Every non-package element is keyed by its `xmi:id`; references are `{"$ref",
  "@name"}`; stereotype applications and EA's extension (properties, tags, connector ends) fold into the element;
  diagrams are stubs a profile ignores; element objects sit on their XML lines, so diagnostics carry real positions.
- Two shipped profiles. `ttr-mdg/1` reads back what `ttr-metadata export xmi` writes (cn, er, md); on an invented world
  the round trip is AST- and semantics-dump-equal and the re-export byte-equal. `ea-erd/1` turns a plain ERD into an er
  package, and a cn skeleton with `is_a` only for a child declaring `cn-from-uml: true`.
- Reader-level profile keys `foreignId` (the sidecar's `foreignId`; for XMI a UUIDv5 of the `xmi:id`) and
  `cn-from-uml`. The report gains `delta.renamed`: the sidecar diff by foreign id against the previous generation.
- `ttr-metadata import-xmi --from <file> --profile ttr-mdg/1|ea-erd/1 --package <name> --out <dir>`.
- Edges: a property's `type` is read in both XMI forms (`type="X"` and EA's `<type xmi:idref="X"/>`); an association
  has `from`/`to` only from EA's connector ends; an element without `xmi:id` (an `href` proxy) is a located error; the
  rename delta pairs qnames within a kind; a profile's own cn operations under an inherited `cn-from-uml: false` are an
  error (`cn-from-uml` has no schema default).
### Fixed — the YAML schemas no longer hold ~240 MB for the life of the process; an over-budget dialect file is refused before the engine; `whereFilter` on the typed mapping (MW-P4 S4.2a)

- `ttr-yaml`: `model-yaml.schema.json` and `profile.schema.json` are built with networknt `preloadJsonSchema(false)`:
  a validator is built when a document first reaches it. Before, every `$def` was preloaded, about 142 000
  `JsonSchema` and 2.85 M regex nodes. Heap retained after one `yaml` load and a full GC (SerialGC):
  - canonical demo-cs: 236 → 16 MB;
  - the dialect demo-cs tree: out of memory at 256 MB → 51 MB;
  - a 48-file dialect tree (about 330 k code points): 400 → 57 MB, and it loads faster.

  Validation outcomes are unchanged (the full `ttr-yaml` and `ttr-profile` suites).
- `ttr-profile`: `ForeignTree.read` refuses a dialect file of more than `MAX_YAML_CODE_POINTS` code points before it
  is decoded and before any profile runs. The refusal is `ys/profile-invalid` "Canonical document <label> exceeds
  6000000 code points" at 1:1 of the file's label; before, the reader refused it as "The incoming YAML document exceeds
  the limit". The budget is per file: files that each fit run whatever their total. A `yaml` source drops the refused
  file and loads the rest. `report.json` is unchanged.
- `ttr-metadata`: `Er2DbEntityMapping.whereFilter: WhereFilter?` is the explicit `def er2db_entity`'s `whereFilter`
  with its authored line and column: `WhereFilter.Sql` for `{sql: …}`, `WhereFilter.Fields` for any other map.
  Additive; null when absent and on inline mappings. A server serves it as `<entity>__filter` (✅D-MW-67 (c′)).
- `ttr-metadata`: a `def er2db_attribute` whose target is a bare column now anchors under the standalone
  `er2db_entity`'s table, as the inline spelling does. Before, it dangled as `db.dbo.<COL>` (review-245 Found (d)).

### Added — profile `unknown: error | ignore`; `skos/1` and `om-glossary/1` drop what they do not map (MW-P5 S5.2c)

- A profile header takes `unknown: error | ignore` (schema-checked; default `error`, the P3 invariant: an unconsumed
  key is `ys/unknown-key`). The nearest profile of a chain that declares it decides, so a reader's overlay or `--package`
  child inherits it and a child declaring `error` restores the invariant (✅D-MW-89, profiles contracts §2).
- With `ignore`, a key no operation consumes is dropped whole and reported once per (file, record kind, key path) in
  `warnings[]` as `{file, line, column, path, in, key, count, message: "not in this profile"}`: located at the first
  occurrence; `in` the record kind (absent for a file-scoped key); `key` the pointer relative to the record with list
  indices as `*`; `count` the records it was dropped from (a file-scoped key: its occurrences). Other warnings keep
  their bytes. `ttr-profile`: `UnknownKeys`, `ProfileDefinition.unknown`, `ProfileWarning.scope/key/count`.
- `skos/1` and `om-glossary/1` set `unknown: ignore`: a SKOS export's `dct:created`, `rdfs:label`, `owl:sameAs` or
  SKOS-XL labels, or a column outside OM's glossary export, no longer stop the import (✅R350-D). `import-glossary`
  prints each as `not in this profile: <key> in <kind> (<n> records)`. What still errors: unreadable input, a record
  without an id. `om-tables/1` and every other profile are unchanged.

### Added — `import-glossary`: the `turtle`, `rdfxml` and `csv` front-ends, `skos/1`, `om-glossary/1`, lexicon emission (MW-P5 S5.2)

- `ttr-import` gains three front-ends. `turtle`/`rdfxml` parse with Jena RIOT (`org.apache.jena:jena-arq` 5.6.0 is now
  a runtime dependency of `ttr-import` only, protobuf excluded, ✅D-MW-81 (a); `ttr-metadata` stays Jena-free) into the
  subject map `{subjects: {<iri>: {"@id", "@local", <predicate>: [<object>…]}}}`. IRI objects are `{"@id", "@local"}`,
  literals `{"@value", "@language"|"@type"}`, predicates compacted with a fixed namespace table (`skos:`, `rdf:`, …),
  everything in bytewise order, so one graph gives one tree in either syntax. A blank node is `_:` + 16 hex digits of
  its content's SHA-256 (a blank-node cycle is refused); relative IRIs resolve against `file:///` whatever the file is
  called; language tags are written `en_gb` for `en-GB`. Tree spans are labelled `<file>#subjects`. `csv` reads RFC 4180 into `{rows: [<row>…]}` keyed by the header, an empty cell absent, each row
  on its CSV line.
- Shipped profiles `skos/1` (SKOS → a `cn` skeleton: `def kind` per `skos:Concept`, `label`/`description` language
  maps, `broader` → `is_a`, `related` → `relations: [{type: related, to: …}]`; schemes, collections and subjects
  with no type it names are skipped into `ignored[]`, an untagged label is English with a warning) and `om-glossary/1`
  (an OpenMetadata glossary CSV export; non-Approved, unlisted or empty states skipped).
- A third reader-level profile key, `lexicon: [{target, at, id, terms, form?, language? | locale, split?}]`
  (schema-checked; ✅D-MW-81 (d)): `Reader` emits one `lexicon` document per package and locale
  (`<pkg>/lexicon.<locale>.ttrm`, `model lexicon locale <id>`), one `def term <id>_<locale> { for: cn.<id>, forms }`
  per concept.
- `ttr-metadata-cli import-glossary --from <file> [--syntax turtle|rdfxml|csv] --profile <p> --out <dir> [--root]
  [--overlay] [--package] [--dry-run] [--format text|json]`, with the outputs, report and exit codes of
  `import-schema --from file:`.
- Report: `ignored[]` entries carry the S5.2a `record` field; the Markdown section folds the key beneath a front-end's
  record collection (`/subjects/*/skos:altLabel`) as it folds list indices. `FrontEnd` gains `records` (default
  null) and `ReaderOptions` gains `lexicon`.
- **Changed in `ttr-profile` (review-350, ✅D-MW-87; profiles contracts §2/§3):** `kinds` takes `unmapped: error | skip`
  (default `error`, so existing profiles behave as before) and a list-valued kind (`kind: /rdf:type/*/@local`) takes its
  first element `mapping` names. `each … key:` takes `missing: <literal>`; a missing key without it skips the element,
  and a repeated key keeps the bytewise-first element — both report warnings, no longer errors, so
  `ys/each-missing-key` and `ys/each-duplicate-key` are retired from the diagnostic catalogue. `ApplyReport` gains
  `warnings` (in `reportJson()` only when non-empty) and `ApplyResult` gains `origins` (each record's input file and
  node), which the lexicon joins on.

### Fixed — ttr-translator 0.14.4: ragged string literals widen to VARCHAR (ttr-server#428; AU-core S2.4d)

- A CASE/UNION of ragged string literals is VARCHAR, not padded CHAR. SQL validation and plan.v1 REL_NODE
  decoding use the same type-system rule, preserving exact route strings on PostgreSQL and MSSQL. Equal
  typed CHAR branches keep their fixed width; datetime precision rules are unchanged.

### Fixed — ttr-core: a second latest(...) over the same date column reduces by its own alias (ttr-server#434; AU-core S2.4e)

- A bare `latest(by: d, per: …)` now reduces by the `d` of the instance **the last join brought**, whichever side
  that join put it on. hartland's `stock_at_center` joins the inventory twice (the line's item, then its requested
  variant) and reduces after each join. Its second `latest` used to reduce by the first inventory's `as_of_date`
  instead of the variant's `as_of_date0`. It therefore kept every variant snapshot, and the way's routes repeated a
  line once per snapshot (`route keys must be unique`).
  - The rule: each column remembers the join where it entered the chain, and `d` is the one with the most recent
    entry. When both sides' columns enter at the same join, the LEFT one is taken, as elsewhere in TTR-P.
  - The recipe checker types and date-checks that same column, and the SQL reduces by it. The checker passes its pick
    to the emitter, so the two cannot disagree.
  - A qualified `by:` (`stock.as_of_date`) is unchanged. Other bare references keep reading the left column of the
    name.
- `latest` is NULL-safe on its date: a group whose `by:` dates are all NULL (a LEFT join that matched nothing) keeps
  its rows. Before, the first `latest` dropped a line with no stock of its item. A NULL date beside a real one is still
  not the latest.
- `latest` lowers to an equi INNER join of the rows to their group's max (on the `per:` keys, review-119 M6), then
  `filter(d = max or max is null)`. It used to be a semi join on `d = max`. The date is compared as itself, never as
  text, so it is exact on every engine. A SQL Server `datetime` cast to text drops its seconds (#421 tracks that for
  the `per:` keys).
- Every bundle with a `latest` changes its SQL text, and the hashes and fingerprints derived from it. Rows are unchanged
  where every group has a date. Rebuild and re-commit recipe bundles.

### Changed — an overlay re-kinds a definition; `overridden[]` reports additions (MW-P5 S5.2b, ✅D-MW-84)

- An overlay entry's `kind: <value>` re-kinds a top-level **cn** definition when the value is a cn stereotype
  (`kind`, `subkind`, `variant`, `role`, `event`, `phase`, `quality`, `relation_type`; ✅R346-A). Only the emitted
  keyword changes (`def kind Customer` → `def role Customer`). The document, the qname (`overridden[]`, the
  `.sources.json` sidecar, links) and the identity checks keep the transform's kind. It is reported as
  `{qname, property: "kind", from: <old kind>, to: <new kind>}`; a re-kind to the current kind changes and reports
  nothing. Any other `kind:` value, and `kind:` on a record of any other model, is a property, as before (the cn
  stereotype reference `kind: Invoice`). A sourceName that fans out to several records sends a re-kinding `kind:` to
  the cn record. A canonical-validation error inside a re-kinded definition keeps its dialect location and names the
  overlay entry that re-kinded it.
- `overridden[]` now also lists every property the overlay **added**, with `from: null`. Before, only replaced values
  were listed. `Overridden.from` is `JsonNull` for an addition. A report with an overlay that only adds properties is
  therefore no longer byte-identical. ttr-import's report Markdown says so: an empty `Overridden` section now reads
  "No overlay entry set a value."

### Changed — ttr-emit-camunda: the approval row's answer is decided at its Open (ttr-server D-159/D-228/D-233; AU-export S1.5.7)

- The process-engine approval row's answer Open is its one call to the Server, which decides the approved key and
  closes the answer run at that Open. The row continues only on `status: closed` with `answer.decision: commit`
  (201, or 200 replayed). Anything else (`waiting`, `409 answer-unmatched`/`*-stale`, another 4xx) reaches
  `run refused` and is never counted as decided. A non-2xx refusal keeps the Server's status and body in
  `ttrRefusedReason`; a 2xx that does not commit leaves it null (the answer's `status` is the row-local
  `ttrAnswerStatus`, in the history). A `202` (the same key still in flight) rolls the completion back like a 5xx.
  The answered `port.key` is the column-named key object. `ttrAnswerRunId`, `ttrAnswerStatus` and
  `ttrAnswerDecision` are row-local.
- The process-engine target asks for an `approval: required` action whose rows the Server holds (native sink
  `transition`, `writer` or `obligation`; grammar 0.22: `native: transition`, `process_engine: door`) and never
  performs it directly; the Server applies it once the answer is verified (D-230). The Server holds those rows at the
  run's close, so the engine asks after the close: `closed` ends the evaluation, `waiting` asks per selected row, and
  anything else refuses. An approval action with another native sink, or none, is performed as before. Customer
  `camunda_7`/`camunda_8` exports are unchanged.

### Fixed — ttrp-frontend no longer depends on ttr-metadata-cli (AU-export S1.5.9, MW S4.1 fat-jar failure)

- `ttrp-frontend` no longer depends on `ttr-metadata-cli`. At 0.22.6 every reader of the model carried the CLI's
  runtime (clikt, mordant, jna, `slf4j-nop`, ttr-import), and ttr-server's automation `shadowJar` failed with
  `Zip64RequiredException`. `ttrp-frontend`'s runtime dependency report shrinks from 138 to 98 lines.
- The `[packages]` manifest read now lives in `ttr-metadata`: `PackagesManifest.read(path)` returns the layout and the
  manifest's issues. The outcomes are unchanged: a missing key is `flexible`, an unknown value warns, a malformed or
  unreadable file is `manifest-invalid`. `MetadataLoadCli.readManifest` delegates to it. `ttr-metadata` now takes
  `org.tomlj:tomlj` as a runtime dependency.
- A build guard, `libraryCliEdges` in the root `check`, fails when a non-`*-cli` module depends on a `*-cli` module, and
  names the edge. There are two named allowances: `ttrp-lsp → ttrp-cli` (the LSP launcher is an application) and
  `ttr-concept → ttr-metadata-cli` (the `ttr` launcher still lives in the published library). The guard also fails when
  an allowance is no longer needed. It reads `api`, `implementation`, `runtimeOnly`, `compileOnlyApi` and their
  `testFixtures*` twins.
- `ttrp-cli`, `ttrp-lsp` and `ttr-designer-server` now declare `slf4j-nop` themselves (review-340). Before this change
  they got it only through the removed edge, and without it the released `ttrp` printed `SLF4J(W): No SLF4J providers
  were found` on stderr. An application binds its own SLF4J provider; a library never does.
- `MetadataLoadCli.readManifest` is deprecated in favour of `PackagesManifest.read`.

### Added — `each`, `split` and the `kinds` null-skip in the profile engine (MW-P5 S5.2a, ✅D-MW-81)

- An eleventh operation, `each` (`in`, `at`, `to`, `shape`, optional `key`): the list at `at` → one `shape` template
  per element, in order. `$item` / `$item/<pointer>` inputs read the element and plain pointers read the record. With
  `key` the result is an object keyed by each element's string at that pointer. New codes `ys/each-not-a-list`,
  `ys/each-missing-key` and `ys/each-duplicate-key` (located at the list or the element).
- `values` takes a `split: "<separator>"` operand instead of `mapping`/`default`: a string → its trimmed non-empty
  parts. The separator is matched without surrounding whitespace, and an empty or blank one splits on whitespace runs. A
  non-string raises the new `ys/split-not-a-string`.
- A `kinds` mapping value `null` skips the record (no emission, no error), and nothing beneath it is discovered or refused. The record is listed once in `ignored[]`
  with the new optional `record` field (its id) and `reason: "kind mapping null (<pointer> = <value>)"`. `Ignored`
  gains `record: String?`. Reports without a skip are byte-identical.
- `profile.schema.json`: the `each` op, the `eachTemplate` definition, `split`, and `null` as a `kinds` mapping value.
  `ShapeOp`'s template fill is now the shared `fillTemplate`, with no change in behaviour.

### Added — the reader harness: `ttr-import` and `import-schema --from file:` (MW-P5 S5.1)

- New module `org.tatrman:ttr-import` (grammar bundle): a `FrontEnd` (pure parser → located `ForeignTree`s), the
  `json` front-end (JSON or YAML through ttr-yaml's nodes), and `Reader`, which runs a profile over the trees and
  writes each emitted document as `.ttrm` through `TtrRenderer` with the generated-from header, definitions in bytewise
  qname order. It also writes the `<package>.sources.json` sidecar and a report (`{ignored[], overridden[], packages[],
  warnings[]}` plus a Markdown PR-body section). Shipped profiles live in the repository's `profiles/` and are bundled
  as resources; the first is `om-tables/1` (an OpenMetadata `/api/v1/tables` export → `db`).
- `ttr-metadata-cli import-schema --from file:<export> --profile <p> --out <dir> [--root] [--overlay] [--package]
  [--dry-run] [--format text|json]`. Exit 0 / 1 (a located profile error) / 2 (usage). `--from openmetadata` is
  reserved for S5.5. The JDBC `import-schema` in `ttr-import-schema` is unchanged.
- `profile.schema.json` accepts two top-level profile keys that only ttr-import reads: `skeleton` (every generated `cn`
  definition becomes `abstract: true`, D-14) and `sourceName` (a record-relative pointer whose string becomes the
  sidecar's `sourceName`). The ten operations are unchanged.
- `ttr-profile` (review-330): `ProfileEngine.apply` takes an optional `sourceName` pointer (an API argument, not an
  operation), so a run's records carry it for `by: sourceName` links and overlay keys on the first import
  (✅R330-A). `ProfileResolver` takes an optional provider of shipped profiles: a bare identity resolves to a catalog
  entry first, then a shipped profile, so a user profile can `extends: om-tables/1` (✅R330-B). `Bytewise` is public.
- `ttr-yaml`: `readBoundedYaml(path, what)`, the bounded strict-UTF-8 reader `readProfileYaml` now delegates to.

### Fixed — REL_NODE re-entry keeps an author's parameter cast; decode failures say what failed (translator 0.14.3, ttr-core#407)

- `ttr-translator` — `ParameterTyper` unwraps a `CAST(? AS T)` over a declared parameter only when `T` is the crutch
  type the bridge's typed retry writes for it (the declared type; `VARCHAR` for a type outside the surface table). An
  author's cast to any other type stays, over the re-typed parameter. The crutch type has one definition
  (`SurfaceTypeMapping.crutchType` / `crutchKeyword`), read by the bridge and the typer alike. Before, `'… ' || CAST({days} AS VARCHAR)` over an `int` parameter lost its
  cast. The ER plan then concatenated a bare `int`, and the REL_NODE re-entry (`target=ER → REL_NODE → target=DB`)
  failed with `rel_node_schema_resolution_failed`. Without `||`, the cast vanished from the plan silently.
- `ttr-translator` — the REL_NODE decoder keeps a NULL literal's encoded type for `text`, `bool`, `int` and `float`
  (`CASE WHEN x = 0 THEN NULL ELSE x END`), so the two-half plan no longer re-encodes it as `unknown:NULL`. A
  `datetime` NULL stays untyped: the tag folds DATE, TIME and TIMESTAMP, which have no common type.
- `ttr-translator` — a REL_NODE decode failure keeps the code `rel_node_schema_resolution_failed`. Its message now
  names the exception class, its message and the plan node that failed (`IllegalArgumentException: no message at
  PROJECT`), where before it was the exception's message or "references unresolved schema". The failure is logged at
  WARN with the stack; a Calcite engine assertion is reported the same way. New `PlanNodeDecoder.decodeNamed`
  throws `PlanNodeDecoder.DecodeException(nodeCase, cause)`; `decode` throws the original exception, unchanged.

### Fix — the `ttr-plan-proto` wheel ships `translate.v1` (`translator.proto`)

- The wheel now generates `org/tatrman/translate/v1/translator.proto` (`Language`, `SqlDialect`) beside `plan.v1`.
  The Maven jar has always carried the file; the wheel did not, so a Python consumer could not compile a `.proto`
  that imports it — ttr-server's `query.proto` and `translate.proto` both do (`RunRequest.source_language`). No
  `.proto` changes: the files are identical to `translator/v0.14.1`'s, so the next wheel is meant to be cut as
  `python-plan/v0.14.1-RELEASE`, matching the Kotlin pair it describes.
- `org.tatrman.translate` and `org.tatrman.translate.v1` ship as namespace packages (no `__init__.py`), like `org` and
  `org.tatrman`: ttr-server generates `translate_pb2` into the same package, and a regular package would hide it.

### Fixed — process-engine Open metadata (AU-export S1.5.6)

- `ttr-emit-camunda` includes `engine {instanceId, businessKey, deploymentId}` in process-engine BPMN
  Opens and C7 element-template Hidden payloads (ttr-server S3.3 Found 6). `deploymentId` is the engine
  deployment of the running definition, read through Camunda's repository service. Template keyed ports
  retain the event's `at`; batch ports remain `{none: true}`. Customer C7/C8 Opens omit the engine object.
- The engine approval completion listener captures `task.id`/`task.assignee`; its answer Open adds
  `taskId`/`answeredBy`, the approved row's key, and `ttrAnchor + ':answer:' + ttrTaskId`, without
  an asynchronous boundary. This is the identity Open only; answer evaluation/close is carried to
  S1.5.7 by the explicit ⚑AU-S156-2 fallback (D-159).
- C7 HTTP scripts resolve `BpmnError` and Spin for Camunda 7 and CIB seven without requiring
  an `execution` binding in connector outputs. Real embedded-engine tests cover both distributions,
  including success and BPMN/transient errors (review-323 R323-1/2). Unclaimed approval completions
  are refused before HTTP, answer identity stays local to each row, and synchronous answer Opens
  omit job retry settings: transient failures roll back completion for the user to retry.
- C7 cancellation output mappings tolerate a missing Open handle, so first-Open 409/422 responses
  reach their error boundaries without an anchor or incident (AU-S156-3; also broken on master).

### Release — internal grammar 0.22.5: link kind and join-pairs (MW P3 S3.7b)

- `grammar/v0.22.5` is an internal cut (GitHub Packages, prerelease, with the `ttr-metadata-cli-<v>.jar` release
  asset as for 0.22.4). Grammar stays 0.22: `TTR.g4` is unchanged. Only `ttr-profile`'s operation set and its schema
  (`profile.schema.json`) grow. Decimal scale needs no change: it is the dataType's `precision`, and `length` is
  the total digits.
- `link` takes an optional `kind: <grammar kind>` where its target property names no kind (`relation.from`/`to`).
  A name shared by an entity and its `er2db_entity` then resolves to the entity. A name that exists only as other
  kinds raises the new `xm/link-kind-missing`, and a `kind` that contradicts the target's own kind is refused at
  load (`ys/profile-invalid`). Without `kind`, `link` is unchanged.
- A tenth operation, `join-pairs` (`in: relation`, `to: {kind: relation, property: join}` only). It reads a legacy
  join string of exactly `a.x = b.y [AND c.z = d.w …]` into
  `relation.join: [{from: {ref: er.entity.a.x}, to: {ref: er.entity.b.y}}, …]`, the attribute reference form the
  loader resolves. Any other shape, including a blank value, raises the new `xm/join-pair-shape` at the value.
  `lint --codes` lists both new codes.

### Release — internal grammar 0.22.4: the profile engine and `ttr-metadata-cli` jar (MW P3 S3.5–S3.7)

- `grammar/v0.22.4` is an internal cut (GitHub Packages, prerelease): grammar stays 0.22. `ttr-profile` publishes
  in the grammar bundle for the first time, at the bundle version. `./gradlew build` now fails when
  `publish.yml`'s grammar `MODULES` lacks a project that a published module needs at runtime (`grammarBundleClosure`).
- The GitHub release carries `ttr-metadata-cli-<v>.jar` and `ttr-metadata-cli-<v>.jar.sha256` (`sha256sum -c`). It
  runs alone, as `java -jar ttr-metadata-cli-<v>.jar lint --root <tree> --strict` (also `profile check`,
  `profile apply`, `snapshot`, `lint --codes`). Its exit codes and output match the installed distribution, and it
  prints nothing on stderr for a YAML tree. Known noise: on a `.ttrm` checkout with a `modeler.toml`, and for
  `export`, the bundled tomlj 1.1.1 prints four `ANTLR Tool/Runtime version 4.11.1 … does not match … 4.13.2` lines
  (two messages, each twice). They come from tomlj's prebuilt parser, are harmless, and are not fixed in P3
  (`docs/manual/metadata-cli.md`).
- `ttr-metadata-cli` (S3.5–S3.6): `lint` (`--strict`, `--format text|json|github`), `profile check`/`profile apply`,
  and `snapshot --from file:<export> --profile <p>`. `lint` reports a generated file or `<package>.sources.json`
  sidecar that differs from a fresh generation of its inputs. Every code is in `diagnostic-codes.json` (`lint --codes`).
  `profile-duplicate` is now `ys/profile-duplicate`. ttr-profile's `profiles/diagnostics.json` resource is removed.
- S3.7 behaviour: the YAML reader budget is 6 000 000 code points (`MAX_YAML_CODE_POINTS`, now public).
  - `profile apply` never writes through a symbolic link at or below `--out`. `--out` itself may be a link; any
    other link exits 2.
  - `snapshot` captures an export that its profile does not fully know: unknown records are left out, not an error.
    It refuses an `--out` that is a git work-tree root.
  - `xm/overlay-orphan` points at the overlay entry's key.
- **JVM consumers must rebuild against 0.22.4.** These public signatures from 0.22.3 are gone (checked by `javap`
  against the published 0.22.3 jars):
  - ttr-metadata: `LoadReportIssue` gains `column` (constructor/`copy`). `ExportRequest` gains `generatedFrom`.
    `TtrWriter.writeModel(Model)` becomes `writeModel(Model, GeneratedHeader?)`.
  - ttr-yaml: the `YamlLocations` constructor.
  - ttrp-emit-spi: `DeploymentMeta` (SPI v2 revision 3, below).
  - ttr-emit-camunda: the `AuthoringArtifacts`/`CamundaRenderer` constructors, `emitCamunda` and `Dialect.rest`.
  - All other modules only add signatures. Rebuild dependent JVM modules together; no reader moves its pin in P3.

### Added — Python client recipe exporter (AU-export P2 S2.1)

- `python_client` emits a typed HTTP run-API package, CLI, subprocess service and per-route pytest suite,
  with pinned Python 3.13.9 and pytest 8.3.5. Paths and recipe/action names come from SPI v2; exports contain no SQL.
- `ttrp conform --replay --cells python-client.on-event --export <export>` runs that package under uv,
  forces dry-run/fixture clocks, and compares exact verdicts, actions, details and transition effects.
  `--driver python-client` selects the on-event cell. The wire is the Server HTTP contract (⚑AU-EXP-3).
- S2.1 is the dry-evidence client: every Open sends `dryRun: true`; the CLI requires `--dry-run`, and the
  typed API rejects `dry_run=False` with "real runs arrive with S2.1b". Action execution is removed for S2.1b.
  The client reads routes/details/action previews/batch and closes its owned dry run after evidence collection.
  Replay uses one service process per fixture. Authored budgets become seconds, deadlines belong to each run,
  dropped claims reopen once, and polling honors Retry-After. Re-claims reset status; error cleanup uses the
  Open response/body dry policy until fresh status is read. Startup failures retain bounded stderr diagnostics;
  action detail normalization matches the Kotlin column shape. Fixture timeouts sum each request's exported
  budget plus one re-open; completed foreign claims' evidence reads get fresh windows. Polling allows one final
  status read without spinning; malformed response keys are API errors. Unexpected exception messages are suppressed.

### Added — the `yaml` source kind (MW P3 S3.4)

- `ttr-metadata` reads a model root of canonical YAML, or of dialect YAML plus a profile, through `YamlFileSource` (`SourceKind.YAML`; `MetadataLoader.of(kind, storage, profile)`). It produces the same `LoadedFile`s and definitions as the `.ttrm` path, so the registry, graph, search, export and cn builders see no difference. `FileBasedSource`'s `.ttrm` behaviour is unchanged.
- The walk: every `.yaml`/`.yml` under the root is content except dot-segments, the root's `agents/` (never read), `model.ignore` matches and the profile's `files` ignores; the root's `ttr.yaml` and `renames.yaml` are not content. `ttr.yaml` declares the tree, a per-file `ttr: {profile, grammar}` header wins, an undeclared tree is canonical, and `profile` overrides `ttr.yaml`.
- A dialect document keeps the dialect file as its path and the authored line, column and offsets. A dialect file that emits a second model (an `entity` and its `er2db_entity`) gives that document the path `<file>#<model>`.
- A profile error on one file drops that file with an issue (`ys/…`, `xm/…`); `LoadOptions(strict = true)` then fails the load.
- `ttr-profile`: `ProfileEngine.apply(…, perFile = true)` emits one document per input file (`EmittedDocument.file`), and `ForeignTree.read(source, file, label)` labels spans apart from the root-relative path. An emitted document's typed AST now carries the authored dialect spans.
- `ttr-yaml`: `CanonicalYaml.read(source, file, relocate)` takes each AST location from the caller by canonical JSON Pointer.

### Added — `values`, `shape`, `link` and the overlay (MW P3 S3.3)

- `ttr-profile` runs the last three operations. `values` maps a foreign string to a canonical value (scalar, qname or localized map), with an optional `default`. `shape` fills a literal template from `{input: <pointer>}` substitutions; a list element, object member or nested container whose inputs are all missing is dropped (a literal `{}`/`[]` stays), and nothing is written when every input is missing. A `default` covers a missing, null or unmapped scalar; an object or list source is always `ys/value-unmapped`.
- `link` turns a foreign reference into a qualified qname, matched `by: sourceName | iri | path` against every record of the run and the root's `<package>.sources.json` sidecars. The sidecars are read only when a lookup needs them, and never below directories named `.*`, `build` or `node_modules`; an unreadable directory is `ys/profile-invalid`. It only considers records of the kind its target names (`er2db_entity.entity` → `entity`, `target.table` → `table`). A target in another package adds `<package>.*` to the document's `imports`. Errors: `xm/link-unresolved`, `xm/link-ambiguous`.
- A profile's `overlay:` (inline, or a path relative to the profile and inside the root) applies after all operations and wins. `ApplyReport.overridden` lists each property that both the transform and the overlay supplied. A sourceName key that names several records (fan-out) applies to the one whose kind defines the property, else to the one outside the `binding` model; a remaining tie is `xm/link-ambiguous`, naming the qnames to key by. A key that names no record is `xm/overlay-orphan`; when `renames.yaml` names it, the error carries a `delta.renamed` suggestion.
- `ProfileEngine.apply` takes the model root; `ApplyResult.reportJson()` gives `documents[]`, `ignored[]` and `overridden[]`.
- A canonical-validation error on a transformed value now names the dialect key the author typed, not only its record.

### Added — Record fan-out (MW P3 S3.2b, ttr-core#392)

- `ttr-profile` makes one record per canonical kind from one foreign node: two `kinds` operations can turn one entry into an `entity` (model `er`) and its `er2db_entity` (model `binding`). The same node mapped twice to the same kind is still refused.

### Fixed — Bare attribute bindings under a standalone `er2db_entity` (ttr-metadata, MW P3 S3.2b)

- An entity with no inline `table` or `view` target now takes its table from the first `def er2db_entity` with a `table`/`view` target whose `entity:` names it (in file order; `query` mappings are skipped). Its bare attribute bindings (`binding: ID`) and bare `columns:` entries now load as the table's column (`db.dbo.T.ID`) instead of a dangling `db.dbo.ID`. This covers entities with no inline block, an inline block without a table (`columns:` only, or a `query` target), and package-qualified (single-segment package) `entity:` refs (`demo.er.entity.E`). Qualified column references are unchanged.

### Changed — `ttrp emit` and `ttrp check` read the served layout (AU-export S1.5.4, D-173)

- The project model loads through `ttr-metadata`'s `MetadataLoader` with the built-in stock roles, every existing
  root (`models/` + `[ttrp] extra-model-roots`) a peer source, and the verdict of its `LoadReport` under
  `[packages].layout` (`off` / `flexible` / `strict`, the rule `ttr-metadata load` applies). A hartland-shaped
  repository (`model/<kind>/*.ttrm` declaring one package, `layout = "off"`) exports without relocating files.
  `ttrp emit` refuses a qname that two roots define (`duplicate-qname`); `ttrp check` no longer ranks `models/` above
  the extra roots.
- `MetadataLoadCli.readManifest` is public; `ttrp-frontend` depends on `ttr-metadata-cli` for it.

### Added — The process engine target and `ttrp emit --deploy` (AU-export S1.5.2, D-145, D-170)

- `ttr-emit-camunda` ships `ProcessEngineEmitPlugin` (`process_engine`): the C7 dialect whose HTTP steps call the
  executor's `egress_url` without a bearer, `camunda:candidateStarterGroups` from `startable_by` roles' Keycloak groups,
  and element templates with an `http-connector` implementation. Refusals `TTRP-EXPORT-EGRESS`, `TTRP-EXPORT-ROLE`.
- `ttrp emit --deploy [--check] [--force] [--token-env] [--engine-url]` deploys a `process_engine` export's BPMN and DMN
  to the engine (`POST /deployment/create`, duplicate filtering off, `deployment-source = ttrp:<bundle fp>`) and checks
  the newest deployment of the name: `absent | current | stale | foreign`; `TTRP-DEPLOY-FOREIGN`, `TTRP-DEPLOY-ENGINE`.
  `manifest.json` gains `fingerprints.bundle` for engine exports. After a create the CLI re-reads the newest deployment
  and prints `deployed` only when it is the created one with this bundle's source, else `TTRP-DEPLOY-ENGINE`; a rollback
  to an earlier bundle makes a new version. A bearer that is not an RFC 6750 token is refused before any request, unprinted.

### Changed — Breaking: `native` retired, SPI v2 revision 3 (AU-export S1.5.2)

- The `org.tatrman:ttr-emit-native` artifact and its `native` executor manifest are deleted (D-145, delete-not-deprecate);
  a world executor that `extends: native` is refused `TTRP-TGT-006`.
- `DeploymentMeta.startableGroups` is added; SPI v2 plugins must rebuild and declare `spiRevision = 3`.

### Added — Structural profile execution (MW P3 S3.2, ttr-core#388)

- `ttr-profile` now executes original-tree record selectors, `kinds`, `package`, `rename`, `nest`/`unnest`, `ignore` and `codes`; inherited profiles emit located canonical documents grouped by package and model. Missing record IDs, unconsumed keys and conflicting targets are refused.

### Changed — Breaking profile schema change (`@tatrman/grammar`, grammar 0.22)

- The 0.22 profile schema gains record scope `in` and `kinds.kind`/`kinds.id` (D-MW-64). Writing operations now require `in`; previously valid writing operations without it are refused. No grammar change.

### Fixed — Structural profile and YAML safety (ttr-core#388, review-225)

- Refuse unconsumed scalar values, ignores covering records and duplicate concept identities; consume declaration
  headers and apply nested-slot writes only to existing children. Align file-selector escapes and double stars with Git.
- Preserve earliest YAML errors and malformed UTF-8 positions, avoid surrogate-boundary reader crashes, escape the
  generated JSON bridge and report its size/validation failures at authored records.

### Added — Profile loading and canonical identity (MW P3 S3.1, ttr-core#384)

- `ttr-profile` loads schema-validated, located profile definitions and declarations, checks grammar ranges,
  resolves root-confined catalog/path inheritance, and provides the bundled `canonical/1` identity profile.
- `ttr-yaml` exposes `YamlData` (profile-mode reading with `tagScope`), `readProfileYaml` (bounded, strict UTF-8
  input) and `CanonicalYamlException.keyPath` for authored diagnostic pointers.

### Fixed — Canonical YAML input safety (ttr-core#384, review-220)

- `ttr-yaml` refuses block, flow and `!!merge` merge keys before composition can flatten them, at the authored
  key: `Mapping keys must be strings; merge keys are not supported`. Under ✅R220-E this also replaces later
  `Expected mapping node or an anchor referencing mapping` errors for malformed merge operands, and later
  `Unsupported YAML tag tag:yaml.org,2002:merge` or nesting errors when the merge key is earlier.
  Merge-looking string values remain accepted.
- Trailing comments count toward the 3,000,000-code-point budget, preserving the existing limit message.
- The profile follow-ups align malformed UTF-8 positions with SnakeYAML marks, reject a second document at its
  start, and reserve all numeric-major-one canonical references (including `canonical/01`) for the bundle.
- No release is cut here; the internal grammar-family cut remains MW P3 S3.7.

### Added — AU exporter templates and DMN (S1.5.1)

- Camunda authoring exports gain deterministic element templates and typed empty DMN 1.3 tables from
  the host's world program/query projection. The export inventory and offline structure checker cover these files.
- Queries that cannot be projected are omitted with a named reason in the README and manifest. Templates use
  `--template-version` (positive integer, default 1); fingerprints remain in metadata. Raise the version on changes.
- Approval user tasks carry the action role's Keycloak group; roles without a unique group refuse. C7 processes
  and DMN decisions declare a 30-day history TTL. The README names START_INSTANCE authorization roles.
- **JVM SPI v2 clients must rebuild:** revision 2 adds `RecipeEmitRequest.world`/`.templateVersion`, `WorldChoices.omitted`,
  `ActionMeta.candidateGroup`, and deletes the pre-cut
  process, delivery and schedule fields. Revision-1 plugins are refused with a rebuild notice. SPI v1 remains
  unchanged. This is a library/API change within grammar 0.22; no grammar minor or dependency pin changes.

### Added — CG-2 engine attributes (D-144/D-145/D-158/D-161)

- Validate `def action.by` against declared roles and require it for approval-required actions; validate `due`
  as a whole non-negative duration. Validate every deployment `startable_by` role; `ttrp check` validates executor `egress_url` strings (ACT-004).
- Carry `by`/`due`, `startableBy` and `egressUrl` through typed metadata, the generated catalog, manifest v3 and
  the exporter projection. Optional additions are omitted when absent. Authoring completions offer them.
- A bundle keeps its bytes when its wired actions declare no `by`/`due`, and its deployments and their executors
  declare no `startable_by`/`egress_url`. A `due:` written before CG-2 now adds `recipe.actions.<a>.due` and the
  catalog's `actions:` line.
- Ship the data-only `process_engine` capability manifest (C7 capabilities with the grammar-cut ports and sinks).
  Rendering and deployment remain the exporters' next stage. No grammar production changes; release on 0.22.x.
- JVM metadata/SPI consumers must rebuild against the new bundle because data-class constructors gain fields.

### Removed — Designer family moved to ttr-platform (D-33 Studio Free)

- The four GUI packages (`packages/designer` = `@tatrman/designer-core`, `packages/canvas-core`, `packages/perspectives`,
  `packages/deep-links`) left this repository with their history: they are Studio code, workspace siblings in
  ttr-platform since SF-P0. The Studio (viewer, modeler, reports …) is a Collite product; its read-only tier Studio
  Free is free — see `TRADEMARKS.md`. With them went the viewer image (`release-viewer.yml`, `just viewer-image`),
  the Studio hosting manual, the operate page *Deploy the Studio Viewer*, and the `check-viewer-bundle` CI step.
- The `designer/v*` lane is gone; `designer/v0.1.3` was its last release. `lsp · parser · tokens · edit` stay open
  and are released together by the new **`lsp/v*`** lane (`just publish lsp`, `publish-ts.yml` job `lsp-family`):
  four tarballs with `SHA256SUMS` and `manifest.json` as an internal GitHub release, public npm only on `-RELEASE`.
  The four move to **0.1.4**; `edit/v*` tags still refuse. No release is cut by this change.
- The VS Code placeholder command *Open in Designer* (`modeler.openInDesigner`) is gone, and the manual, the
  quickstart and the issue template no longer present a Designer as part of the open tooling.

### Fixed — Canonical YAML coverage and migration cleanup (ttr-core#374)

- Successful YAML migrations no longer attempt to remove temporary paths already renamed into place.
  Failed batches still clean remaining temporary files and preserve the original error and completed-file report.
- Regression coverage pins calc-argument diagnostic order and raw pre-check I/O errors. Release-tag fixtures
  ignore all inherited Git configuration variables; the documented canonical schema floor is grammar 0.21.1.
- No JVM runtime change or release cut is included in this follow-up.

### Fixed — Canonical YAML diagnostic and migration follow-ups (ttr-core#372)

- Native syntax diagnostics use the earliest source position; retained calc arguments prefer an earlier
  lexer failure over a misleading unmatched closer. Nesting guards still run before recursive parsing.
- Every migration replacement-loop failure names completed paths, including `none` before the first rename.
  Cleanup failures append only their failed temporary paths while preserving the original error and cause.
- Tier-2 suffix hunk positions are regression-tested. Release-tag fixtures ignore inherited Git settings;
  consumer documentation covers public/internal tags and pre-schema versions receive a clear refusal.
- These fixes ship in the next internal grammar cut; no new release is cut by this follow-up.

### Removed — the orchestration constructs (grammar 0.22, AU-core CG, D-142)

- The automation model loses what the process engine owns: `def process`/`def step`/`after:`, a deployment's
  `process:`, `trigger:`, `connectors:` and `target: native`, a program's `deliver:`, `schedule:`, `ask_due:`,
  `port: event` and `event:`, the native sinks `deliver · task · start · emit`, `on_due:` and a role's `delivery:`.
  Each still parses for one release and is refused: `ttr/automation-removed` (validator, so a metadata load reports
  it), `TTRP-CUT-001…016` (recipe checker, so `ttrp build` fails), with the replacement in the message.
- ttr-metadata: `WorldProcess`, `ProcessStep`, `StepAfter`, `ProgramDelivery`, `DeploymentTrigger` and
  `AutomationCall` are gone, and so are `AutomationProgram.{event, deliver, schedule, askDue}`,
  `AutomationAction.onDue`, `AutomationRole.delivery`, `WorldDeployment.{process, trigger}` and `World.processes`
  (`World.removed` lists every removed construct of the world for the checkers — a recognised `def process` and each
  removed entry of a deployment, `RemovedWorldMember.key` naming it). `WorldDeployment.program` is non-null: a
  deployment without a program does not load (one that ran a `process:` says so, CUT-002), but its removed entries
  stay in `World.removed`, so `ttrp build` still refuses them. The deployment fingerprint keeps its
  `process=null`/`trigger=null` lines, so unaffected fingerprints and bundles are byte-identical.
- `target: native` names the removed pseudo-executor only where the world declares no executor named `native`; one
  that does is targeted like any other, and `RegistryGrid.executorType` resolves every target through the world.
- On the native (Server) executor, a wired action with no `native` sink is accepted as its action row — the engine
  acts on it (a send task, a user task, a call activity) — where it was `TTRP-TGT-003` before. Other executors still
  refuse an action they have no sink for.
- The recipe checker refuses a removed construct anywhere in the model the recipe is checked against (every
  program, action and role, every world's members and deployments), once per recipe check; the TTR-P editor and
  `ttrp/validate` show one made in a model file on the recipe's header, prefixed with its `<file>:<line>:<col>`. A
  literate (`.md`) recipe shows every finding made in another file (the manifest's as well) on its skeleton, with the
  same prefix.
- Exports: `ttrp emit` exports one program per deployment (no process exports). SPI v2 is unchanged —
  `ProgramMeta2.deliver/schedule` and `RecipeGraph.process` are null and `DeploymentMeta.connectors` is empty — so a
  batch n8n or Camunda export now refuses ("needs a schedule hint") until the exporters take the timer from the engine.
- REC-011 loses its `schedule:` half: a batch program over a windowed context fails only on `port: keys` or a count /
  gap window.
- Canonical YAML: the marker is `ttr: "0.22"` (the shape is unchanged). `migrate-yaml --from 0.21 --to 0.22` rewrites
  a 0.21 document's marker alone; every other version pair is still refused.

### Fixed — Canonical YAML and migration follow-ups (ttr-core#370)

- Large dry-run diffs preserve base tie-breaking within budget, then trim unchanged suffixes before
  bounded LCS/fallback. A flat table and fewer operation/hunk copies keep lopsided inputs bounded.
- An earlier TTR lexer error takes precedence over a resulting nesting refusal; guards still run before parsing.
- Mid-batch recheck/rename failures name files already replaced. Released-schema consumers resolve both
  internal and public release tags and refuse conflicting source commits.
- These fixes ship in the next internal grammar cut; no new release is cut by this follow-up.

### Fixed — Canonical YAML depth guards (grammar 0.21.4)

- Guard retained md calc-argument sub-parsing before recursion and match every TTR closing bracket to its
  opener before parsing or error recovery. Public codec calls refuse deep/malformed structures at source nodes
  on a 1 MiB stack, including quoted calc values and interleaved mismatched brackets (ttr-core#364).
- The limit is canonical collection depth 64, including document/definition containers: about 19 nested
  automation objects, or 64 minus the document/definition containers for plain lists. Native TTR accepts deeper
  input, so those files cannot be converted or migrated. With the guards removed, measured full round trips
  survive 200 levels on a 1 MiB stack and overflow at 210 (about 3× margin); current fixtures reach 17.
- Refusal is at a node inside the over-deep structure, where the first guard fires; fixing it may surface another.
- Migration preserves below-budget LCS tie-breaking, reports already replaced files on mid-batch edits,
  retains exit/timeout/output-limit causes without misleading self-termination signals and uses exact file identities.
  The published-artifact consumer compares schemas to the released tag across checkouts.
- Internal 0.21.4 supersedes 0.21.3. Rebuild JVM consumers against the matching grammar family; grammar remains 0.21.

### Added — Canonical YAML internal certification (grammar 0.21.3; superseded)

**Depth guard incomplete — use 0.21.4.** 0.21.3 remains published.

- The internal grammar family now publishes `org.tatrman:ttr-yaml`, with the parser's offline canonical
  schemas. It is a library JAR with sources/javadoc, without metadata dependencies, distributions or an SLF4J provider.
  The `ttr-yaml-migrate` launcher remains available through `installDist`.
- Introduced authored and normalized canonical depth guards; two recursive parsing gaps are fixed in 0.21.4
  above. Accepted boundary documents remain readable after formatting.
- Migration pins changed-input AST/semantics, request/parser-error refusals, bounded large diffs, UTF-8 paths,
  permissions, file identity and concurrent-save checks. Request errors use `<request>`, source errors use `<yaml>`;
  packaged diagnostics have no logger preamble and abnormal bridge termination retains its cause.
- Existing JVM binary compatibility/rebuild notices remain: rebuild dependent JVM modules together against
  the matching grammar-family artifacts. The grammar stays 0.21; this is an internal patch, with no public cut.

### Fixed — `variant` follow-ups (grammar 0.21.2, ttr-core#358)

- `subkind:` is a cn free-form key, as `variant:` is (`SUBKIND` was missing from `cnKey` since 0.20). Text using it
  needs a 0.21.2 reader; the canonical schemas regenerate.
- TextMate colours `variant` as a def kind only after `def`; a column, attribute or ref part named `variant` is a name.
- The `concept-bearer-missing` description (and ch. 14 / ch. 20) say "a quality, a phase or a variant".
- The `cn/subkind-as-kind` hint (`use 'def variant'`) is pinned by a test in each runtime.
- `conceptKeyword(def)` (`@tatrman/parser`) is the one "word as written" rule; the formatter and the LSP outline call it.

### Added — Kotlin canonical YAML codec

- Source module `ttr-yaml` reads/writes grammar 0.21 canonical documents, preserving headers, imports,
  definition/member/security order, graph data, embedded text, generic wrappers and numeric spellings.
  Its lossless syntax tree accompanies the existing typed AST; YAML node spans locate diagnostics.
- YAML 1.2 loading validates bundled schemas offline and rejects duplicate keys, unsafe YAML forms,
  unsupported versions and unknown typed keys. `!pl` scalar input normalizes to an embedded block record.
- Canonical model/profile schemas retain every grammar kind alias, including both `variant` and
  `subkind`; the codec preserves the authored spelling and their shared typed-AST stereotype.
- Codec round trips preserve ordered schema fields/restrict members, literal expression text and exponent
  spellings. Duplicate ordered-map keys, misplaced `!pl`, calc comments and unsupported YAML directives
  are refused at source locations; output escapes nonprintable YAML characters.
- C-7 and YAML share lower definition-property serialization. C-7 export bytes and resolved-reference
  behavior stay unchanged. No grammar/dependency pin changes; `ttr-yaml` joins the internal grammar family in MW-P2 certification. Existing JVM rebuild notices remain in force.

### Added — `variant`, the house spelling of `subkind` (grammar 0.21.1, CN-P8 S8.6)

- `def variant <Name> { … }` is the same construct as `def subkind`: one soft keyword (`variant` stays a name, a
  dotted-ref part and a cn free-form key everywhere else), one stereotype. Every rule below the parser reads the
  stereotype, so the `cn/subkind-*` and partition lints, the renderers, the explanations and the lexicon treat the two
  words alike; the slugs keep their names. `subkind` stays a first-class synonym (OntoUML's word), never deprecated
  and never warned (CN-D32).
- The TS, Kotlin and Python parsers record the word on a subkind def (`spelling`: `variant` | `subkind`; absent on
  the other stereotypes). The TS formatter and the Kotlin writer print it, and write `variant` for a def that
  records none (a synthesized def). The conformance dumps add `spelling` only for `variant`, so the existing corpus
  dumps byte-identically; a `variant` copy of the S8.2 rules fixture dumps the same semantics as the original.
  TextMate highlights `variant` as a def kind; the LSP outline shows the word as written.
- Text written with `variant` needs a 0.21.1 reader. **JVM consumers must rebuild:** `ConceptDef` gains a data-class
  field (`spelling`, defaulted), changing its constructor/copy signature. The grammar marker stays 0.21.

### Added — generated canonical YAML and profile schemas

- Grammar 0.21 now generates canonical document/profile schemas and exhaustive shape metadata, exported by
  `@tatrman/grammar` and bundled under `/schemas/` in `ttr-parser`. Exact kind/property names, nested/open
  bodies, retained value records, profile operations and typed target paths are checked mechanically.
- Generation fails on unhandled structural forms; CI rejects stale resources. npm consumer and parser-jar
  checks verify byte identity. Standalone JVM source builds use the dependency-free Node.js ≥20 emitter.
- The grammar marker and producer pins stay unchanged; bundle major/minor remains 0.21. Profile
  execution is delivered separately. The existing 0.21 JVM rebuild notice below remains in force.

### Docs — the conceptual model chapter on grammar 0.20 (CN-P8 S8.4)

- The manual's conceptual-model chapter is rebuilt around the six stereotypes and the four tenses (happens · exists ·
  holds · varies), with the "can it stop being one?" test between a subkind and a phase. One section per stereotype on
  the Hartland package: relators and lifetimes on kinds, `subkind` and its partitions, the four phase sources
  (definition · stacked entity · episode table · `from:` / `until:`), valued-state projections and the DC-13 call beside
  the relator lookup it equals, instant-only events and the `extent:` retirement.
- Time drops the durative occurrence: a happening with a duration is a kind with a lifetime two events bound.
  Bindings show the relator, validity, episode-table and same-row (`order: []`) forms. Assertions name `concept` and
  carry the state-claim rule, worked on Hartland's `OutOfService` (refused without an as-of, refused before the episode,
  one row on its first day). A new section, Recipes over concepts, renders `MispricedLine` through the two projections
  and records the three H-1 islands matching the recipe's own rows.
- The diagnostics tables in chapters 20 and 14 gain the twelve grammar-0.20 slugs; `cn/not-assertable`,
  `cn/missing-as-of`, `cn/basis-mismatch` and `cn/missing-time` read the widened assertion. The explanation example
  says *while* for a phase filter. The grammar README's link and the docs site's layer table and door page follow.
  No artifact changes.

### Added — grammar 0.21 canonical metadata carriers (MW-53)

- Lexical entries retain `indexSecurity`; queries retain explicit `skipSecurity`; query/procedure parameters
  retain string `defaultValue` (including empty) and ordered `binds` references. All properties are optional;
  absent query policy stays false. Existing `match`/`text` fields keep regex/example pairs in one lexical entry.
- TS, Kotlin and Python parsers, TS formatting, Kotlin rendering and metadata model/export bridges preserve
  these declarations. Parsers only retain data; execution and authorization remain the consuming host's responsibility.
- A query loaded from TTR can now carry `skipSecurity: true`. Hosts must gate exemptions through their own
  authorization policy; TTR provenance alone no longer implies that this flag is false.
- Model-to-TTR conversion and writers now emit `skipSecurity`, `defaultValue` and `binds`; text containing these
  keys requires a grammar ≥0.21 reader. Typed bindings keep `entity.attribute`; text accepts bare or qualified
  refs and model conversion emits `er.entity.<entity>.<attribute>`. C-7 resolves parameter bindings in ER.
- STRING_LITERAL decoding is identical across targets: `\\`, `\"`, `\n`, `\t`, `\r` decode in one pass;
  other backslash pairs retain both characters. Triple strings and tagged blocks remain raw.
- **JVM consumers must rebuild:** `QueryDef`, `LexiconEntryDef`, `QueryParameterDef` and `LexiconLink` gain data-class fields,
  changing constructors/copy signatures. This is an additive syntax change: the grammar marker is 0.21 and
  its bundle must use 0.21.x. Internal publication suffices; downstream producer pins are not changed here.

### Fixed — calendar read scope for recipe action values

- Direct action arguments, wiring conditions and directly wired writer-default expressions using `working_days`,
  `age` or a bound date minus a row column now declare the model calendar in `objectsRead` and the hashed README.
  No artificial candidate JOIN is needed. Missing/ambiguous calendars and malformed default expressions report
  located TTRP-FN-002 diagnostics. Candidate SQL and frozen text/1, text/2, values and labels algorithms are unchanged.
- JVM consumers of `RecipeModel` must rebuild: its constructor/copy shape gains checked action reads. This is a
  library fix with no grammar marker change; bundle release major/minor must match the grammar being published.


### Changed — BREAKING: `assertion.v1` field 1 is `concept` (translator 0.13.0)

- `org.tatrman.assertion.v1.Assertion` field 1 is renamed `event` → `concept` (number and type kept). The **binary
  encoding is unchanged** (old wire bytes parse as `concept`, pinned by a test), but the **JSON key** (`"event"` →
  `"concept"`) and the **generated accessors** (Kotlin/Java `getEvent`/`setEvent`/`hasEvent` → `…Concept`, Python
  `.event` → `.concept`) are renamed, with **no alias**: a strict `JsonFormat.parser()` now refuses `{"event": …}`
  (pinned by a test). Ships as translator **0.13.0** (a pre-1.0 minor, PUBLISHING.md § Semver); JVM and Python
  consumers rebuild. tatrman-server migrates its door fixtures in the same bump PR (Collite/ttr-server#331).
- The field accepts events, validity rows, phase episodes and (review-175 ⚑D) subkinds. State claims need an as-of.
  Transfer row output is unchanged.

### Added — things in time (CN-P8 S8.2, grammar bundle 0.20.x)

- Typed subkinds, relator lifetimes, episode tables, event-bounded phases and valued-state
  projections, with portable lints and canonical source bindings. Hartland's fixture model
  uses the new forms; overdue, shortfall and price-difference SQL oracles stay unchanged.
- DC-13 qualified calls use TTR-P 0.7 and the existing validity lookup. ER rendering,
  materialization, hygiene and English/Czech prose support the new families; unsupported
  MD temporal reads retain explicit G-MD-1 refusals.

### Fixed — things in time (review-175 of #315)

- **Same-row participants** (`order: []`): kept at model load when the participant's concept lands on the binding's own
  target entity (else listed as a dangling `order: []`), rendered as a key correlation and lowered as the row's key.
  Hartland's `OpenOrder` and every same-row event participant rendered nothing before. No archive or export
  serializes `Grounding.participants`, so nothing is re-cut.
- **Event-bounded episodes** (⚑A): an `until` at or after the start closes the episode (`[t, t)` is empty; a restart at
  the instant of a termination is closed too). Rendered as `EXISTS` start / `NOT EXISTS` termination in
  `[start, :as_of]` — no `LEAD` window, no `GROUP BY`. A same-day order no longer stays open forever.
- **DC-13 receivers:** `this.q(…)` reads the bearer inside an `exists` / aggregate body (it read the inner row and fell
  through to a SQL function `Q(…)`); a dotted call that names no projection refuses. A value-kind participant read
  through a quality picks the one its label names, else the only one — never the first of several, and never one with
  no value space for an undeclared label. The episode table's subject label is the phase's participant, not the
  lowercased bearer name.
- **Episode tables and landings:** only a phase whose grounding has episodes is an episode table (a binding-only
  `period:` counts); a stacked-entity subkind read as a predicate is a key subset test. A binding whose written target
  does not resolve keeps its layer's landing (md: `MD_GROUNDED_HOP_MISSING`) instead of inheriting its bearer's.
- **Subkind claims** (⚑D): a subkind claim lands through the grounding it lands on, and each settable discriminator up
  its chain is written on the row (another value is `cn/slot-mismatch`; any other definition is `cn/not-assertable`).
- **New slug `cn/subkind-bearer`** (error; lint rule `cn-subkind-bearer`, TS/Kotlin/Python): a subkind whose `of:` is
  not a kind, subkind, role or event. It was reported as `cn/subkind-temporal-definition`, so suppressing that rule hid it.
- **`cn/projection-source`** (⚑C) requires `per:` to cover every relator participant other than the bearer; a per-less
  projection over a multi-participant relator read several rows per bearer. Coverage is counted by participant: two
  participants the bearer (or `per:`) can be are ambiguous, with or without `per:`, and the message names their labels
  (⚑R4).
- **`cn/subkind-temporal-definition`** reads words by `TTR.g4` IDENT on all three runtimes (a non-ASCII phase name was
  flagged by Kotlin only), and agrees with `ttr-concept`'s lint: `within(…)` and `age(…)` are temporal; a bare `period`
  read and the old `parameter` word are not.
- **An empty participant path** must name a participant whose concept lands on the binding's own row
  (`cn/participant-path-broken` on all three runtimes). The label is read up the concept's `of:` / `is_a` chain, so an
  event subkind's `order: []` names its bearer's `order` (R5).
- **A quality's dotted `from:`** and a binding's `via:` head are references (head span only), so rename,
  find-references and `ttr/unresolved-reference` reach them; a phase's dotted `from:` resolves. Conformance dump 115
  gains an honest `ttr/unresolved-reference`.
- **A subkind claim** with a `members:` block reads it as a definition (a settable one is a discriminator); a subkind
  with no block is assertable only on its own stacked entity's row, else `cn/not-assertable` (review-175 R1).
- **A dotted call ending in a built-in** (`this.within(…)`, `x.age(…)`) is a projection read: it refuses as one
  instead of rendering the built-in (R2).
- **An episode table** whose bearer involves its own type (`Warehouse as parent`) names its subject by the phase's own
  participant again (R3, a regression of the F5 fix).
- **A value-kind participant** reads the quality its label names up the chain before a single one nearer (R6); the
  same-row and stacked-entity key equalities pair keys by attribute name, and a differently named key refuses (R7).

### Fixed — things in time, after grammar 0.20.1 (review-175 re-review 2)

- **A same-row participant read through a held key** (`exists Paired involving this.pair`, where `this` holds the
  foreign key) rendered again. In 0.20.1 its key equality matched the relation's qualified attribute names (`pair.b`)
  against the key's unqualified ones (`b`), so every such read refused with "the row named holds another key". Keys are
  paired by name, so a composite key whose relation lists its join pairs in another order is not crossed (R7, N3).
- **`cn/phase-bounds-participant`** counts participants (⚑N1, ⚑R4's rule): a phase's `from:` / `until:` event needs
  exactly one participant its bearer can be, read where the renderer reads the episode's subject (its own
  `involves:`, then its grounding's labels, then the nearest `of:` / `is_a` level). Two (`[Ticket, Ticket as parent]`)
  are an error that names the labels, on all three runtimes. The renderer's refusal for that case says "involves no one
  participant `cn.Ticket` can be" (it said "does not involve").

### Fixed — the editor's hygiene report on the things-in-time families (CN-P8 S8.3)

- `@tatrman/semantics` `cnHygieneReport` now grades three grammar-0.20 families the way `ttr cn hygiene` does,
  restoring the CN-D29 parity up to `## Definitions`:
  - a rigid `subkind` with a `definition:` lands through its bearer (it was `ungrounded`);
  - a phase bounded by `from:` / `until:` writes its synthesized `cn2er_phase` on the bearer's landing (it was
    `unresolved (cn2er_phase)`);
  - a valued-state projection (`from: <Relator>.<quality>`) lands through its relator (it was
    `unresolved (cn2er_quality)`), and its `from:` is no longer reported as a dangling er ref.
- Found on Hartland's re-modelled package (model gate C5/C6). The `cn-hygiene` conformance golden now carries one row
  of each family (`GoldShopper`, `Member`, `membership_fee`), so both runtimes are held to them.

### Changed — test infrastructure

- The browser LSP Worker bundle ceiling is 720 KB gz (696,864 B at grammar 0.20; 680 KB before).

### Added — conceptual-model grammar 0.20 (CN-P8 S8.1)

- Rigid `subkind` definitions, relator/lifetime properties on CN roles, phase
  episode bounds (`from` / `until`), and valued-state projection references
  (`per` / `from`) in TypeScript, Kotlin and Python, with formatter and writer
  support. Kinds already accept participants and periods through the shared body.
- S8.1 added syntax; validation and lowering are included by S8.2.
  `extent:` remains accepted during retirement. JVM consumers must rebuild
  against the extended parser model. Grammar bundle releases use 0.20.x.

### Fixed — package-qualified lexicon targets, and where the Studio's edits land (#325, #326)

- `ttr-lexicon-compile`: a term whose `for:` is spelled the way `@tatrman/edit` writes it, package first
  (`for: hartland.er.entity.returns_review`), no longer drops with `RG-LEXC-001` while the build exits 0.
  When a ref does not resolve as written, the compiler removes a package the estate declares (a model
  object's, a `.ttrm` unit's own `package`, or `modeler.toml`'s `[packages] root` and `[packages."<name>"]`
  tables) and rewrites the rest to the archive's key: `er.entity.x` and `md.measure.x` unchanged,
  `db.<schema>.table.<t>` to `db.<schema>.<t>`, `cn.concept.<Name>` to `cn.<Name>`. Every spelling of one
  target compiles to one row, and a prefix nothing declares still dangles. A `cn.concept.<Name>` ref,
  qualified or not, now compiles under `cn.<Name>`, the key the cn tier reads. Unqualified, it used to
  compile under `cn.concept.<Name>`, which no cn consumer reads; no known estate spells it so. Archives whose
  estates spell every ref the archive's way are byte-identical. A `modeler.toml` that does not parse, or whose
  `packages` is not a table, no longer stops the build: it warns `RG-LEXC-005` and reads no manifest packages.
- `@tatrman/edit`: `insert-entity` stacked `on:` an er query, with no `file`, puts the entity in that query's
  file, not in the package's first er file. A term without `file` goes beside the target's `def term`s in
  that locale, else into the same path under that locale's folder as the file holding them in another
  locale, else under the target file's stem (`returns-review.ttrm` → `returns.ttrm`; the model code when the
  stem is unusable) in the package's own lexicon folder for that locale: the folder of its first lexicon file
  there, else of its first one in another locale with the locale swapped. A path another package, model or
  locale holds gives way to the package's first lexicon file there, else to `<model code>.ttrm` in that folder.
  Inline `insert-entity.terms` take the same rule and see each other's new file and term, so the Studio's
  two-step path writes the same files as the inline vector. Before, `add-term` without `file` used the locale's
  first file that had any term for the same model. A raw root URI over encoded file keys no longer refuses a new
  file, and the new key is encoded like the others. All eight Designer family artifacts advance together to 0.1.2,
  which carries this `@tatrman/edit`; the internal release is cut after merge.

### Fixed — native obligation-transition read scope (#319)

- Recipe bundles include `er.entity.obligation` in `objectsRead` when a directly wired action has
  native sink `obligation` and declares a transition. The generated README lists that lookup too.
  Authors no longer need an artificial obligation JOIN to authorize the runtime's fulfilment read;
  candidate SQL and selection are unchanged. Actions resolve in the recipe's checked import scope,
  independently of checkout paths. Visible but unwired actions, inserts without transitions and other
  executors do not add the read; existing reads stay sorted and unique.
- Frozen text/1 and text/2 approval algorithms are unchanged. The README's artifact hash covers the
  derived read list; existing action dependency evidence, when present, already covers native sinks
  and transitions. This adds no broader metadata approval guarantee to default-free recipes.
  The additive public `AutomationScope.needsObligationLookup` helper keeps this predicate shared with
  runtimes; `RecipeActionDependencies.wiredActions` and an additive `RecipeFingerprints.capture` overload
  let the assembler resolve every wired action once for scope and evidence. Existing JVM entry points remain.
  No grammar change; the next internal grammar bundle stays on **0.18.x**.

### Changed — provenance attributes stay out of the extraction types (`ttr-concept`, DX PX T2b)

- `SchemaRenderer` leaves an er attribute tagged `"provenance"` (`tags: ["provenance"]`) out of both
  `Statement[<entity>]` and `Record.<entity>`, as it already does keys. Such an attribute is a column the record ETL
  writes from the run itself (the annotations a row came from, the consolidation run), so it is queryable on the
  entity but is neither extracted nor consolidated. Models with no such tag render byte-identically. The tag is
  declared with no grammar change. `SchemaRenderer.PROVENANCE_TAG` names it.

### Fixed — the conceptual model chapter (CN-P6 S6.4)

- [Conceptual model (cn)](docs/manual/en/20-conceptual-model.md) names the releases that shipped each part (the cn
  checks in grammar 0.17.2, `ttr-concept` first published in 0.17.6, the er lane in 0.18.10–0.18.12). Its `Channel`
  examples ground to `er.entity.sales.channel`, as the Hartland demo does. The diagnostics table says when
  `cn/not-analytically-reachable` fires now that E-R reads what md cannot, and that `cn/retired-code` waits for a
  code-system importer. The Hartland hygiene summary is 84 concepts.
- `refusals/retired-code` stays pending on ttr-server#281 (a code-system importer), not on CN-P5 S5.3, which landed.

### Fixed — declared package resolution (#251)

- TTR-P imports, qualified loads, automation objects and row schemas use loader
  declared-or-computed package identity, with segment-boundary descendants, independently
  of checkout paths. Qualified loads accept the same trailing tier as imports.
  An import of a directory that is not a declared package (for example
  `import hartland.binding.*` when the files declare `hartland`) now refuses with
  RES-006; import the declared package or its tier instead.
- `WorldResolver(snapshot, packageOf)` accepts the same loader provider for host
  validation; checker/build and native export use it. Existing snapshot-only JVM
  callers retain their constructor and path-based validation, with dotted host names
  read as directories. The TTR-P wrapper requires its provider argument explicitly.
  Storage placement and overlay rules are unchanged. This enables bound calendar source planning in the automation
  consumer; calendar runtime integration is a separate change.
- No grammar change or release tag is included. The next grammar bundle remains on
  the **0.18.x** line; consumers need the reviewed internal release before adoption.
### Changed — the document-warehouse source ref (`ttr-concept`, DX-RN T4b; breaking for one function)

- `SourceRefs.fromKallimachos` → `SourceRefs.fromDocwh`: Kleio's citation refs are now
  `docwh://{notebook}/{source}/{part}` (the warehouse took the technical name `docwh`), and map to
  `doc://docwh/…`. No alias: `kallimachos://` input returns null, since no stored candidate carries the old
  authority. The `doc://` scheme itself is unchanged.
- Ships in a 0.18.x patch as a recorded exception to [`PUBLISHING.md`](PUBLISHING.md)'s semver rule (a patch
  changes no public API): no caller of `fromKallimachos` exists outside this repo's specs. The exception
  covers this function only; any other public removal in the same cut still needs a minor.

### Added — embedded Designer host lifecycle (Designer family 0.1.1)

- Optional `DesignerPage.onReady`, `onSnapshot` and `onDiagnostics` callbacks expose the installed
  immutable snapshot, remaining local changes and complete validated worker diagnostics to embedding hosts.
  `expectedSha` explicitly marks a Save acknowledgement and fences its snapshot; error callbacks
  retain the requested SHA. Unlike 0.1.0, a new input without `expectedSha` is a refresh and refuses
  while dirty, including after a failed Save, instead of dropping collected edits. Set or clear it
  alongside its input; changing it alone does not reload. Successful Save inputs preserve later edits.
  Failed/refused loads republish the installed worker's complete diagnostics.
- Optional authoring failures keep model reads available; changing or removing a grant immediately
  removes the previous extension context. All eight Designer family artifacts advance together to 0.1.1.
  The internal release is cut after review/merge; no grammar or JVM artifact version changes.


### Added — extraction types from the model (`ttr-concept`, DX-P0 S0.3; additive)

- `org.tatrman.concept.extract`: `SchemaRenderer` renders an er entity's `Statement[<entity>]` and `Record.<entity>` JSON
  Schema (2020-12) from the resolved cn + er model — er types mapped to JSON Schema (a decimal's scale as
  `x-ttr-scale`, never `multipleOf`), keys left out, single-column relation joins as refs (a `join:` pair, or an
  fk-only relation's FK followed through the `er2db` bindings), closed vocabularies as `enum`, and the grounded
  concept's qualities tagged `tags: ["modifier"]` that land on the entity as the statement's `modifiers`;
  `TypeRegistryRenderer.renderPack(model, entities, snapshotHash)` writes a pack's `types/generated/` files plus an
  `index.json` with each file's sha256 and the model's content hash. Identities are bare (`er.entity.<name>`): a name
  two entities share is refused (`extract/ambiguous-entity`). Deterministic, canonical JSON (`SchemaJson`: keys in
  code-point order, no exponent numerals — Python's `json.dumps(sort_keys=True, indent=2)` bytes). No grammar change.
- `org.tatrman.concept.cli.ModelContentHash.of(root)`: `sha256:<hex>` over the model files (`.ttr`/`.ttrm`) under a
  root, by relative path — the same on every clone; what `index.json` pins and a pack loader recomputes.
- `ttr cn render-types --model <dir> --entities a,b --out <pack-dir>` (exit 2 on an unknown or ambiguous entity,
  naming it; an entity named twice renders once; a stale `types/generated/*.schema.json` the new index does not list is
  removed) and `just render-types`.

### Fixed — the er statement lane places; it does not re-decide (review-154 of #304)

The er lane read statements md refuses on principle, and gave wrong numbers with no error. It now answers what md would
if it had a carrier, and nothing more:
- **Refused, for md's reason (one finding, E-R's reason folded in):** a non-additive measure with no declared
  aggregation, or a semi-additive one (it was summed); a filter on a measure the read does not aggregate (it became a
  row-level `WHERE`); a negated phase whose inlining joins (its NULL rows and unjoined rows vanished from both sides).
- **The rows stay the event's:** a phase joining a relation from its many side is refused (each event was counted once
  per detail row); a join-free negated phase reads `NOT COALESCE((…), FALSE)`, so X plus not-X is the total.
- **Time:** every `latest(…, by:)` is capped at the statement's evaluation day (it read today's snapshot); a phase's
  `period.at` on an integer calendar key reads the calendar's date, through the statement's one calendar join (it
  compared the key with a `DATE`); an event whose period is declared on the concept alone is read.
- **Slots:** a narrower sub-concept than the participant (a kind `is_a: Customer` with `members:`) is refused (it was
  widened to every customer); a member a numeric key cannot take is `cn/slot-mismatch` (it was quoted into the SQL);
  an instant in a quality filter is its interval, compared by its bounds (`TIMESTAMP '2026-01'` was printed).
- **Findings:** every er-lane refusal names its frame slot (`groupBy[0]`, `filters[1].member.member`, `time`) with
  `cn/not-analytically-reachable`, plus `cn/definition-unreachable(er)` when a phase does not render — it named the
  event (`cn.Sale`). `statementValidate` validates once and shows the er lane's own refusal.
- Internals: one `ErRenderer` per lowerer, one print per statement; the period-code, window and day rules written once
  for both lanes. `ErLaneParitySpec` classifies every md refusal (27), a new test world `er-parity` carries the frames.
  JVM consumers of the internal `ErStatement` are none outside this module; the public surface is unchanged.

### Added — the er statement lane (CN-P6 ⚑S62-1, binary-incompatible for JVM consumers)

- `statementLower` reads a statement on E-R when md carries no single read of it (no carrier, several, a slot md cannot
  reach): SQL over the grain event's landing, in the formatting contract's layout, every placeholder bound — measures
  by their md measure's aggregation, phases inlined on the event's row, member / quality / group-by on its columns or a
  participant's key, the time on the period's day (through a date-key relation to a `semantics { role: event_date }`
  column when the instant is a key), `HAVING` / `ORDER BY` / `LIMIT`. md stays first.
- `LowerResult` gains `erSql`; such a result carries the advisory `cn/lowered-on-er` and no plan. `statementValidate`
  predicts the lane. JVM consumers must rebuild (`LowerResult`'s constructor / `copy` signature changed).
- Goldens: `channel/by-channel-sales` and `channel/where-websale-sales` (A-H-7, pending since md/hop HP-P2) and
  `er-lane/*` on the Hartland world and a new `calendar-key` world, each one's SQL translated by the production
  translator.

### Docs — the conceptual model chapter complete (CN-P6 S6.3)

- The manual's conceptual-model chapter adds time (instant · interval · duration · occurrence · state · episode ·
  as-of, and conditions by basis), the md → er hop on the Hartland demo (no `md2er` authored), concepts at run time
  (the v6 lexicon's concept rows, the server's frame doors and their model pin) and the promotion loop (candidates →
  steward → pull request). The `cnc` chapter is rewritten around the derived warehouse roles, with what is landed and
  what is planned marked. The docs site gains the `cn` layer and the resolver's conceptual-model tools, and no longer
  says that `cnc` roles carry access policy. No artifact changes.

### Added — Native writer-default approval dependencies

- Re-review/Ruling 3: approval actions/entities and qualifiers now use the loader-owned declared package,
  or model-root-relative directory when undeclared. Absolute checkout paths never affect approval scope;
  unrelated legacy compiler import checks retain their path rules. Former path-only action matches now
  refuse at build. ModelIndex requires an explicit package provider; consumers rebuild and supply a complete
  loader map, including injected stdlib files (LayoutResolver.packagesFromFiles over reconciled files).
- Qualified stdlib refs bypass project shadowing; bare refs still prefer the project. Export distinguishes
  evidence-free model lookup failures and names missing recorded imports. Public fingerprint failures name
  their target/ref; noncanonical import lists refuse. REC-007 now gives rename/narrow-import guidance,
  including action-valued arguments; the manual and authoring example carry both new diagnostic rows.
- Review-145: checker/producer/export share scoped action and attribute resolution. Package-qualified and
  canonical writer refs cover the real logical entity (last two segments), including type/provenance checks.
  Default-covered unresolved/ambiguous targets report located REC-006; ambiguous wired actions report REC-007
  for every recipe, replacing first-wins selection. Default-free unresolved target behavior is preserved.
- Evidence requires explicit version and recorded imports; text/2 binds that scope for offline export checks.
  The reason-bearing verifier distinguishes stale metadata, unresolved/ambiguous refs and malformed evidence,
  and propagates programmer errors. Export recommends rebuilding only for stale metadata. This corrects the
  unpublished v1 candidate before publication; #294 ER package collapse remains a separate issue.
- Verifier/fingerprint callbacks now receive full authored attribute refs and return `TargetResolution`.
  Consumers must rebuild and adapt those callbacks alongside the required version/import manifest fields.
- Recipe bundles that directly wire `writer_defaults` now bind all directly wired action definitions and
  their logical ER target declarations into versioned `text/2` approvals. The manifest records verifiable
  `approvalDependencies` evidence. Default-free recipes keep the frozen `text/1` bytes; values and labels
  retain their existing approval rules. Metadata-only default/mapping/constraint edits require reapproval.
- Native export checks the evidence against its loaded metadata and retains the resulting text fingerprint;
  missing, stale, unknown-version or unbound evidence refuses before writing an export.
- Producer prerequisite only: Server#280 retains its governed-default refusal until publication and
  coordinated pinned-metadata verification. This covers native previews, not physical writes, connector
  configuration or deferred action dispatch. Grammar stays 0.18; publish the next available internal 0.18.x
  patch after review. JVM consumers of `RecipeManifest` must rebuild (constructor/copy signature changed).

### Added — XM P1 external metadata projections

- Complete parsed definition sets and deterministic `graph.json`/`defs.json`, SKOS/OWL Turtle, XMI 2.1 with
  `ttr-mdg/1`, generated EA MDG technology, scoping, snapshot deltas and explicit lossiness results.
- `ttr-metadata export` writes projection files, `.snapshot`, and optional TTR tar archives. Snapshot versions
  are now deterministic for the same ordered source versions; the registry retains definitions, captured
  export sidecars and the latest eight id sets for HTTP exports.
- JVM consumers must rebuild: `LoadResult`, `SourceSnapshot`, `RegistrySnapshot` and `MetadataRegistry.swap`
  gain fields/parameters. Grammar remains 0.18, so the internal bundle continues on 0.18.x. EA import and its
  findings-driven fixes still need Bora's acceptance fixture and live check.


### Fixed — AU writer attribute constraints (binary-incompatible for JVM consumers)

- Retain authored ER attribute type length/precision through metadata loading, export and TTR rendering.
  Decimal total digits/scale and text length survive reload; bare types retain undeclared bounds. The
  nullable metadata fields preserve source defaults; JVM consumers must rebuild with the new library.
- Shipped in **0.18.7** under Bora's 2026-10-24 ruling: bundle major/minor follows the grammar marker,
  which remains 0.18. JVM consumers must rebuild and pin the containing 0.18.x bundle.

### Added — embedded Studio DesignerPage (P3 S3.1)

- Rename the UI workspace package to `@tatrman/designer-core` and export `DesignerPage`, scoped CSS,
  authoring/host types and the existing extension surface. Props supply snapshots, routing, language,
  theme and callbacks; each page has its own worker, navigation and license-aware authoring loader.
- Reuse the hosted collection and saved-SHA rebase guards; preserve late edits and report conflicts
  without replacing the old model. Build the self-contained LSP `browser.worker.js` asset beside the
  library entry; hosts do not compile worker sources. Keep the standalone viewer and iframe entries.
- Scope Tailwind/reset and React Flow CSS to `.ttr-designer`, fit the host's height, and support dark
  surfaces. Release-family packaging follows in S3.2; this change does not publish or deploy artifacts.

### Added — Designer release family (P3 S3.2)

- Prepare eight 0.1.0 npm artifacts with closed runtime/type dependencies, explicit exports, Apache
  licenses and cumulative third-party notices. Reuse edit 0.1.0 unchanged; keep React 19 as host peers.
- Bundle LSP's private compiler closure and preserve stock vocabulary resources. Ship only distribution
  JavaScript/declarations/assets. Fix worker plugin ordering so the package uses its emitted sidecar.
- Add internal `designer/v*` GitHub releases and `just publish designer set 0.1.0`; public npm remains
  an explicit RELEASE action. Verify real tarballs in external Vite dev/production browser consumers.

### Fixed — Studio review-135

- Preserve validated definition text without formatter loss; keep identity, neighboring definitions and referenced members.
- Force removes only pure JS roster lines; manual matches refuse, including transitive dependents.
- Preserve post-collect whole-file edits across save acknowledgements, detect conflicts and guard dirty refresh/navigation with explicit discard.

- Keep CRLF files and edit ranges consistent; reuse existing encoded file URIs and the host's root URI.
- Use manifest schema defaults in synthesized bindings. Isolate broken documents from unrelated safe edits;
  writes to broken files and full-reference operations still refuse, and duplicate targets stay ambiguous.
- Ignore inert entity bare-id bindings like the loader; reject inherited relation-cardinality keys.
- Share watched-file project lint and cache parsed documents; rename member bindings in layout-derived packages.
- Offer open source editing only with a host save path, honor extension saveNode first, and prevent stale catalog caching.


- **Studio source authoring and hosted save seam (S1.3)** — the open drawer saves via `modeler/edit`,
  shows worker diagnostics and refreshes the canvas. Local/BFF data sources keep a separate fetched base and
  atomic editable cache; `changedFiles`, debounced `dirty`, synchronous `collect`, and saved-SHA re-init expose
  whole file changes without writing to the BFF. Extensions use the same structured hook; commercial forms
  remain extension-owned under amended FO-21. Entity rename follows six ER entity/member binding refs (#213).
  `@tatrman/edit@0.1.0` gains a self-contained public tarball, consumer/dry-run CI and an `edit/v*` release lane;
  actual publication waits for merge and npm auth. Kotlin twin tracked in #271. No release is cut here.

- **Studio authoring LSP (S1.2)** — `modeler/edit` applies all six synthesizer operations to the Node/Worker
  document cache, returning post-edit diagnostics with `uri` and `source: 'worker'`. Dry runs leave cache,
  cursors and notifications unchanged; refusals remain atomic. `modeler/applyWorkspaceEdit` shares the
  staging path; `applyGraphEdit` becomes a deprecated set-source alias. Both hosts carry JS rosters for
  orphan checks without parsing them as TTR. Hosts still apply returned edits to their own files and
  acknowledge through normal document notifications. No release is cut here.

- **Studio synthesizer (S1.1)** — six pure `@tatrman/edit` operations create bound entities, attributes,
  relations and bilingual terms, replace definition source, and remove definitions with orphan checks/force
  cleanup. Fourteen byte-for-byte vectors pin the output, including Hartland's returns-review projection.
  The formatter now retains inline entity/attribute/relation bindings and localized descriptions.
  The hosted save seam follows in S1.3; no release is cut here.
### 0.18.6 — AU review-136 fixes (pending release)

**Upgrade:** after moving the hartland or ai-models pin to 0.18.6, run `ttrp build` on every literate recipe
(with its intended `--lang` and `--out`) and commit all derived artifacts before enabling `ttrp-check.yml`.
`--check` now compares the full `.ttrd`, including `documentSha`, and both committed READMEs byte-for-byte;
tier imports now retain entity labels in those READMEs. Existing generated files can therefore fail CI on the
pin bump until rebuilt and committed, even when the recipe logic is unchanged.

- The reusable `ttrp-check.yml` adds `exclude` (default `**/README.md`) and `lang` inputs, so generated READMEs
  are skipped and checks use the committed explanation language (R2).
- TTR-B rendering writes no mode sentence for an omitted decision mode, preserving overlapping routing (R3).
- Decision, mode and default-route sentences inside an If block are refused with **TTRP-B-114** (R4).
- Polars `sum` returns SQL NULL over empty input or an all-NULL group instead of zero (R5).
- A `:name` parameter in a non-recipe Polars island is refused with **TTRP-EMT-006** at build time;
  recipe parameters continue to work (R6).
- Recipe conform refuses storage-scoped fixtures with Polars explicitly (exit 2: `polars does not run
  cross-storage recipes yet`) before reading fixtures or opening engines. Polars supports the unscoped fixture
  oracle; cross-storage fixtures support PostgreSQL and DuckDB. Staged-input support is tracked in
  [#283](https://github.com/Collite/ttr-core/issues/283) (R7).
- Unsupported `--lang` values produce a usage error with exit 2. Markdown builds honour `--connected`, compile
  notices and structured `--json` failures like canonical builds (R8).
- Literate `--check` compares `documentSha` and both derived/bundle READMEs without writing artifacts; any
  Markdown edit or stale/missing README requires a rebuild (R9).
- Fence errors keep their parser/fragment diagnostic, suggestion and Markdown position. A valid canonical
  decision/actions/container block before its skeleton retains the single ownership **TTRP-DOC-001** (R10, N1).
- Annotation readers ignore unknown fields and skip unknown types with a **TTRP-DOC-005** warning. Human
  Verdict handling is unchanged and the producer JSON schema remains strict (R11).
- README labels use the checker's package/tier import scope and the build's shared model snapshot (R14).
- Markdown rename refuses and definition/checker hover remain disabled until source navigation is mapped;
  source-position-based parameter hover remains available. Recipe manifest diagnostics stay visible (R1, R12).
- The extension's `ttrp.literateRecipes.glob` setting defaults to `**/recipes/**/*.md`; arbitrary Markdown no
  longer activates it. Editor recipe analyses reuse loaded project metadata and the parsed program (R15).
- Polars `/` continues casting both operands to Float64 in every Polars program. This behaviour shipped in
  0.18.5 and is retained by ruling R136-C; only the unreachable operator-table entry is removed here (R13).

### 0.18.5 — AU-core P3 + Polars twins

- **AU-core P3:** literate Markdown recipes derive canonical programs and `.ttrd` provenance with read-only
  `build --check`, multi-skeleton output paths and located DOC diagnostics. New published `ttrp-doc` provides
  bilingual explanation READMEs, metadata labels and immutable AU annotation types/schema; human link Verdicts
  affect sentence associations only. TTR-B gains recipe time sentences, parameter-label mentions and decision
  route lists; the LSP gains Markdown mapping, recipe lenses, parameter hover/action completion, and an additive
  recipe summary consumed by the Designer's four-lane list. The reusable `ttrp-check.yml` checks consumer sources.
- **AU Polars twins:** all four recipes and review-119 probes execute on native Polars, compared with PostgreSQL
  and DuckDB. Recipe conform accepts `--engines pg,duckdb,polars` with unscoped fixtures only; storage-scoped
  fixtures support `pg,duckdb`. Bindings, reason fills, calendar range joins,
  aggregate expressions and typed Arrow staging are supported; decimal division uses the declared engine delta.

### Fixed — SO report review-133

- Preserve automatic sizing for marker rows with stored heights unless customHeight is true.
- Give generated decimals a mandatory fractional digit (20.0) and DATE outputs a date-only format.
  Expanded regressions use Excel-emulating CellFormat; workbook fixtures are regenerated for RC.3.

### Fixed — SO report P2 exit review

- Fill inline strings in saved XLSX cells, preserve automatic heights and untouched rich text; generated
  marker columns now use compiled output types so Excel sums/sorts numeric data correctly.
- Read YAML 1.2 scalars, validate default kinds and DB parameter declarations; share parameter type
  classification across generation/compilation, including number/timestamptz/smalldatetime and text time.
- Execute a shared program once per render, scope saved-query compilation by lane, skip blank CSV lines,
  and refuse tableless HTML. Distinguish missing files, IO failures and oversized values.
- Validate output folder ids, support repeated `--title-lang LANG=title`, escape YAML control characters,
  and preserve output permissions. Replace the erroneous workbook goldens with semantic checks and
  Excel-verified fixtures. RC.1 is superseded by the planned RC.2.

### Added — SO report authoring (S2.3)

- Shared `TemplateGenerator.generate/fromQuery` with deterministic C-8 YAML/XLSX, declared DB parameter
  mapping/warnings and LQ-5 ER refusal; `QueryModelLookup` is the snapshot/Veles authoring seam.
- `ttr-report new` creates the pair, supports explicit roles/output and guarded force replacement.
  The demo fixture now uses the generated template. CLI distributions include ZIP and tar;
  grammar RC tags pass version validation and stay in the GitHub Packages staging lane.

- **Studio reports / SO-core-P2 S2.2** — shared render service, typed parameters, CSV rows runner
  and standalone `ttr-report render` CLI with XLSX/HTML output. Snapshot validation compiles actual
  output columns through the existing translator; sheet anchors remain scoped. The installed CLI
  matches committed XLSX/HTML goldens. Door execution awaits published RunSavedQuery stubs (ttr-server#286).

- **Studio reports / SO-core-P2 S2.1** — open `report.yaml` v1 JSON Schema and manual;
  `org.tatrman:ttr-report` reads and validates declarations against program output columns, fills
  scalar/table XLSX anchors with preserved styles and deterministic package bytes, and produces an
  escaped HTML preview capped at 500 rows. The report fill is implemented from the C-8 behaviour
  contract; no kantheon renderer implementation is copied. Template generation follows in S2.3.

- **`cn-candidate.v1`** (cn, CN-P5 S5.2 — cn contracts §6, A-CN-81…84): `ttr-concept` publishes
  `schemas/cn-candidate.v1.schema.json` — a proposal for the conceptual model (a concept, a term or an open-tier
  relation), its provenance (`producer`, `source_ref`, `confidence`, AM-20 `evidence`) and its fate (`status`,
  `resolution`). New package `org.tatrman.concept.candidate`: `CnCandidates` reads a candidate with every violation
  reported and writes its canonical JSON (the schema's own rules, by hand — no JSON-schema runtime; a test-scope spec
  holds the two together); `SourceRefs` is the `doc://` · `recipe://` · `question://` scheme (Kleio's
  `kallimachos://` citation maps by one prefix swap); `ProducerRegistry` admits `kleio`, `au:synthesizer`,
  `manual:<steward>` and a registered deployment's `evidence` / `span-catalogue` (terms only) producers, and never an
  importer; `Promotion` writes a promoted candidate as model text — a unified diff `git apply` takes (a new def with
  its `sources:` line, a lexicon `def term`, a `relations:` entry) — and its pull request, which carries a phase's er
  rendering. The store that uses them is the server's (`services/metadata`, CN-P5 S5.3). Additive.
- **MD hop / HP-P2** — derive MD → ER landings through shared physical bindings, FK/join relations,
  domain/map sources and stacked ER-query column origins (R1–R7). Explicit mappings retain priority;
  qualities first restrict candidates to their bearer's entity. The TS/Kotlin CN tier reads the composite hop.
  `ttr md hop` and the editor report every MD landing, diagnostics and derived fact/dimension/bridge roles;
  entity hover shows the role reasons. Named lint rules respect configured severity and default to grounded MD
  elements; `--all` expands report finding scope. Deprecated CNC role claims are checked for mismatch.
  The optional ttr-concept lineage service uses the translator's configured Calcite pipeline; metadata retains a conservative syntactic default.
  Parameter-free ER query bodies now expand through the CN renderer's model handle. The CN Sales-union fixture
  activates return-share, with both SQL dialect oracles; remaining channel primitives are tracked under CN-P6.
  N:N map cardinality is retained and excluded from grain coarsening. No grammar production changes.

- **Connected loads carry the cn and automation tiers** (cn, CN-P4 S4.2 — cn contracts §5): `MetadataServerSource`
  (`ttrp-frontend`) joined its archives' snapshots without `cn` or `automation`, so a connected compile served no
  concept and no automation object although the archive carried their documents. Both merge now, the cn tier through
  the new `CnSchema.plus` (the later archive wins a qname, as every other map there). **`CnSchema.vocabularyVersions`
  is typed** (breaking for a caller that read the always-empty map): `List<VocabularyVersion>` — `vocabulary`,
  `version`, `bundle?`, `registeredAt` — the history of registrations, merged across sources in precedence order with a
  version registered twice kept once. No source fills it, because no model text states a version; the service that
  holds the registrations sets it (CN-P5 S5.3). The `cn/retired-code` hygiene note points there now.
- **`ttr-lexicon` archive v6** (cn, CN-P4 S4.1 — cn contracts §5, A-CN-2…8): `ttr-lexicon-compiled/v6` carries the
  conceptual layer. A `targets` entry per concept (`objectKind = "concept"`, `stereotype`, `ownerRef` = the landing's
  entity, `erTarget` = the landing — the attribute for a value kind or a quality, `via` `direct` | `md-hop`, `ofRef` the
  `of:` concept); **`liftsTo: [{qname, via}]`** on every er **and md** element a concept is grounded on or lands on (md
  elements get an entry for the first time — `liftsTo` only, no kind; a phase is never lifted to); `defaultSense` /
  `sensePriority` on the rows whose `def term` or inline concept `lexicon { }` wrote them (and only there — an entry
  without them keeps its v5 bytes, so an estate with no cn content keeps its lexicon hash). `ttr-lexicon-compile`
  resolves `cn.<Name>` targets, compiles a concept's inline terms, drops a phase's `default: true` where its bearer
  shares the form (`cn/phase-as-default`), and silences `RG-LEXC-004` where a concept grounds to the element it collides
  with (R-cn-1). `ttr-lexicon build` prints the archive's schema and its concept count.
  **Rollout — readers before the producer:** a v5 reader decodes a v6 archive and projects every `cn.*` row as an entity
  type (`entity_type_ref = cn.X` downstream), so lex-matcher and the resolver move to v6 first, and an estate's archives
  are rebuilt after — all of an estate's archives together (a reader skips an additive archive whose schema differs from
  the primary's). The lexicon hash covers the entries only, so caches key on the archive id.

- **Reference indexing (#258)** — preserve MD slot kinds in reverse references, find-references and rename;
  prefer the current model, then top-level definitions for same-package names, and report remaining ambiguity
  at the reference. TypeScript, Kotlin and Python share the rule and MD slot-aware lookup, guarded by collision
  conformance fixtures. Resolution no longer depends on document indexing order.

- **Grammar 0.18 / HP-P1** — explicit `md2er_dimension` and structural `md2er_cubelet.measures`
  across TS, Kotlin and Python. Validate dimension keys, one-relation paths, duplicate bindings and
  measure targets. The Kotlin writer and TS formatter render both bindings; the formatter preserves comments.
  Review hardening checks MD owners and cubelet measure membership, resolves MD shorthand by kind, and restricts
  relation paths to visible relations. Explicit dimension attributes take precedence after bearer filtering.
  Formatter/writer output preserves localized descriptions and quotes map values safely; Kotlin also fixes
  pre-existing duplicate tag commas in world, engine/executor and storage rendering.
  CN-P3 reverse hops include dimension and measure mappings. Named relations traversed by binding paths count
  as used imports; inline measures never borrow a top-level measure's identity.
- **Hosted snapshot navigation** — preserve the parent's requested route through an asynchronous SHA reload,
  even if the old shell rewrites the address bar while loading. Failed refreshes retain the current snapshot
  and navigate within it; the regression test waits for the committed tab and copy link.

- **Studio metadata CLI** — keep manifest and missing-model diagnostics relative to the checkout when invoked
  from a subdirectory, and omit checkout paths from the missing-directory message (#265). Restore the CLI
  artifact in the grammar publication bundle after the #261 merge dropped it; remove a duplicated metadata-git task.

- **Studio strict metadata gate** — new `ttr-metadata load <root> --strict --json` CLI,
  version checking and category-coded diagnostics. Manifest `[packages].layout` grades package mismatches like
  TypeScript (off suppresses, flexible warns, strict errors); invalid TOML uses defaults plus a manifest error. `MetadataLoader.load(LoadOptions)`
  collects an opt-in report (null when unchecked), including duplicate definitions within a file source via the
  shared semantic Validator rule. Duplicate messages use relative paths, usage errors exit 64, and missing
  `model/` is diagnosed explicitly. Existing `load()` behavior
  and registry refresh semantics remain unchanged. `just build-metadata-cli` installs `bin/ttr-metadata`;
  the CLI jar and distribution join the grammar release bundle. See [metadata-cli](docs/manual/metadata-cli.md).
- **Hosted viewer image** — fix nginx's `/m/_designer/` directory entry to internally select its HTML route,
  avoiding a 500 from nginx's index handling. The explicit HTML entry and standalone catalog routes are retained.

- **`org.tatrman:ttr-concept`** (cn, CN-P3) — **first release**: every `ConceptService` function (cn contracts §3)
  over a `ResolvedCnModel`, deterministic and pure: no LLM, no server call, no I/O, no clock but the injected one.
  - **Statements** — `statementValidate` (references, ambiguity, missing time, reachability per consumer) and
    `statementLower`: each slot through its `cn2md` grounding, phases inlined transitively, `:name` / `:as_of` bound
    → `plan.v1` through the md dot-path, with its provenance (binding paths, inlined definitions, parameters bound,
    as-of, grammar / catalog versions, snapshot hash).
  - **Assertions** — `assertionValidate` predicts every `assertionLower` refusal; `assertionLower` gives the
    `Statement[<Entity>]` row payload: the event's row (FK values only), `assertedAsOf`, `meta` (provenance, end
    state, verbatims) and `obligations` for two-hop participants. Data only: the module has no JDBC and no DML.
  - **Explanations** — `statementExplain` / `assertionExplain` in `en` and `cs` (another locale: English with
    `cn/explain-locale-fallback`); a phase filter's definition in words.
  - **Definitions** — `definitionRender` on the md layer (a PL predicate) and the er layer (SQL over entities, in the
    formatting contract's layout; `PREDICATE` or `CONTEXT` mode, `{name}` or `:name` placeholders); `materialize` and
    **`ttr cn materialize`** write a phase as a `def query` + stacked entity.
  - **`ErModelHandle`** (public) — a ttr-metadata `Model` as the translator's `ModelHandle` (er + db tiers, `er2db`
    mappings): what a caller translates an er rendering over. `ttr-translator` is therefore an `api` dependency.
  - New frame diagnostics: `cn/unsupported-ask`, `cn/unknown-participant-label`, `cn/slot-mismatch`,
    `cn/malformed-frame`, `cn/missing-as-of`, `cn/snapshot-mismatch`, `cn/explain-locale-fallback`.
- **`ttr-metadata`** (CN-P3) — `Grounding.unit` (a `cn2er_quality`'s `unit:`); `GroundingPeriod.startHi` / `atHi` (a
  binding period's stored upper bounds `start_hi:` / `at_hi:`); `Concept.reverseHop` and `MdErHop.mdElementsOn` (the
  md elements whose hop lands on an er element). All additive.
- **`ttr-semantics`** (and the TS / Python semantics) — a binding period's `start_hi:` / `at_hi:` resolve as er refs.
- **`org.tatrman:ttr-concept`** (cn, CN-P3 S3.1) — **joins the `grammar/v*` bundle** (A-CN-1): first published with the
  next grammar cut, at the grammar version, beside the TTR-P toolchain whose closure it shares (`api` `ttr-metadata`,
  `ttrp-frontend`, `ttr-plan-proto`; `ttr-plan-proto` / `ttr-translator` at the pinned translator release).
- **`ttr-plan-proto`** — the cn frames **`org.tatrman.concept.v1`**, **`statement.v1`**, **`assertion.v1`** are
  **frozen** (CN-P3 S3.1): J-v2 additive-only from here. Clarified, not changed: an instantaneous event's instant rides
  `Period.start` (no `end`); `Value.is_null` is SQL NULL. Their canonical JSON mapping is protobuf JsonFormat (samples
  in `ttr-concept`'s tests round-trip byte-equal). The **Python wheel** (`ttr-plan-proto`, `python-plan/v*`) now packs
  them too (`org.tatrman.concept|statement|assertion.v1`), checked against the same JSON samples.
- **AU bundle handoff** — generated verdict catalogs omit retired CNC roles so the automation loader can
  reconcile them; recipe bundles carry sorted, hashed golden YAML fixtures in `recipe.tests` (omitted when empty); PostgreSQL recipe
  expressions support typed `ceil` without a capability diagnostic. Integer `ceil`/`round` emit their argument
  (including `round(i, n)` for a non-negative integer literal scale), keeping ordinary PostgreSQL calcs on the
  translator path beside CASE/IS NULL expressions. Two-argument `round` over an integer with a negative or
  non-literal scale is declared decimal. `round(<duration>)` is now refused with TTRP-TYP-001; PostgreSQL has no
  `round(interval)`.

- **`grammar/v0.17.3` / AU S2.5** — recipe statements now split at storage boundaries into door parts and
  DuckDB combines. Every recipe's `text` fingerprint changes, including `release_order` and `decide_return`,
  because the hashed statement section is sorted by SQL file path and includes paths instead of `island.port`.
  The `ttrp-recipe-text/1` marker stays unchanged (D-137); re-baseline approvals when deploying this toolchain pin.
  Shared parts accept a candidate key only when every reader is keyed. Manifests retain required output files
  and hashes, explicitly mark DuckDB combines, and list the connections used by their parts.

- **`ttr-translator`** — **`refuseUnconditionedBareJoins`** (new option on `Translator.parseToRelNode`, `translate`
  and `explain`, default `false`; ttr-server#232). Set, a SQL statement whose **bare** join (`JOIN` with no `ON`) stays a
  Cartesian product is refused as `join_unconditioned` (`JoinerMessages.UNCONDITIONED`). The message names the join's
  sides and why, from what each joiner found on that join, and the way out: `… no relation or foreign key joins
  entity.calendar and entity.product; write the ON`. It does not offer `CROSS JOIN`: the text reaches an LLM's repair
  round, which would turn the forgotten `ON` into the warned Cartesian product.
  - A bare join stays a Cartesian product when the model's relations cannot condition it (none, more than one, an entity
    repeated across it, or one relation with no join pairs, Hartland's FK-only shape) **and** the physical stage cannot
    condition it from a table foreign key either. So a join a table FK completes is not refused, and neither is a
    derived table whose table an FK reaches. A bare join between two derived tables (CTEs, aggregates, a `UNION`),
    which the joiners cannot see into, is refused.
  - **Decided per join.** The SQL carrier marks each bare join it leaves unconditioned (`JoinNode.condition_required`,
    below); the stage that conditions a marked join clears the mark; a join still marked and unconditioned after the
    physical stage refuses the parse. No other join's verdict can refuse it or excuse it: an author's `CROSS JOIN` with
    the same sides elsewhere in the statement no longer matters.
  - **Where the physical stage runs.** On a `DB` target that is the same call. On an `ER` target (the first call of the
    two-half pipeline) the plan comes back marked, with its warnings, and the REL_NODE re-entry refuses it, with no
    option needed on that call: the mark is the request. A plan parsed without the option carries no mark, so its
    re-entry refuses nothing.
  - The comma list and `CROSS JOIN` are the author's own Cartesian products: never marked, and they keep their
    `JOIN_NO_RELATION` warning.
  - **A bare `JOIN` its WHERE conditions is accepted** (`FROM a JOIN b WHERE a.x = b.y`): the author wrote the
    condition, in the wrong clause. A top-level `AND` condition that compares the two sides of a marked INNER join
    (`=`, `<`, `<=`, `>`, `>=`, `IS NOT DISTINCT FROM`; a `BETWEEN` is two of them) takes that join's mark off, and
    nothing else: the plan and its warnings are the ones the option off gives. A disjunction or a `<>` reading both
    sides filters the Cartesian product rather than joining it, so that join is still refused, and so is a bare
    `LEFT`/`RIGHT`/`FULL JOIN` conditioned in WHERE: such a condition drops the rows the outer join keeps, so the
    author meant `ON`. A condition inside a sub-query does not count.
    - **Fixed since 0.12.5**, which moved such a condition into the join's `ON` instead. The physical stage then found
      the join conditioned, so an FK-only relation lost its foreign key, and a filter that merely read both sides
      (`WHERE date_dim.year = 2000 OR sales.quantity > 100`) became the whole join condition; and a cross-side `OR`
      let a bare join with no relation through, neither refused nor warned. 0.12.5 does this only with the option set.
  - Unset, nothing changes: no mark, and the join is a Cartesian product with its warning, byte for byte as before.
  - The two plan stamps that ride Calcite as hints (`condition_required` on a Join, `expanded_from` on a Project) are now
    registered with every cluster the translator builds (`TtrHintStrategies`), each un-inheritable. Calcite propagates
    hints when it decorrelates a sub-query and asserts every name is known, so a stamped plan with a correlated
    sub-query failed to parse (`hint … must be present`; an NPE without `-ea`).
- **`ttr-plan-proto`** — **`JoinNode.condition_required = 5`** (bool; reserved range now 6 to 9; ttr-server#232). Set only
  by the translator, and only on a SQL parse asked to refuse unconditioned bare joins: a `JOIN` without `ON` that the
  model's relations could not condition. It stays on the join while the join has no condition. Proto3: a reader that
  does not know it ignores it, and an unmarked join serializes exactly as before.

- **Grammar 0.16 → 0.17 — the conceptual model (CN-P1; `ttr-parser`, `ttr-semantics`, the TS and Python parsers).**
  `model cn` with `def kind` · `event` · `quality` · `phase` · `relation_type` and the cn `def role` on one shared
  body (typed `description`, `label`, `tags`, the stereotype refs, `grounds`, `involves` with `as`-labelled
  participants, `period`, `extent`, `basis`, `value_space`, `definition` / `members` as expression blocks, inline
  `lexicon`, then free-form properties in authored order); ten binding kinds under `model binding`
  (`cn2md_kind | role | quality | event`, `cn2er_kind | role | event | quality | phase`, `cn2db_concept`); the
  `concept { … }` sugar inside `cubelet`, `dimension`, `domain`, `measure`, `entity` and `attribute`; lexicon
  entries gain `default:` and `sense_priority:` and take `for: cn.<X>`. Additive — every 0.16 file parses
  unchanged and every conformance golden 01–74 is byte-unchanged; fixtures 75–79 added, zero drift on the three
  targets. `ttr-parser` (Kotlin): `ConceptDef`, `ConceptBindingDef`, `ConceptSugar` (on entity,
  attribute and the four md hosts), a sealed `ConceptProperty`, `EmbeddedBlock`; `LexiconEntryDef.default` /
  `sensePriority`; codes `ttr/duplicate-property` (also a second `concept { }` on a host),
  `ttr/expression-block-required`; `EmbeddedBlock.location()` counts code points and steps over a string
  form's `escapes` (a backslash escapes any character there, a line break too). `ttr-semantics` carries the cn
  defs through unchecked (the cn semantics, the typed model and `ttr-writer` support are CN-P2). `model cnc` and
  `roles:` are deprecated (they parse unchanged). Tooling: TextMate highlighting and the formatter's cn layout
  (see `packages/grammar/CHANGELOG.md` 0.17). Manual: [Conceptual model (cn)](docs/manual/en/20-conceptual-model.md).
- **Grammar 0.17.2 — the cn semantics (CN-P2; code only, `TTR.g4` stays 0.17).** What CN-P1 carried through
  unchecked is now resolved, desugared and checked, the same on TS, Kotlin and Python (conformance `out-ts-sem` 01–106
  zero drift on three targets):
  - **`ttr-semantics`** — `cn` is a model code: a concept keys `<pkg>.cn.concept.<Name>`, an event's participant
    labels are its children (a bare participant's label is its concept's name lower-cased). A reference from a cn slot,
    or written with the `cn.` head, resolves **among concepts only**; an element reference never reaches a concept, so
    no existing reference moves. `grounds:` and `concept { }` desugar to canonical bindings (`<Concept>.grounds`,
    `<Concept>.concept`); **one grounding per concept** — a second is `cn/duplicate-grounding`, the first is read.
    The model-level `cn/*` slugs (contracts §7): `duplicate-grounding`, `grounding-target-kind`, `role-no-event`,
    `phase-double-definition`, `hierarchy-shape`, `participant-path-broken`, `involves-unlabelled-duplicate`,
    `unknown-relation-type`, `antirigid-supertype`, `db-grounding`, `ungrounded`, `phase-no-definition`,
    `event-no-period`, `cnc-deprecated`, and `ttr/required-property-missing` for a bearer-less quality or phase (the
    lexicon pair `duplicate-default-sense` / `phase-as-default` is TS-only).
  - **Resolution: the slot-filling fallback on Kotlin and Python (ttr-core#228).** The project-wide step tries a
    written form as an exact key first (`er.entity.store` is the root package's `store`, whose key it is); after it,
    `Resolver.resolveReference` reads a reference into its slots and looks for its name path in the reference's package
    and model (its kind too, when written; for `db` its schema — written, else the file's), then in its model, then
    anywhere, as TS's `slotResolveReference` does. So `grounds: er.entity.store` in `hartland.west` names west's
    `store` beside `hartland.east`'s (D10 "current package first"), `md.revenue` names the md measure beside a lexicon
    term `revenue`, and `db.Orders.cust_id` in a `schema dbo` file names dbo's table beside `archive`'s; a scope with
    several candidates is `ttr/ambiguous-reference`. Before, these stayed unresolved on Kotlin and Python while TS
    resolved them, and the cn tier read the gap as a dangling grounding. TS also reads the manifest's package and
    project default schema (`modeler.toml`), which Kotlin and Python have no notion of. Fixtures 102, 106, 107, 108.
  - **The sugar merge rule reads a property's meaning alike on the three runtimes.** An object's entries in any order
    say the same (`period: { end:, start: }` = `{ start:, end: }`); a `lexicon { }` block is compared by its five known
    keys, each form quoted (`["red,blue"]` ≠ `["red", "blue"]`). Fixture 103.
  - **A `concept { }` on a measure written inline in a cubelet's `measures:` is `cn/grounding-target-kind`** — it
    grounds nothing (the inline measure is no symbol a grounding could name); it was dropped silently on all three.
    Fixture 104.
  - **A named concept import counts as used.** `ttr/unused-import` reads the reference whole (its cn context) and
    compares the concept's package, on TS, Kotlin and Python — `import hartland.core.Customer` beside `involves:
    [Customer]` was reported unused, and the safe fix deleted it. A concept a `concept { }` block alone declares is
    located at its name. Fixture 105.
  - **`ttr-writer`** — `TtrRenderer` writes concept defs, the cn bindings and the `concept { }` sugar in the
    formatter's layout; expression blocks re-parse byte-exact.
  - **`ttr-metadata`** — the typed tier `CnSchema` (`SchemaCode.CN`, library-only): every concept with what the
    project states of it, its one grounding, where it lands on the er layer (`erTarget`, `via` DIRECT | MD_HOP,
    `grade`; a defined phase inherits its bearer's), the md → er hop seam (`MdErHop`; P2 fills it from explicit
    `md2er_cubelet`: `ExplicitMdErHop`, else `md/er-unmapped` / `md/er-ambiguous`), the reverse index
    (`liftsTo`), lexicon links, open-tier relation types. S2.7 adds `Concept.hop` (the hop's answer for the concept's
    own md grounding) and `CnSchema.elementTerms` (canonical lexicon terms on md / er elements, by ref).
- **`TTRP.g4` 0.4 → 0.5 — the conceptual-model definition forms (CN-P2 S2.6, CN-D29; `ttrp-frontend`, Kotlin
  only).** A cn `definition:` / `members:` / `filter:` block is a TTR-P expression; 0.5 adds what it needs and 0.4
  lacked: `[not] exists C [v] (, C [v])* involving p [as label] … [where e]`, the concept aggregate `count(C involving
  … [where …] (, name: e)*)` + `.quality`, `x [not] in <call>` (`code in descendants(Kind, 'X')`), the temporal words
  `at_or_before before contains ended_before overlaps` (infix, comparison level), `this` (+ a path), and `end` after a
  dot. New tokens: `exists involving where this at_or_before before contains ended_before overlaps`; eight stay soft
  (still names), `this` does not. In a TTR-P document a temporal word followed by `:` is a route or a config key as in
  0.4 (`before: is_early`), never the comparison. Every 0.4 document parses to the same AST, except a column named
  `this`. The AST gains a sealed `ConceptForm` family (`ExistsExpr`, `ConceptAggregate`, `ThisRef`, `InCall`,
  `TemporalPredicate`); a TTR-P document refuses each wherever it sits (a chain op, a recipe route, a decision
  statement, a wiring `when:`) with **`TTRP-CN-001`**, and the emitters treat them as `UNSUPPORTED_NODE`.
  **Migration:** a TTR-P program with a column named `this` now fails `TTRP-CN-001` — rename the column (`this` always
  reads as the cn `this`). TTR-P spans count code points (a span after an astral character on an earlier line ended
  one column short); a syntax error at the end of the input is an empty span. Where 0.4 already spelled a construct the cn
  spelling is TTR-P's: `:as_of`, `:name`, `hours(24)`, `within(x, last: d)`, `<>` (cn contracts §1.1 "The 0.5
  spellings"). **`TtrpParser.parseExpression` reads the whole input** (`standaloneExpr : expr EOF`, ttr-core#202): a
  tail after the expression is `TTRP-PRS-001` — it was dropped silently. The TTR-P formatter renders `<>` as `<>` (it
  wrote `!=`, which does not lex).
- **`ttr-concept`** (not published) — **`ResolvedCnModel(model, definitions, snapshotHash)`** replaces the placeholder:
  the reconciled `Model`, every definition block parsed with `TTRP.g4` 0.5 and name-resolved (`CnDefinitions`: the
  definition's reads — concepts, inlined definitions, `:name` parameters, `:as_of`, instant comparisons), and the
  definition-level `cn/…` slugs (`definitionDiagnostics()`): `cn/definition-syntax`, `cn/definition-unknown-name`,
  `cn/descendants-no-hierarchy` (new), `cn/definition-cycle`, `cn/definition-unresolved`,
  `cn/definition-unreachable(md|er)`, `cn/basis-mismatch`, `cn/imprecise-comparison`. `Diagnostic` gains `location`.
  **The hygiene report v2** (S2.7, contracts §7): `CnConceptService(model).hygieneReport()` — per concept its grade,
  `via`, grounding and the hop column, its landing, core vs open (the free-form keys and `relations:` edges listed),
  dangling grounding refs, redundant term duplicates (a form a concept's term shares with a term on an element that
  lifts to it), phase-as-default rows and retired codes (none until vocabulary versions register) — then the
  definition-level findings; `HygieneRender` renders it as JSON and as markdown. **`ttr cn hygiene <dir>
  [--format text|json] [--fail-on error|warning]`** (an `application` entry point; `just cn-hygiene <dir>` runs it
  from the repo until the module publishes). The other service families are still CN-P3. A usage error (an unknown
  flag or value, a missing argument) exits **2**, as the contract pins — clikt's own 1 read as "findings at
  `--fail-on`" — and so does a model that cannot be read (one line on stderr, no stack trace); `just cn-hygiene`
  runs the installed distribution with the arguments as given, so the exit code and any path survive. The stock
  `cnc.role.*` vocabulary loads with the model, so a deprecated `roles: [fact]` is no load error.
  The markdown escapes authored text (term forms, open-tier entries); a nested list in a participant or `via:` path
  is read through, as TS reads it. A window reads `:as_of`: `within(x, last: d)` counts as `x <= :as_of` in the
  `basis:` table (`x >= :as_of - d` beside it), `within(x, from:, to:)` as its two comparisons; `age(since:)` reads
  `:as_of`.
- **TTR-P — the recipe checker (AU-core-P1; `ttrp-frontend` · `ttrp-graph` · `ttrp-cli`).** A recipe is checked
  against the world and the model: the role shape and wiring (`TTRP-REC-000`), the action wiring typed against
  `def action` (`-001`…`-003`), the candidates' key (`-004`, `-005`), key lineage with each context's class (lookup /
  per-candidate / set-level), the recipe's mode verdict and windows (`-010`…`-012`), parameters (`-020`, `-021`),
  transitions against `states:` (`-030`), the turn rule (`-040`), snapshot measures (`-050`, a warning), writes in an
  island (`-060`) and a decision with an island of its own (`-070`); time is typed — `:as_of`, durations and date
  arithmetic, `working_days(between:, and:)`, `age(since:)`, and the `latest(by:, per:)` / `within(attr, last: … |
  from: …, to: …)` ops. `ttrp explain` adds the checker's section to a recipe's skeleton; `ttrp check` runs the
  checker on a recipe. `ttrp build` still refuses a recipe (`TTRP-REC-099`) until the recipe compile.
  Also, for every TTR-P program: a load may name `er.entity.<name>` (the imported entity); the language design's
  argument forms are read — `join(…, kind: left)`, an op as an argument (`right: load(…)`), `calc(a = e)`,
  `select(c, x = e)` (they were parsed and silently dropped); in a TTR-SQL island a select item's `AS alias` names
  its column (it was dropped), a qualifier of any table joined so far reads the next join's left side, and
  `days(n)` / `days(:p)` are durations. A world's automation executors (`extends: n8n_l1`, …) no longer fail the
  TTR-P world binding (`TTRP-WLD-005`).

- **`ttr-translator`** ⚑ **stackable queries: a logical query read by another is a temporary entity** (LQ-T6, L-30).
  In a logical body, `FROM obj.query.x r` (a logical query served under OBJ, as a metadata worker and now the
  translate service serve them) is a side of a bare `JOIN` like an entity. Its attributes are the query's output
  columns, and **its relations follow its columns**:
  - a column that passes an entity attribute through unchanged (as is, renamed, or a `GROUP BY` key) keeps that
    attribute's relations; a relation is inherited when every one of its attributes on that side is passed through;
  - a relation bound only to its foreign key (no `join:` pairs) is inherited too: its pairs are read from the FK
    through both entities' column bindings (a query-bound entity's through that query's column lineage);
  - a column passing all of an entity's key attributes through relates the temporary entity to that entity on them
    (`FROM obj.query.top_customers t JOIN customer`);
  - an aggregate or computed column carries none.

  So `SELECT shopper.last_name, r.revenue FROM obj.query.shopper_spend r JOIN shopper` is conditioned
  `r.shopper_id = shopper.shopper_id`; it was `ON TRUE`, a Cartesian product with `JOIN_NO_RELATION`. Two candidate
  relations stay unconditioned and warned, never a guess. Only the bare `JOIN` is decided this way: the comma list and
  `CROSS JOIN` reach the wire carrier after UNFOLD has inlined the body, and stay `JOIN_NO_RELATION` as a derived
  table does. A db query read by name stays a derived table. New internals: `ColumnLineage` (Calcite column origins
  over a stored plan), `RelationPairs`, `TemporaryEntity`; no public signature changed.
- **`ttr-translator`** — an FK-only relation to an entity stacked on a query whose tables sit behind an `Aggregate`
  (ttr-core#204) is conditioned. `JoinPolicy` reads its pairs from the FK through the column bindings, where
  `JoinerPhysical` could find no table to match the FK against and left the join a Cartesian product with only the
  INFO `JOIN_RELATION_WITHOUT_PAIRS`. When no pairs can be read (the FK column is not a group key), the join is now
  `JOIN_NO_RELATION` at WARNING, with that side rendered as a derived table, instead of silent. Everywhere else an
  FK-only join is decided exactly as before: hartland, the investment model and the veles fixtures give byte-identical
  stored plans, warnings and SQL.
- **Grammar 0.15 → 0.16 — the automation model (AU-core-P0 · S0.2; `ttr-parser`, `ttr-writer`, `ttr-semantics`,
  `ttr-metadata`, the TS and Python parsers).** `model automation` with `def parameter` · `action` · `service` ·
  `approval` · `program` · `recipe` (one permissive body: typed properties first, then free-form entries whose
  values add durations `2 working_days`, tagged strings `schedule "…"`, call-shaped values and `*`); `def role` gains
  `resolve` / `delivery` / `members`; `transition: order.state -> held { from: placed }` and `set: a.b = column`; the
  world gains `def identity`, unnamed `def grant`, `def deployment` and `def process … steps: [ def step … ]`;
  attributes gain `states:` / `transitions:`. Additive — every 0.15 file parses unchanged and no conformance golden
  moved; fixtures 71–74 added. `ttr-semantics`: `AutomationValidator` / `StatesValidator` (`ttr/automation-*`,
  `ttr/states-*`), with a TS twin in `@tatrman/semantics` and LSP hover. **`ttr-metadata`**: a new tier
  `SchemaCode.AUTOMATION` (`AutomationSchema` — parameters, actions, services, roles, approvals, programs, recipes as
  typed objects), `World.identities / grants / deployments / processes`, `WorldStorage.writable`,
  `Attribute.states / transitions`, and the shipped stdlib entities `automation.obligation`, `state_history`,
  `approvals`, added to any source that declares `model automation` or imports an `automation` package. Manual:
  [Automation](docs/manual/en/19-automation.md).
- **TTR-P toolchain (`ttrp-frontend` · `-graph` · `-emit` · `-cli` · `ttrp-lsp`) — the recipe block (AU-core-P0 · S0.1).**
  TTR-P grammar 0.3 → 0.4 (additive): `recipe { key / as of / parameters / document / protocol }` with `candidates` /
  `context` role containers (island forms `target` · `builtin` · `foreign … per candidate | set schema` · `call` ·
  `turn … ask … answer`, an optional `window { by: over: }`), a `decision` ending in a `switch` statement (routes,
  `mode:`, `else:`, `because:`, `detail:`) and an `actions { }` wiring block. Expressions gain `:name` bindings, the
  duration literal (`30 days`, `days(:p)`) and named function arguments; `aggregate { group_by: k }` is accepted beside
  `group by k`. Every new word is a soft keyword — existing names keep working. New AST (`ast/Recipe.kt`), new
  expression nodes (`ParamRef`, `DurationLiteral`, `DurationParam`) and `FunctionCall.argNames` (empty for positional
  calls). `ttrp explain` prints a recipe's skeleton; `ttrp build` refuses a recipe (`TTRP-REC-099`) until the recipe
  compile lands. New diagnostics `TTRP-PRS-006` / `-007`. Manual: [Recipes](docs/manual/en/18-recipes.md).
- **TTR-SQL fragments** — `:name` is a parameter binding (it was silently read as a column: the lexer dropped the
  `:`); a clause keyword is a name after a dot (`er.entity.order`); any character the lexer cannot read is now the
  generic reject instead of being dropped.

- **`ttr-translator`** — `Translator.savedQueryReferences` (and `SavedQueryReferenceExtractor.fromSource` under it)
  now promotes Calcite's literal charset to UTF-8 first, like `parseToRelNode` and `unparseFromRelNode`. Calcite
  freezes the charset when it first loads; a metadata worker calls this for every saved query before its first parse,
  so on 0.12.1 Calcite stayed on ISO-8859-1 for the process and every later body with a literal outside Latin-1
  (`'Poštovné'`) failed — `Failed to encode … in character set 'ISO-8859-1'`, or a validation error that names none of
  it when the literal sits under the typed-placeholder retry. The test JVM pins `calcite.default.charset`, which hid
  it: `SavedQueryReferencesCharsetSpec` runs the sequence in a JVM of its own.
- **`ttr-concept`** (new module, **not published**) — the conceptual-model (cn) layer below the determinism
  frontier: `ConceptService` (statement validate/lower/explain · assertion validate/lower/explain ·
  `definitionRender(md|er)` · `materialize` · `hygieneReport`) as an **interface** with a `NotImplementedConceptService`
  stand-in, plus its result types. Scaffold only (CN-P0 S0.4): every body is CN-P3. A `verifyNoLlmDependency` task in
  `check` fails the build if the module's runtime classpath ever resolves an LLM, gateway, kantheon or HTTP-client
  artifact. Not in any publish bundle yet (see `publish.yml`'s header).
- **`ttr-plan-proto`** — three **pre-release** packages for the cn frames: `org.tatrman.concept.v1` (`refs.proto`:
  `ConceptRef`, `Candidate`, `Confidence`, `MemberRef`, `Instant` + `Granularity`, `Period` + `EndState`, `Value`),
  `org.tatrman.statement.v1` (`statement.proto`: the read frame, `as_of = 10`; `ASK_SET` reserved and refused) and
  `org.tatrman.assertion.v1` (`assertion.proto`: the write frame, `asserted_as_of` apart from `period`). They ship in
  the jar from the next translator tag but are **not a stable wire** until cn's P3 freezes them — no consumer
  should depend on them before then. The jar now bundles 9 `.proto` files (`verifyProtosInJar`). The Python wheel is
  unchanged: it lists its protos explicitly.

- **`ttr-metadata`** — a `def query` in a `model db` file loads as the db query it is (`db.<schema>.query.<name>`,
  the same object a directive-less file declares); it was refused as `ttr/wrong-file-kind` (ttr-core#193).
- **`@tatrman/semantics`** — binding targets are references (ttr-core#194): an entity's
  `binding: { target: { table | view | query: … } }` and a `def er2db_entity`'s `target:` are in the reference index,
  so find-references, rename and go-to-definition on a table, a view or a query (db or logical) reach the entities
  bound to it. New `collectBindingTargetReferences`.
- **`@tatrman/semantics`** — a short binding target (`x`, `<schema>.x`) resolves as the metadata loader reads it: the
  db lane first (`db.dbo.x`, `db.<schema>.x`) for a `table:`, a `view:`, a `query:` and a bare `target:` alike, never
  the entity of that name; a short `query:` whose default names no query falls to the one query of that name in
  either lane (a logical query, or a db query in another schema), and none or several leave it unresolved. The column
  bridge (`binding: <column>`) reads the entity's target the same way, so attribute bindings under a short
  `table: x` are navigable too. Short targets are resolved by canonical key, not by a full resolver walk.
- **`@tatrman/lsp`** — prepareRename / rename on a binding target, a mapping column or an fk renames the object it
  names; it renamed the enclosing entity (definition, references and hover already followed the ref).
- **`ttr-metadata`** — `ttr/wrong-file-kind` derives the kinds a `model db` / `er` / `cnc` file may hold from
  `modelForKind`, so it cannot drift from the symbol table: a `def drill_map` in a `model db` file and a
  `def er2cnc_role` in a `model cnc` file load (both were refused). `def area` and the `def project` header are
  tier-neutral, like `def schema`.

- **`ttr-translator` + `ttr-plan-proto` + `ttr-metadata` + `ttr-semantics` / `ttr-parser`** ⚑ **logical queries
  (LQ) — a saved query written over the E-R model, and entities stacked on it.** A `def query` declared in a
  `model er` file is a *logical query*, `er.query.<name>`: its body is SQL over entities (entity and attribute
  names, a bare `JOIN` conditioned from the relations' `join:` pairs), and an entity bound to it
  (`binding: { target: { query: er.query.<name> } }`) is an ordinary entity whose attributes bind to the
  query's output columns. A query anywhere else stays the db-layer object it was (`db.<schema>.query.<name>`).
  Everything new is opt-in; every existing caller is byte-identical.
  - **`ttr-semantics`, `@tatrman/semantics`, Python `ttr_parser.semantics`** — `modelForKind(kind, declaringModel)`
    / `buildCanonicalKey(…, declaringModel)`: the file's `model` directive moves only a `query` (to `er`). Kotlin
    keeps the old signatures (`@JvmOverloads`). Conformance fixture `70-logical-query`, identical in all three
    runtimes.
  - **`ttr-parser`** — new `DiagnosticCode.LogicalQueryParameters` (`ttr/logical-query-parameters`): a logical query
    with `parameters` (a parametrized query stays a db query). A warning in both walkers (an error would empty the
    file in Kotlin and make TS whole-file tools refuse it); the load-time refusal is ttr-metadata's.
  - **`ttr-metadata`** — a `model er` query loads as `Query((ER, "query", name))`; the er file-kind allowlist admits
    `query`; export writes logical queries to their own `er-query.ttr` under `model er`; the reconciler refuses a
    logical query with parameters (`logical_query_parameters`). A short `query:` binding target (`query: x`,
    `query: query.x`) whose db-lane default names no loaded query resolves to the one loaded query of that name — a
    logical query — as the editor resolves it.
  - **`ttr-translator`** — `Translator.parseToRelNode(…, strictLane = false, expandLogicalBodies = false)` and
    `translate(…, expandLogicalBodies = false)`:
    - `strictLane` parses a saved query in its declared lane: the schema detector runs although `sourceSchema` is
      stated, and anything it does not confirm fails — `mixed_lanes` (entities and tables together), `lane_mismatch`
      (the other lane, unknown names, no stated lane); a stated-ER query with parameters is
      `logical_query_parameters`. Codes are constants on `Translator` (+ `entity_query_output_mismatch`, reserved for
      the metadata workers).
    - `expandLogicalBodies` ends the ER half (ER target only) with the new stage `EXPAND_LOGICAL_BODIES`: an entity
      stacked on a logical query whose stored body is an ER plan is expanded in place under a boundary Project stamped
      `expanded_from = <entity>`, recursively (`entity_query_mapping_cycle` on a loop). Bodies that read tables
      (the `__filter` row-filter queries) are left to MAP_TO_PHYSICAL. A validator's ER pass can then secure the
      entities a stacked entity reads. MAP_TO_PHYSICAL closes a stamped boundary into the form it gives every
      `ToQuery` boundary and ends the stamp, so the physical plan is byte-identical with the option on or off.
    - `Translator.outputColumnNames(plan)` — a stored body's output names (for the workers' binding check).
    - REL_NODE re-entry: the stamp rides the decoded Project as a Calcite hint (its schema code by wire number, so
      an unknown code round-trips); the decoder never merges a stamped Project with an adjacent one, never pushes a
      limit straight above a boundary into the body's Sort, and an Aggregate over a boundary is neither pruned nor
      dropped as redundant (RelBuilder would otherwise break the on/off identity).
    - The strict lane is decided on the plan: the detector reads only the FROM clauses and leaves saved-query
      references (`obj.query.<name>`) out of its verdict, so after UNFOLD the plan must read the declared lane and
      only it — a sub-query (WHERE / select list / HAVING) or an unfolded saved query reading the other lane is
      `mixed_lanes` (beside the declared lane) or `lane_mismatch` (instead of it); a body whose lane is read only in
      a sub-query, or through a saved query of the same lane, parses. New: `SchemaDetector.detect(…,
      savedQueryRefsNeutral = false)` and `TableIdentifierExtractor.fromQuery(…, skipSavedQueryRefs = false)`
      (`@JvmOverloads`; defaults unchanged).
    - `EXPAND_LOGICAL_BODIES` refuses a stacked scan that declares no columns (`entity_query_no_columns`) rather
      than leave it unexpanded, where the entities its body reads would escape the ER-level checks.
    - ⚠ Binary compatibility: both entry points carry `@JvmOverloads`, so explicit-argument (Java-style) callers
      compiled against 0.11.x keep working; Kotlin callers that relied on default arguments call the synthetic
      `$default` method, whose signature changed — recompile against 0.12.0.
  - **`ttr-plan-proto`** — plan.v1 `ProjectNode.expanded_from = 3` (`QualifiedName`, optional; reserved `4 to 7`).
    The only wire change; readers that do not know it ignore it.
  - Test fixtures: `HartlandStackModel` (the MJ Hartland slice + `shopper_revenue` stacked on
    `er.query.shopper_revenue`, a two-level `big_spender`), published with the translator's test fixtures.
  - Known, pre-existing (not LQ): a literal compared with a FLOAT attribute encodes as `CAST(int)` on the first
    encode and as a FLOAT literal after a REL_NODE round trip, so a body with such a comparison yields physical plans
    that differ in that literal's encoding between the option on and off — the same difference today's single-call
    vs two-half paths already show.

- **`ttr-translator`** ⚑ **saved-query references a metadata worker can serve (LQ, D4).** A SQL body reads
  another saved query as `obj.<namespace>.<name>`; UNFOLD inlines its stored plan. The surface existed, but nothing a
  worker can build fed it. Additive for every body without an `obj.*` reference.
  - `Translator.savedQueryReferences(source, language)` — the `obj.*` references a body reads (FROM positions at any
    depth: joins, CTE bodies, derived tables, set-operation branches, sub-queries), as OBJ qnames, deduplicated,
    first occurrence first; the source as a worker holds it (`;`, `TOP`, hints, `{name}`). For parsing a model's
    saved queries in dependency order. Pure (no model).
  - An OBJ saved query with no declared `outputColumns` takes its row type — names **and** types — from its stored
    plan (`SavedQueryCalciteTable`), so `SUM(…) AS revenue` is numeric to the reader. Declared columns still win.
  - UNFOLD refuses a referenced body that declares parameters: `saved_query_parameters` (substitution is not
    implemented; before, the body was inlined with its parameters unbound).

- **`ttr-lexicon-compile`** ⚑ **the operator stdlib asks for a count, an average and a superlative
  (ttr-core#178).** A question asking "how many" or "average" resolved to the same lattice as a plain total,
  so a consumer writing a query from it answered a SUM. The stdlib grows from six operators to eight
  (`LexiconStdlib.OPERATORS`), and every estate archive built with this toolchain carries them.
  - **`op:count`** (`skills/count.md`, requires `count-subject`): distinct identities, not rows — a dimension
    that keeps history holds several rows per member. A counted word that names a measure ("how many units",
    „kolik činily tržby“) is the measure's amount, not a count. Triggers: cs *kolik · kolika · počtu · počty ·
    počtů*, and the diacritic-free *poctu · pocty* (EXACT; one edit from *počty · počtu* are *pošty · poštu*, the
    post office and the mail), *počet · počtem* (TYPOS(1)); en *how many · number of · count of · count* (EXACT).
  - **`op:avg`** (`skills/avg.md`, requires `avg-measure`): a sum over a count of the unit, from one result
    set, with the unit named in the answer. Triggers: cs *průměrný* in all eleven case forms, *průměrně ·
    průměr · průměru* (TYPOS(1)), *v průměru* (EXACT); en *average · averages · mean* (EXACT; one edit from
    *average* is *overage*, a surplus).
  - **`op:top-n` superlatives**: cs *nejlepší · největší · nejvyšší · nejprodávanější*, each in all six case
    forms (*nejprodávanějších* used to look up nothing), TYPOS(1); en *highest · biggest* (TYPOS(1)), *best*
    (EXACT).
  - **Left out on purpose**: en `per` and cs `na` (they name a grouping, a place or a share's whole far more
    often than an average's unit — "revenue per month" is twelve totals), and en `most` ("the most recent
    month" is a period). Bare en `number` is left out too (*order number*). A multi-word trigger is EXACT, as
    a TOKENS row fires on its fragment.
  - **`op:top-n` body**: a top-N with no number answers the top 10 and says so; it is no longer a gap. A
    question that asks for one thing in the singular ("which store has the highest …") asks for the top one.
  - New `StdlibOperatorWordsSpec`: every trigger looked up as the matcher looks it up, a guard of plain
    questions in which no operator may fire, and a check that each `Applicability:` paragraph names exactly
    the frontmatter's `requires:`.
  - ⚠ **Consumers**: `count-subject` and `avg-measure` are new requirement names. A consumer that reads
    requirements from the `Applicability:` prose and does not know them should refuse the operator (as it
    would any requirement it cannot evaluate) until it learns them. The archive schema is unchanged.

- **`ttr-translator`** ⚑ **behaviour fix — a filter that can never hold returns no rows instead of failing
  (ttr-core#148, ttr-server#203).** `RelBuilder.filter` folds a contradiction (`warehouse_name = 'Memphis DC'
  AND warehouse_name = 'Allentown DC'`, two disjoint date ranges ANDed) into an empty `Values`: the row type,
  no rows. The REL_NODE re-entry of the two-half pipeline writes it to the wire as a `ValuesNode` with
  `output_columns` and no `rows`, and `UnparseFromRelNode` then failed in every dialect with `Value count must
  be a positive multiple of field count`.
  - `PlanNodeDecoder`: an empty `ValuesNode` decodes to an empty `Values` whose row type comes from
    `output_columns` (each tag → the type the encoder took it from, nullable), so the operators above it are
    rebuilt against the plan's columns. It round-trips the wire byte for byte.
  - New `codec/sql/TypedEmptyValuesRelToSqlConverter`, used by `RelToSqlUnparser`: Calcite renders an empty
    `Values` as `(VALUES (NULL, …)) … WHERE 1 = 0`, and a bare NULL takes whatever type the engine picks.
    PostgreSQL picks `text`, so `SUM` over the empty relation failed with `function sum(text) does not exist`
    and a join on one of its columns with `operator does not exist: bigint = text`. DuckDB and SQL Server
    pick an integer. Each NULL is now cast to its column's type in the dialect's spelling:
    `CAST(NULL AS BIGINT)`, `VARCHAR(MAX)` / `VARCHAR` / `CHAR`, `FLOAT` / `DOUBLE PRECISION` / `DOUBLE`,
    `DATETIME2(0)` / `TIMESTAMP(0)` / `DATETIME`, `BIT` / `BOOLEAN` (SQL Server / PostgreSQL and DuckDB /
    MySQL). MySQL has no CAST to BOOLEAN, so that one NULL stays bare. A non-empty `Values` renders as before.
  - The answer: an ungrouped aggregate over the empty relation is its one row (`SUM` → NULL, `COUNT` → 0),
    anything else is no rows, and the result columns keep their names and types. This also applies when the
    filter folds during the unparse itself (a single-pass `Translate`), which already rendered untyped NULLs.
  - Types come back at the wire's resolution: a relation that crossed the wire carries surface tags, so a
    `decimal(18,2)` column's NULL comes back `DOUBLE`, as every decoded column does.
  - `EmptyValuesWireSpec`, `EmptyValuesUnparseSpec` (the ttr-server#203 and ttr-core#148 queries, a projection,
    an inner and a left join with one side empty × every dialect × `optimize` on and off, plus the per-dialect
    SQL for the ttr-server#203 query), `TypedEmptyValuesRelToSqlConverterSpec`. The plan wire format and the
    parse output are unchanged.

- **Grammar marker `0.15` — no syntax change; the toolchain bundle cuts at `0.15.0`.** `TTR.g4` is unchanged
  below its header. The minor moves because this bundle changes public JVM signatures in `ttr-metadata`
  (`MetadataRegistry.swap(…, layouts)`, new fields on `RegistrySnapshot`, `SourceSnapshot`, `LayoutFileRef`,
  `TtrgGraph`, `TtrgIssue`): a `0.14.x` patch would let a jar compiled against `0.14.0` meet them at run time as
  a `NoSuchMethodError`. Move the grammar and metadata refs to `0.15.0` together and recompile.
- **`ttr-parser` · `ttr-metadata` · image `ttr-viewer`** — **the catalog serves layouts (VL-P2).** A layout file
  committed under the model root reaches every viewer of that model (docs: *Operate → Deploy the Studio Viewer →
  Layouts the catalog serves*).
  - `ttr-metadata`: a source asked for layouts — **`FileBasedSource(…, layouts = true)`**, off by default;
    only a process that serves layouts asks — collects the layout files (every `.ttrg` with its sibling
    `.ttrl`, in the same listing as the model files, never parsed as model) as `SourceSnapshot.layoutFiles`
    (`source.LayoutFileRef`), and its version covers them (`ModelStorage.fetchVersion(extensions)`, new,
    defaulted; `LocalFsStorage` hashes only what the load reads), so a layout-only change is swapped in — and
    a designer's `.ttrg` / `.ttrl` write is no new model version where nobody serves layouts. A layout file
    that cannot be read is marked `LayoutFileRef.unreadable`, never a failed load.
    **`layout.LayoutIndex`**: `build(snapshots, model)` reads and resolves every layout file into
    `ResolvedLayout` (full-qname objects and positions, missing / ambiguous / ignored, `positionsFrom`, the
    path under the model root); a file that cannot be read or does not parse is a `LayoutIssue` (a sidecar's
    own under the `.ttrl`, one line each) and is not indexed; a name two files declare is served by neither,
    each an issue naming the other; a failure of the whole index costs the layouts, never the model.
    `RegistrySnapshot.layouts` (default empty) is published by `MetadataRegistry.swap(…, layouts)`, which
    `MetadataRefresher` now calls with the index built from the loads it reconciles.
  - `ttr-parser`: **`loader.TtrgLayoutReader`** — a `.ttrg` and its optional `.ttrl` → one layout document,
    the JVM twin of the viewer's reader: the sidecar's positions win, a sidecar without `canvas <graph name>` is
    read from `canvas main`, and a sidecar's residue (a key the graph does not list, nodes under a stated
    `mode: auto`) is dropped with a warning. The sidecar is read as the viewer's `readTtrl` reads it (a
    `viewport` or another unknown property skipped with a warning, bare node keys and `collapsed` items), not
    by the strict `TtrlLoader`, which is unchanged; the shared vectors gain the case `sidecar-lenient`.
    `TtrgIssue.sidecar` marks a finding about the `.ttrl`; `TtrgGraph.nodeLines` is new, defaulted.
  - Image `ttr-viewer`: the catalog proxy forwards `GET /model/layouts` and `GET /model/layout` (seven read
    routes); anything else under `<base>veles/` is still a 404, and a read route asked with another method a 403.
- **Studio Viewer (`@tatrman/designer`, image `ttr-viewer`)** — **layouts (VL-P1).** Pick the cards, place
  them, save the picture (docs: *Operate → Deploy the Studio Viewer → Layouts*).
  - The **Objects** panel: every card of the schema by package, with checkboxes, search, All · None ·
    Neighbours · Invert and a *Missing* group; the whole schema's first change makes the tab an unsaved
    layout. **Hop edges**: a dashed `…` edge between two shown cards joined through a hidden one, with an
    inspector and **Show**. A **view menu** on a card (Expand (+n) · Expand all levels… · Hide · Hide others ·
    Inspect) and on a hop edge (Show), beside the injected edit menu, never instead of it; shift-click
    multi-select. A checked card is placed beside its neighbour; **Re-layout** runs ELK over what is shown.
  - **Open layout…** (`.yaml`, or `.ttrg` + `.ttrl`; also by dropping a file) and **Save as…** (YAML or TTR,
    the exact text shown first); commands `layout.open|saveAs|new|relayout`; a tab with unsaved layout
    edits is marked `*` and guards a page leave. New runtime setting `VIEWER_LAYOUT_FORMAT` (`yaml` | `ttr`,
    default `yaml`; anything else stops the container with exit 64).
  - On a catalog: `layoutPersist` is now `'file'` (was `'none'`) — the tab holds the layout, **Save as…**
    downloads it; the spine lists the layouts the catalog serves (`GET /model/layouts`,
    `/model/layout?name=`, once a Veles serves them) after `db` and `er`, each with a shareable link. The
    truth chip says where the layout lives (`layout: file · sales.yaml`, `layout: catalog · sales`). The
    Export Layout button is gone (Save as… replaces it).
  - Supporting changes: `@tatrman/lsp` `ModelGraphEdge.kind` gains `'hop'` (+ `via`) and `ModelGraphNode` an
    optional `pkg`; `@tatrman/canvas-core` `CanvasEdge` carries `kind` / `via`; `@tatrman/tokens` gains
    `canvas.edgeHop`.
  - From the review (ttr-core#180): **Save as…** writes only what Open layout… reads — a plain subject's stale
    positions are left out, and the dialog names what the readers would refuse instead of saving it; for
    TTR it names the references the grammar cannot spell (a label, a keyword-named table) and offers YAML.
    The notation lives in the layout: an opened layout's skin reaches the canvas, a pick marks the layout
    edited. The shift-selection is exactly what is drawn and stays on its tab; a relation edge's right-click
    keeps the browser menu; the tab menu closes on an outside click and on Escape; a drag no longer
    re-projects the picture.
- **`ttr-parser` · `ttr-writer` · `ttr-metadata`** — **layout files (VL-P0).** A *layout* — a schema, the cards
  it shows, their positions — read and written as a `.ttrg` graph block with the in-file `layout:` block, its
  references resolved against the model (docs: *Model → Layout files*).
  - `ttr-parser`: **`TtrgGraphReader`** — `ttr-designer-server`'s `graph/TtrgGraphFile` moved here as
    `org.tatrman.ttr.parser.loader.TtrgGraphReader` (`parseHeader` / `findObjectsBrackets` / `parseObjects`
    unchanged; the designer server uses the moved object). New `scan` / `parseLayoutBlock` / `parseObjectRefs`
    read the in-file `layout: { nodes: { … } }` block and the `objects` list — bare or quoted keys, integer or
    decimal coordinates, comments and strings skipped, a viewport dropped. New `model.LayoutDocument` /
    `LayoutPoint` (canonical form: alphabetical order, coordinates `floor(x + 0.5)`) and `loader.TtrId` (whether a
    reference is a grammar `id`, by running the grammar's own `id` rule).
  - `ttr-writer`: **`TtrgLayoutWriter`** — the canonical `.ttrg` of a layout; reproduces the shared test vectors
    byte for byte. Every reference is written bare — the grammar admits only an `id` in `objects` and as a
    `nodes` key — so a layout holding any other reference (a label, a table named `date`) has no TTR form:
    `write` refuses it and `unwritable` names the references.
  - `ttr-metadata`: **`layout.LayoutResolver`** — the four-step resolution rule (full qname · qname ·
    `kind.name` · bare name; ambiguous never guessed; relations and foreign keys ignored) over a
    `LayoutModelIndex`; `indexOf(model, packageOf)` builds the index in the catalog's node shape, and
    `packagesFrom(sourceSnapshots)` supplies the packages the reconciled model does not keep.
  - Alongside (not Maven artifacts): `@tatrman/parser` gains **`@tatrman/parser/layout`** — the document, its
    canonical form, the `.ttrg` writer and the `.ttrg` + `.ttrl` reader, without the ANTLR runtime (the
    keywords that cannot be an `id` part are generated from `TTR.g4` at build time and held to the generated
    parser by its tests); `@tatrman/designer` keeps the YAML form and the resolution rule (`src/layout/`; the
    `yaml` package 2.9.1 is its one new dependency); and `@tatrman/package-sdk` publishes
    `schemas/layout.schema.json` (the YAML form, format 1) and `schemas/layout-vectors/` (twelve shared test
    cases every implementation of the format is held to; every `.ttrg` among them parses with `TTR.g4`).
- **`ttr-translator`** ⚑ **behaviour fix — no VARCHAR cast without a length reaches SQL Server.** T-SQL reads
  `CAST(x AS VARCHAR)` as `VARCHAR(30)`, and the MSSQL unparse wrote exactly that wherever the plan carried an
  unbounded VARCHAR: around the column branch of the CASE `COALESCE` expands to (`CASE WHEN [email] IS NOT NULL
  THEN CAST([email] AS VARCHAR) ELSE 'dept:sales' END`), for implicit casts (`CONCAT('x', <number>)`), and for
  an authored `CAST(x AS varchar)`. Every value longer than 30 characters came back cut, without an error.
  - `MssqlSqlDialectWithFloatCast.getCastSpec` spells a VARCHAR with no length `VARCHAR(MAX)`. A length the plan
    carries is kept as it is, `VARCHAR(MAX)` included; `nvarchar` without a length stays T-SQL's own `CAST`
    default, `VARCHAR(30)`, set at parse time (`TsqlDataTypes`).
  - New `codec/sql/VarcharCastElision`, on the MSSQL unparse only: the VARCHAR → VARCHAR cast Calcite wraps
    around a VARCHAR operand of another call (no length, or the operand's own length) is dropped, so
    `COALESCE(col, 'x')` renders as a plain CASE, and an `nvarchar(n)` column (VARCHAR(n) to Calcite) is no
    longer down-converted by `CAST(… AS VARCHAR(n))`. A top-level projection keeps its cast, as
    `VARCHAR(MAX)`; CHAR and number operands, any other length, and `TRY_CAST` are untouched.
  - Postgres: `varchar(max)` was written `VARCHAR(65536)`, and Postgres silently truncates an explicit cast to
    that length; it is now an unbounded `VARCHAR`. A bare `VARCHAR` is unbounded on Postgres and stays.
  - ⚠ The rendered SQL Server text changes for every statement that carried such a cast (golden strings
    downstream move: `CAST(x AS VARCHAR)` → `CAST(x AS VARCHAR(MAX))`, or the cast disappears inside a CASE).
    The plan wire format and the parse output are unchanged.
  - Not changed: `CAST(NULL AS <type>)` still renders as a bare `NULL`. plan.v1 carries a literal's type only
    as its surface tag (`text`, `bool`, `int`, `float`, `datetime`), so a decoded NULL cannot be given back its
    authored type (`decimal(18,2)` would come back `FLOAT`, `date` a timestamp); that needs a wire change.
  - `MssqlUnboundedVarcharSpec` (21 cases, the reported statement among them); the TF goldens `r12`, `r16`,
    `r24`, `CastPhysicalTypeSpec` and `TsqlPlusSpec` move with the fix.
- **`ttrp-frontend` · `ttrp-graph` · `ttrp-emit` · `ttrp-cli` · `ttrp-lsp`** ⚑ **TTR-B rules in Czech and English
  sentences (AG B1–B6).** A business rule — checks plus a decision that requests actions — can be written entirely
  in TTR-B sentences, in either language, and compiles to the same graph as its canonical TTR-P program.
  - **Keyword skins:** ONE `TTRB.g4` whose keyword token types are spelled by data — `ttrb/roster.en.yaml`
    (`"""ttrb`, `*.ttrb`) and `ttrb/roster.cs.yaml` (`"""ttrb-cs`, `*.ttrb-cs`, first line
    `# ttr: dialect=b lang=cs`). Keywords match case- and diacritic-insensitively against the active skin;
    identifiers are exact and take the Latin-extended range (Czech names). Czech fragments lower to exactly the
    tree their English twins do.
  - **Blocks:** `If <condition>:` / `Když <podmínka>:` + indented sentences = one `filter` output each; blocks
    overlap (not else-if); a nested block is `TTRP-B-110`.
  - **Count / attach / actions:** `Count the rows of T as x.` / `Spočítej x jako počet řádků T.` and
    `Attach T to the result.` / `Připoj T k výsledku.` cross-join a one-row table into the current row; the action
    sentences `Send an e-mail …` / `Pošli e-mail …`, `Set … of …` / `Nastav …`, `Create a manual task …` /
    `Vytvoř ruční úkol …` lower to `calc { <schema columns> } -> select(…)` and are routed — through a container
    OUT port the checker adds plus program-level `display(<kind>)` wiring — to the action displays `send_email`,
    `update_field`, `manual_task` (held to the imported `def schema`, `TTRP-DSP-*`). Recipients: a column, a
    department (`"oddělení:x"`), or a column with a department fallback (`coalesce`).
  - **File-backed fragments:** `container x(…) target <engine> from "rules/x.ttrb-cs"` (`TTRP.g4` 0.3, soft
    keyword `from`; `TTRP-FRG-004` file not found, `TTRP-FRG-005` no dialect marker). The LSP opens the file from
    the clause (definition + document link) and shows the fragment's findings on it.
  - **Diagnostics as help:** reject tables per skin (`ttrb/rejects.en.yaml`, `ttrb/rejects.cs.yaml`, replacing
    `rejects/ttr-b.rejects.toml`) — a message in the skin's language and a suggested correct sentence per row; new
    `TTRP-B-101…109` (stray character, block header, indentation, malformed e-mail / set / task / count / attach
    sentence, a keyword used as a name). The LSP checks bare `ttrb` / `ttrb-cs` documents; the VS Code extension
    registers `.ttrb-cs`.
  - **Fixed:** a TTR-B container's interior (sentences) was handed to the SQL engines as if it were SQL; it now
    emits from its decomposed members on every path (only `sql` / `pandas` fragments emit verbatim). A TTR-B
    `Join that …` after a transform no longer drops the transform.
  - **Ports, joins, conditional values (B7):** a container's IN ports are names in every sentence that names a
    table (`Načti orders.` reads the port — it was `load(orders)`, `TTRP-RES-001`); `Pošli to na výstup <port>.` /
    `Send that to output <port>.` binds a declared OUT port (`TTRP-B-111`, `TTRP-B-112`); `Spoj a volitelně s b …` /
    `Join a optionally with b …` (left join); `… přes vazbu r` / `… on relation r`; `Ponech jen řádky, které
    [ne]mají protějšek v b přes …` / `Keep only the rows that have [no] match in b on …` (semi / anti join);
    `Spočti x jako 1, když <p>, jinak 2.` / `Compute x as 1 when <p>, otherwise 2.` (`case when`).
  - **Grouping, naming, no silent sentences (B8):** `( … )` groups any sub-condition (`and` binds tighter than
    `or`); `Pojmenuj to jako <jméno>.` / `Call that <name>.` names the current value, `Načti <jméno>.` /
    `Load <name>.` makes a named value current again; **`TTRP-B-113` (error)** — a value a sentence produces that
    nothing reads (no later sentence, port or display): such a sentence used to vanish silently from the SQL.
  - **Fixed (`ttrp-emit`, plan.v1 / `sql-text`):** an unqualified column in a join condition bound to the wrong
    input — `on: kód = right.kód` compared the left's FIRST column, a left-only `on: stav = right.x` failed with
    `field [stav] not found`. It now binds to the left input when the left has the column, else the right. An
    island IN port fed by a program-level model `load(…)` (a bare program's derived in-port) reads the model
    object in a host statement instead of failing.

- **`ttr-parser` · `ttr-writer` · `ttr-semantics` · `ttr-metadata`** ⚑ **Grammar 0.14 — named row schemas,
  `def schema <name> { columns: [...] }`.** A new top-level, tier-neutral def kind (additive; every 0.13 file
  parses unchanged): an ordered column list, each column written exactly like a table column (`type`,
  `optional: true`, `description`). Kotlin `SchemaDef` (+ TS / Python twins, conformance fixture 69); the
  writer renders it. `ttr-metadata` surfaces it as **`Model.rowSchemas`** (`RowSchemaRecord`, keyed
  `<package>.<name>` — not a `ModelObject`, the `areas` precedent; defaulted, so constructors stay
  source-compatible); a re-declaration is `ttr/duplicate-schema`; never a `ttr/wrong-file-kind`. ⚠ The
  bundle re-cuts at **0.14.0** (the grammar minor moved).

- **`ttrp-frontend` · `ttrp-graph` · `ttrp-emit` · `ttrp-cli`** ⚑ **Action displays: `display(<name>)` held
  to an imported `def schema`.** When a row schema named exactly `<name>` is in scope (`import <pkg>.*`), the
  rows flowing into `display(<name>)` are checked: **`TTRP-DSP-001`** missing non-optional column (error),
  **`TTRP-DSP-002`** non-assignable type (error; assignable = same type, int → decimal/float, any scalar →
  text), **`TTRP-DSP-003`** a column the schema does not name — dropped from the display (warning). A display
  name with several sources that is NOT a declared schema is **`TTRP-DSP-004`** (error); two imports declaring
  the name is `TTRP-RES-002`. Row types cross program-level wiring (`a.p -> b.q`) for the check, and `select`
  narrows. The emitted display is the schema's columns in schema order (an absent optional column a typed
  NULL) on every path (`sql-text`, Polars, Postgres).
  - **Fixed:** several sources into one display name — `manifest.json` listed one `displays[]` entry per
    source but every entry carried the FIRST one's `source {island, port}`. Each entry now keeps its own
    source; same-named entries sit in wiring order; files are unique (`out/<name>.arrow`, then
    `out/<name>~2.arrow`, …), and Polars / Postgres islands write every sink of a port, not only the first.
  - Manifest v2 (additive): `displays[].schema` (the qualified schema) + `displays[].columns` (name / type /
    optional) on an action display; a port feeding both an ordinary and an action display keeps its own
    `sql-text` statement and gains a projected `<port>~<schema>` output the action display names.
  - **Fixed:** `cast(x as <type>)` on the SQL emit paths lowered to the `Expression.cast` oneof the translator
    does not decode (`TTRP-EMT-004 … CastExpression decoding is TODO`); it now lowers to the translator's
    function form with a physical cast code (`varchar:max`, `int`, `decimal:p,s`, …) wherever the translator
    renders it (`sql-text`, translator-rendered CTE nodes). The comma form `cast(x, string)` is a
    `TTRP-PRS-001` diagnostic instead of a `NullPointerException`, and `ttrp build` prints an emit failure as a
    diagnostic line (exit 1) instead of a stack trace.
  - **Fixed (`ttrp-emit`, Postgres):** a cast calc on a Postgres island is rendered raw by the CTE planner and
    named the TTR-P spelling — `calc { s = cast(order_id as string) }` emitted `CAST("order_id" AS string)`,
    invalid PostgreSQL (also `double`, `number`, `datetime`; a decimal lost its precision). It now names the
    Postgres type (`text`, `double precision`, `numeric`, `decimal(p,s)`, `boolean`, `timestamp`; `integer` and
    an unsized `decimal` are unchanged, byte-identical).
  - **Fixed (`ttrp-emit`, Polars):** a CSV load of a `decimal` field emitted a bare `pl.Decimal`, which
    Polars ≥ 1.42 rejects (`Decimal without precision/scale set is not a valid Polars datatype`) — every Polars
    island reading a decimal CSV column failed at run time. It now reads at the field's declared precision/scale
    (`{ type: decimal, length: 19, precision: 2 }` → `pl.Decimal(19, 2)`), else at **`DECIMAL(19, 2)`**, the
    toolchain default for an unsized decimal (the type the Postgres CSV ingest already used, which now also
    honours a declared precision/scale).
  - **Fixed (`ttrp-graph`, every engine — pre-existing):** a chain ending in a container OUT port
    (`o -> filter(status = 1) -> select(a, b) -> late`) built its nodes but left them dangling, and the port fell
    back to the body's last *assigned* value — the island wrote the chain's unfiltered head (Polars wrote
    `o_1`, the SQL paths emitted the unfiltered statement), even for an ordinary display. Chain-to-port now
    means exactly `late = o -> filter(…) -> select(a, b)` (`ChainToPort`, shared by the checker and the graph).
  - **Fixed:** a REQUIRED action-display column the rows lack was silently NULL-filled on Polars and Postgres
    (only `sql-text` refused it), and `ttrp check` missed it whenever the rows reached the OUT port through a
    chain (`… -> late`) — the display pass bound a port only from `late = …`. The checker now gives a
    chain-tail OUT port its row type (`TTRP-DSP-001/002/003` are reported), the Postgres emitter refuses an
    absent required column at build time (`TTRP-EMT-006 … (TTRP-DSP-001)`, as `sql-text` does), and a Polars
    island — whose frames have no static columns — stops with `TTRP-DSP-001` before it writes the display file.
    Only an absent `optional` column is NULL-filled.
  - **Fixed:** an omitted optional action-display column typed with a SQL spelling a generated model carries as a
    TTR-M type id (`bigint`, `smallint`, `numeric`, `money`, `time`, …) broke every `sql-text` build with
    `TTRP-EMT-006 … no SQL cast to 'bigint'` though `ttrp check` was clean (DSP-002 waved every unknown type
    through). Every scalar spelling now has a cast code (`SqlCastTypes`, from `ColumnType`); DSP-002 judges the
    real column types (`date` → `bigint` is an error now); **`TTRP-DSP-005` (new, error)** — a schema column no
    engine can produce (`object`, `list`, an unknown type id). An unsized `decimal` NULL fill is now
    `DECIMAL(19, 2)` (it was `DECIMAL(19, 0)`).
  - **Fixed:** the per-source files of one action display had different Arrow schemas, so a host could not
    concatenate them (`pa.concat_tables` → `ArrowInvalid`): a carried column kept its source type while a NULL
    fill took a per-engine default (Polars filled a decimal as `Float64`; a carried int stayed int under a text
    column). **Every projected column — carried or NULL-filled — is now cast to the type the schema column
    declares**, on every engine (`DisplayTypes`): text → `large_string`, integers → `int64`, `decimal(p,s)` →
    `decimal128(p, s)` (unsized: 19, 2), float → `double`, bool, `date32`, `time64[ns]`, datetime/timestamp →
    `timestamp[us, tz=UTC]` — the Postgres island casts the fetched Arrow table to that schema (ADBC returns
    `NUMERIC` as an opaque extension), so Polars and Postgres sources write identical files; a `sql-text`
    statement casts every column (`CAST("c" AS …)`). `ttr-metadata`'s `RowSchemaColumn` carries the structured
    type's `length` / `precision`; manifest `displays[].columns[].type` and a projected
    `islands[].outputs[].columns[].type` report the schema's own spelling (`decimal(12,4)`), no longer the source
    column's (`late.note: text` vs `large.note: string`).

- **`ttrp-cli` · `ttrp-lsp`** — **Fixed:** every bundle recorded `toolchain: org.tatrman:ttrp:0.0.0-dev` in
  `manifest.json` and `<prog>.compile-record.json` — the CLI (`build`, `run`, `conform`, `emit-determinism`,
  `deploy`) and the LSP built bundles with `BundleAssembler`'s default version. The Gradle project version is now
  stamped at build time (a generated `toolchain-version.properties` resource + the jar's `Implementation-Version`)
  and passed to every bundle build; **`ttrp --version`** prints it.

- **`ttr-lexicon` · `ttr-lexicon-compile`** ⚑ **`pred:` forms are EXACT, whole and negatable (LP
  review-103 F1/F12/F17/N5, ruling 1).** A `pred:` form authored `TOKENS` was scored over the QUERY's tokens,
  so the one-word window `názvem` matched *s názvem přesně* on its own and fired `pred:equals` — *customers
  named "Valmy"* became `name = ?`.
  - The stdlib slice (`lexicon-stdlib/predicates/string.lex.yaml`) authors **every** form `EXACT`, and grows:
    en *starting with · start with · begin(s) with · end with · ends/ending/end in · contain · equals*; cs the
    oblique participle cases (`-ícího · -ícímu · -ícím · -ících · -ícími`) of *obsahující / začínající na /
    končící na*; *se rovná · rovnající se*; and a negated counterpart for each where natural.
  - ⚠ **The closed `pred:` set grows by three** (D1): `pred:not_starts_with`, `pred:not_ends_with`,
    `pred:not_equals` (RG-LEX-030, the JSON schema). A consumer that does not render them refuses them, as
    for any unknown ref — kantheon and ttr-server must ship their half before an estate rebuilds its archive
    with this toolchain.
  - **`RG-LEX-032`** (new, error): a `pred:` form wider than `LexiconValidator.MAX_PREDICATE_FORM_TOKENS`
    (= 3, public — the resolver sizes its trigger windows from it). **`RG-LEX-031`** also refuses a phrase
    made of function words only (`with the`, `s na`); `not` (en) and `ne` (cs) join both stop-word twins
    (the lexicon guard and `ttr-metadata`'s keyword search).
  - The stories about who lowers a predicate now agree: the consumer (kantheon's fast-path renderer,
    `LIKE ? || '%'`), not the translator or the resolver.

- **`ttr-semantics` · `ttr-parser` · `ttr-writer` · `ttr-lexicon-compile`** ⚑ **`semantics { code_pattern: }`,
  and `TargetFacts.codeFormat` is always a regex (LP review-103 F6/F7, ruling 3, D4).** The compiler copied
  the code attribute's period `code_format:` — a date MASK such as `yyyyMM` — into a field the resolver
  compiles as a regex, so no period code was ever recognised, and letter-only codes (TPC-DS business keys)
  could not be declared at all.
  - The entity/table mention facet gains `code_pattern: "<Java regex>"`, legal only beside `code:`, compiled
    at analysis time. New **`TTR-SEM-219` `SemBadCodePattern`** (error): does not compile, empty, or no
    `code:`. `ResolvedEntitySemantics.codePattern` (defaulted, last); `Vocabulary.ALL_ENTITY_KEYS` gains
    `code_pattern` (no vocabulary-version bump — no proto enum moves); the TS twin, the lint rule
    `semantics-bad-code-pattern` and the writer follow. Grammar, parsers and conformance goldens unchanged.
  - `TargetFacts.codeFormat` = the declared `code_pattern`, else the period mask translated (`yyyyMM` →
    `^\d{6}$`), else null — never a raw mask. No archive-schema change: every reader already treated the
    field as a regex.

- **`ttr-lexicon-compile` · `ttr-semantics`** **legacy `nameAttribute:` / `codeAttribute:` reach the
  quoted-literal facet (LP review-103 F16).** An entity still on the legacy properties compiled to
  `nameRef = null`, so every quoted literal on it was refused as headless. The compiler now falls back to
  them where the semantics block names no `name:` / `code:` (a path qualified to another entity is not
  taken), and `TTR-SEM-218` says that quoting reads the column from the semantics block and the legacy
  property only as a fallback.

- **`ttr-metadata` · `ttr-lexicon` · `ttr-lexicon-compile`** ⚑ **member vocabularies (MV-T0) —
  `SearchHints.indexed` + `matchMethod` are two facts, and the compiled archive (`ttr-lexicon-compiled/v5`)
  knows every indexed attribute.** Before this, one bit — `SearchHints.fuzzy` — answered "is this carrier
  indexed?" under the name of "is it matched partially?", so `search { searchable method: EXACT }` had no
  member vocabulary at all.
  - **`SearchHints.indexed`** (new, in the constructor position `fuzzy` held): an authored `method:` of any
    kind — `EXACT` included — or the deprecated `fuzzy: true`. A bare `searchable` stays a hint. Derived at
    the one boundary (`toSearchHints`); `matchMethod` carries the method verbatim, and the deprecated
    `fuzzy: true` as the `TYPOS(1)` grammar 0.12 maps it to.
  - ⚠ **Source break, deliberate:** `SearchHints.fuzzy` is now a `@Deprecated` computed property
    `= MatchMethods.isPartial(matchMethod)`, not a constructor parameter, so `SearchHints(fuzzy = …)` /
    `.copy(fuzzy = …)` no longer compile — a producer must say which fact it means (`indexed`, `matchMethod`).
    Readers of `.fuzzy` compile with a warning and read the pre-MV value for every carrier that does not
    author both a method and `fuzzy`. `SearchHints.methodIsFuzzy` → `MatchMethods.isPartial` (deprecated
    forwarder kept).
  - `ModelToDefinitions` writes the method whenever there is one (`method: EXACT` for an indexed carrier
    with none) and never writes `fuzzy: true` back; an authored `fuzzy: false` is kept (it has no lossless
    replacement).
  - `MetadataQuery.ObjectFilter.indexedOnly` (new); `fuzzyOnly` is its alias. ⚠ `method: EXACT` carriers
    are now listed.
  - `Model.memberVocabularyCarriers()` (new) — the one definition of "has a member vocabulary": indexed
    attributes, plus indexed columns that do not back an indexed attribute.
  - **Archive v5:** `TargetFacts.memberVocabulary` (defaulted; additive in both directions — a v4 reader
    ignores it, a v4 archive decodes with `false`), and `targets` gains an entry for every member-vocabulary
    carrier whether or not it has lexicon terms (`objectKind = attribute`, `ownerRef` = its entity/table, no
    reach of its own). `entries` — and so `contentHash` — are unchanged.

- **`ttr-translator`** ⚑ **T-SQL string→datetime operand coercion (hosted test estate, 2026-09-21) — `DATEDIFF(day,
  '19000101', …)` / `DATEADD(day, 7, '2026-09-14')` validate.** The LLM lane's canonical "previous calendar
  week" idiom (`DATEADD(day, -7, DATEADD(day, (DATEDIFF(day, '19000101', CAST(GETDATE() AS date)) / 7) * 7,
  '19000101'))`) died at `ParseToRelNode` with `Cannot apply 'DATEDIFF' to arguments of type 'DATEDIFF(<INTERVAL
  DAY>, <CHAR(8)>, <DATE>)'`: our `DATEDIFF` (TF-P1.S1) and Calcite's `DATEADD` declare their operands as the
  `DATETIME` family, and Calcite's `TypeCoercionImpl` coerces a character operand only into `DATE`/`TIME`/
  `TIMESTAMP` — for `DATETIME` it inserted no cast at all, so an ISO literal failed just the same. New
  `framework/TsqlTypeCoercion` (bound through `SqlValidator.Config.withTypeCoercionFactory`): a character
  operand expected as `DATETIME` is cast to `TIMESTAMP` (what SQL Server's implicit conversion yields too),
  and T-SQL's unseparated `'YYYYMMDD'` literal is rewritten to `'YYYY-MM-DD'` first — Calcite's date parser
  reads only the dashed form, and the decode-side constant fold turns the cast into a typed TIMESTAMP
  literal (`'1900-01-01 00:00:00'` on the MSSQL unparse). A `datetime` column operand still gets no implicit
  cast; an integer anchor (`DATEDIFF(wk, 0, …)`) is still rejected; binary comparisons are untouched.
  `TsqlTypeCoercionSpec` runs the service path (parse → wire → decode → unparse).

- **`ttr-translator`** ⚑ **regression fix (MJ follow-up, hosted test estate, 2026-09-21) — `JoinerPhysical` sees the
  `TableScan` under MAP_TO_PHYSICAL's alias-at-boundary `Project` again.** 0.11.1 narrowed a join side's
  scan search to `Join`/`Filter` (so a derived table's hidden column could not become a bare-name ref that
  dies at decode) — but MAP_TO_PHYSICAL itself wraps a **query-backed** entity's body in a `Project`
  (`call_center := cs_call_center_sk`), and every `*__filter` entity on that estate is query-backed.
  The FK fallback that had conditioned a bare entity `JOIN` since v1.0 silently stopped and the
  join ran as a Cartesian product. A `Project` is now descended as a **name map** on the scan (`ScanRef`):
  only its bare column-ref expressions expose a name, the FK column is mapped through every projection up
  to the join, and an FK whose column no projection exposes is dropped from the candidates (a
  `JOIN_NO_RELATION` warning, never a decode-time `field not found`). `JoinerPhysicalSpec` (nested alias
  projects, unexposed column, computed expression) and `ModelJoinSpec` on `HartlandJoinModel.handleQueryBacked()`
  — the served-estate shape: query-backed entity, FKs derived from the relations, and no relations served — pin it.

- **`ttr-translator`** ⚑ **model joins (MJ, → `translator/v0.12.0`) — bare and chained `JOIN`s in the ER
  lane are conditioned from the model's declared relations.** `FROM sale JOIN shopper JOIN household
  JOIN product` — the way the LLM lane writes it — used to die at Calcite validation with
  `INNER, LEFT, RIGHT, FULL, or ASOF join requires a condition`; it now translates with the three `ON`s the
  E-R model implies (`s ↔ sh`, `sh ↔ h`, `s ↔ p`) and zero warnings. Two carriers on one policy:
  - **`codec/sql/ModelJoinRewriter`** (new, pre-validation `SqlShuttle`, ER catalog only): every
    `INNER`/`LEFT`/`RIGHT`/`FULL` join without `ON`/`USING` (not `NATURAL`) gets
    `<alias>.<attr> = <alias>.<attr>` from the model — join type preserved, SQL aliases used, `AND` over
    every pair of a composite relation. Each join in a chain is decided against the **whole** entity set
    of its other side, so `shopper → household` is found for the third entity, not `sale
    → household`. Anything unresolvable gets `ON TRUE` and falls through to the wire carrier, which reports
    it. Explicit `ON`/`USING`, `NATURAL`, the comma list and `CROSS JOIN` are untouched. `explain` gains
    the stage `model_joins` (the rewritten statement, or `(no bare joins)`).
  - **`joiner/JoinPolicy`** (new) — the single decision: candidates `(l, r, rel)` over both sides; exactly
    one → resolved; none → `NoRelation`; two or more → `AmbiguousRelations` (no proximity tie-break); an
    entity occurring twice across the join (a self-join, or two aliases a candidate names) → ambiguous with
    `repeated` — a repeated alias that already has its `ON` does not block the *next* join (contracts §2
    C-1, review-097 R1); all pairs oriented to the sides. Path inference through bridge entities is deliberately *not* built (gated v2).
  - **`JoinerLogical` / `JoinerPhysical`** on the same rule: whole-side matching (the comma-form chain
    `FROM a, b, c` now resolves too), `and(eq, eq)` for composite relations / multi-column FKs, and a
    **key-name collision guard** — a bare `$L`/`$R` ref resolves to the *first* holder of a name, so a join
    whose key exists on two entities of one side stays unconditioned with the new
    `JoinerWarning.KeyNameCollision` instead of silently mis-joining. ⚠ **Behaviour changes:** (1) a side's
    entity/table set descends `Join` and `Filter` only — a `Project`/`Aggregate`/`Subquery` under a join side
    is no longer looked into (it could produce a bare-name ref to a column a derived table does not expose
    and fail at decode); such a join stays unconditioned and is reported as `JOIN_NO_RELATION` naming
    "a derived table" for that side (review-097 R2) — never a silent Cartesian product. (2) `JoinerLogical` used only the FIRST
    pair of a composite relation. (3) `JoinerPhysical` skipped multi-column FKs (`NoRelation`); they are now
    ANDed.
  - **Warnings ride on the result:** `ParseResult.Success.warnings` / `TranslateResult.Success.warnings`
    (`List<JoinerWarning>`, defaulted — source-compatible), reconciled to **one verdict per join** across
    the two stages (`JoinerWarnings.merge`: a join the physical carrier conditioned drops the logical
    carrier's stale warning; a join both warned on keeps the entity-level one). New
    **`joiner/JoinerMessages`** renders `code` / `severity` / `text`: `JOIN_NO_RELATION`,
    `JOIN_AMBIGUOUS_RELATIONS`, `JOIN_RELATION_WITHOUT_PAIRS` (INFO), `JOIN_KEY_NAME_COLLISION` — the names
    Golem already demotes on; the KDoc names `join_unresolved_cartesian` / `join_ambiguous_multiple_relations`
    / `join_relation_without_pairs` are gone. ⚠ `JoinerWarning` gained `KeyNameCollision` (exhaustive `when`s
    need a branch); `NoRelation` / `AmbiguousRelations` carry `leftEntities` / `rightEntities` (`sideA` /
    `sideB` are their first members); `AmbiguousRelations.repeated`. `JoinerLogical.RelationMatcher` and
    `findFirstScanPublic` are removed. `ParseResult.{Success,Failure}.modelJoinsSql` (debug, defaulted).
  Fixture `HartlandJoinModel` (test-fixtures) + `ModelJoinSpec` (H1–H12 of the MJ plan), `ModelJoinRewriterSpec`,
  `JoinPolicySpec`, `JoinerMessagesSpec`, and the extended `JoinerLogicalSpec` / `JoinerPhysicalSpec` pin it;
  every pre-MJ golden (incl. the comma-form plan bytes) is unchanged. Design and decisions:
  `project/tatrman/features/ttr-translator/model-joins/`.

- **`ttr-translator`** ⚑ **behaviour fix — joins over renamed keys, and `datetime_value` read
  and written as ISO-8601.** Three defects that meet on the first entity join to reach execution
  on a model whose join keys are renamed between the ER and DB layers:
  - **`JoinerPhysical` is alias-aware.** MAP_TO_PHYSICAL aliases each renamed column back to its
    attribute name (alias-at-boundary), so above the scan only the alias exists — but the
    FK-based join condition named the physical columns and failed at unparse with
    `field [d_date_sk] not found; input fields are: [sk, …]`. Each operand now resolves through its
    own side's scan: the alias when that scan aliases the column, the column name otherwise. Models
    whose attribute names equal their column names produce the same plans as before.
  - **`JoinerLogical` no longer throws on a relation with no join pairs** (one bound only to its FK,
    with no `join:` list): it leaves the join for `JoinerPhysical` to condition from that FK and
    records **`JoinerWarning.RelationWithoutJoinPairs`** (wire code `join_relation_without_pairs`).
    ⚠ New member of a sealed interface — an exhaustive `when` over `JoinerWarning` needs a branch.
  - **`Literal.datetime_value` honours plan.proto's ISO-8601 in both directions.** Encode wrote
    Calcite's `value2` — epoch milliseconds for a TIMESTAMP (`"1735689600000"`); decode built a
    CHARACTER literal, so a date bound was compared to a date column as a string. A TIMESTAMP now
    encodes as an ISO instant (`2025-01-01T00:00:00Z`), a DATE as `2025-01-01`, a TIME as `12:30:00`;
    decode builds a typed TIMESTAMP / DATE / TIME literal (an offset is normalised to UTC) and rejects
    a value that is not ISO-8601 instead of degrading it to text. ⚠ Known gap, unchanged: a
    `datetime_value` in a **VALUES row** still decodes as text — `RelBuilder.values` routes cells
    through `RelBuilder.literal(Object)`, which does not accept Calcite's temporal types.
  `JoinerPhysicalSpec`, `JoinerLogicalSpec`, `DatetimeLiteralSpec` and `RenamedKeyJoinSpec` (the
  two-pass TransDSL → REL_NODE → SQL pipeline, asserting the unparsed join and bounds) pin them.

- **`ttr-translator`** ⚑ **behaviour fix — `EXTRACT` lowers to `DATEPART` on SQL Server.**
  `EXTRACT(<unit> FROM <datetime>)` reached the engine verbatim (Calcite's stock MSSQL
  dialect has no unparse rule for it) and died with error 195 `'EXTRACT' is not a
  recognized built-in function name`. Every date-part route lands on that node — the
  validator rewrites `YEAR(x)`/`MONTH(x)` to `EXTRACT`, the MD dot-path viaCalc lowering
  emits it, a free-SQL planner writes it as the portable form — so year/month grouping on
  any MSSQL estate failed. `MssqlSqlDialectWithFloatCast` now renders
  `DATEPART(<part>, <datetime>)` for both unit shapes (the validator's `TimeUnitRange`
  flag and the wire's `TimeUnit` flag); `DOY`/`DOW` map to `DAYOFYEAR`/`WEEKDAY`; a unit
  SQL Server cannot express (EPOCH, DECADE, …) fails at translate time with a clear
  message. Postgres/DuckDB are untouched. `ExtractLoweringSpec` pins it.

- **MH T1 + T3-data — the collision report, and the E-R reach in the archive
  (mention homonymy).** One word claimed by two refs (hartland's `prodejna`: the store
  *dimension*'s label and the Stores-*channel* alias pinned to the sales fact) is now
  reported at authoring time and described in the artifact.
  - **`ttr-lexicon`**: `TermNormalizer.fold` — a **second** normalization beside
    `normalize`, stripping combining marks. It is the resolver's *anchor index* key, so
    it is the only key that answers "would these two declarations meet at runtime?";
    `normalize` keeps diacritics and stays the merge key. `Reach(factRef, mandatory)` and
    `TargetFacts.reachedFrom` are new, and the archive label moves to
    **`ttr-lexicon-compiled/v3`**. Both fields are defaulted, so a v2 archive decodes
    unchanged and a v3 archive read by an MS-era reader simply ignores the field;
    `contentHash` is untouched (entry table only).
  - **`ttr-lexicon-compile`**: build warning **`RG-LEXC-004`** — a DECLARED row folds
    onto another target's row. Never fatal (a declared homonym can be deliberate) and
    never archive content. `targets[ref].reachedFrom` is derived from `def relation`:
    every fact whose `to:` is this ref, with `mandatory = cardinality.to`'s lower bound
    ≥ 1. Members and attributes carry none; a relation to a ref outside the model is
    skipped silently.
  - **`ttr-metadata`** ⚑ **behaviour fix**: a relation's authored `cardinality:` now
    reaches `Relation.cardinality`. It was hardcoded to `Cardinality(0, -1, 0, -1)` in
    the file loader, so every relation on every loaded model claimed both sides were
    optional. Nothing in this repo read the field, which is why it went unnoticed;
    `reachedFrom.mandatory` is its first consumer. Bounds parse as `1` · `0..1` ·
    `1..*` · `0..*` · `*` · `N`, with `-1` for unbounded (the previous default), and
    anything unrecognised degrades to `0..*`.
  - **`@tatrman/lint`** (TS twin): project-scoped rule
    `lexicon-form-collides-with-name` / `ttr/lexicon-form-collides-with-name`, warning
    by default, suppressed per term with the existing
    `// ttr-disable-next-line`. One fold, three implementations, one parity table
    (`packages/semantics/src/lexicon/fold-parity.json`). `lintDocument` no longer calls
    a directive naming a *project*-scoped rule unused — only `lintProject` can know.
  Detail: `project/server/features/mention-homonymy/` (design → contracts §1–§4).

- **Grammar `0.13` (additive) — localised `description:` (NLS-P10, ⚑GXP-D7).**
  `description:` accepts the localised map form (`{ en: "…", cs: "…" }`) everywhere it
  accepted a string, reusing the `localizedString` rule `displayLabel` already uses. No
  new token, no wire change: `meta.v1.ObjectDescriptor.description` stays a single
  `string` and Veles selects the locale server-side (D7 chain: requested → plain → `en`
  → first by language code → `""`). Every AST/model layer gains a sibling carrier
  beside the existing one — parser `Definition.descriptionLocalized`, metadata
  `ModelObject.descriptionLocalized` — and **every reader of `description` is
  unaffected**: the two forms are mutually exclusive and nothing folds a map.
  ⚑ **Construct these types by keyword, not by position.** The new parameter is
  declared immediately after `description` (Kotlin `Definition`/`ModelObject`
  implementors, `AreaRecord`, `ModelDescriptor`, `EngineDef`/`ExecutorDef`/
  `StorageDef`; Python's `description_localized` on the `Definition` base), so a
  positional call that passed `tags` fourth no longer compiles. The break is loud —
  `LocalizedStringValue` is not a `List<String>` — never silent, and every in-repo
  positional call site was migrated with the change. `ttr-writer` round-trips
  whichever form the author wrote. Two new lint
  codes (`ttr/localized-description-empty`,
  `ttr/localized-description-missing-locale`) cover the maps that serve nobody. The
  conformance dump gains a present-only `descriptionLocalized`. Consumers re-cut at
  `0.13.0` per the unified version policy; detail in
  [`packages/grammar/CHANGELOG.md`](packages/grammar/CHANGELOG.md).

- **Grammar `0.12` (additive) — the `searchable method:` match-method attribute
  (RV-P1.5, RV-31/RV-32).** `searchable` is the lexicon inclusion marker, so its
  boolean is now optional, and an optional `method: EXACT | TYPOS(n) | TOKENS`
  rides it. `fuzzy` still parses but is **deprecated**: the semantics layer maps
  it (`true` → `TYPOS(1)`, `false` → `EXACT`) and emits
  `ttr/search-fuzzy-deprecated`; `ttr/unknown-match-method` and
  `ttr/invalid-match-method-argument` validate the new attribute. All three codes
  are emitted alike by the TS, Kotlin and Python targets. `SearchHintsValue`
  gains `method` + `fuzzyAuthored` (**appended**, so positional construction stays
  source-compatible), and the conformance dump schema gains a `search.method`
  string. Consumers re-cut at `0.12.0` per the unified version policy; migration
  table in [`packages/grammar/CHANGELOG.md`](packages/grammar/CHANGELOG.md).
  One behaviour delta: a bare `searchable: true` with no `fuzzy` used to match
  exactly and now takes the RV-32 default `TYPOS(1)`.
- **Patch `0.8.1` (qname-redesign fix).** `classifyReference` / the resolver's
  cross-schema fall-back now strips the db schema handle when it follows the
  package + model (`pkg.db.dbo.Table.Col`), not only in the model-less
  `dbo.Name` form — so a fully-qualified cross-package db column/table reference
  resolves again under the v4.0 uniform keys. Mirrored in Kotlin + Python.
- **BREAKING — grammar 4.0 (qname redesign), published as `0.8.0`.** Address
  keywords are renamed so each names one concept: `def model <id>` →
  `def project <id>`; the file directive `schema <code> [namespace <id>]` →
  `model <code> [schema <id>]`; and `graph … schema <code>` → `graph … model
  <code>`. Canonical keys become uniform and package-first —
  `<package>.<model>.<schema?>.<kind>.<name>` — with the schema slot **db-only**
  (D6), `query`/`drillMap` folded into the `db` model (D14), and stock cnc
  de-doubled to `cnc.role.<name>` (D15). New `DiagnosticCode`s
  `ttr/schema-name-collision`, `ttr/unknown-package-schema`,
  `ttr/schema-on-logical-model`, `ttr/require-qualified-refs`. New public
  semantics API `buildCanonicalKey` / `modelForKind` / `namespaceForKind` /
  `kindOf` / `MODEL_CODES`. The conformance dump schema (§5) changes (every
  symbol key gains its kind segment), so this is a major grammar bump shipped as
  a breaking minor pre-1.0. Migrate content with `modeler migrate-qnames`. See
  `docs/features/qname-redesign/`.
- **Grammar 3.1 (additive — MD multidimensional model).** New `md` schema code
  and six logical `def` kinds — `domain` (re-added), `dimension`, `map` (now a
  real kind), `hierarchy`, `measure`, `cubelet` — plus four binding kinds under
  `schema binding`: `md2db_cubelet`, `md2db_domain`, `md2db_map`,
  `md2er_cubelet`. New `DOTDOT` (`..`) range token and MD body keywords; the
  shared `attribute` body gains optional `domain:`/`aggregation:` (per-schema
  validity is semantic). **Every new keyword is in `idPart`**, so no existing 3.0
  file changes meaning — this is additive. New data-only package
  `@tatrman/md-catalog` ships the v1 Time calc-map catalog (`MD_CALC_CATALOG`,
  `MD_CATALOG_VERSION` — the cross-repo sync key). Editor semantics: the full
  `md/*` diagnostic set (resolution, per-kind validators, calc-catalog
  type-checks, leaf/grain + hierarchy inference, cubelet + binding completeness)
  and LSP hover/definition/completion for MD symbols. See `docs/features/md/` and
  `docs/manual/en/15-md-model.md`. Publishing 3.1 (Maven/PyPI) and Kotlin/Python
  conformance are gated on the 3.0 release shipping first.
- **BREAKING — grammar 3.0 (MD Phase 0 legacy renames).** `schema map` →
  `schema binding`; inline `mapping:` → `binding:` (diagnostic
  `ttr/duplicate-mapping` → `ttr/duplicate-binding`); the `.ttrd` `domain` block
  is removed in favour of a plain `def area` definition; model files use the
  `.ttrm` extension. Consumers must bump the published `ttr-parser`
  (Maven/PyPI) and migrate their models (`modeler phase0`). See
  [`packages/grammar/CHANGELOG.md`](packages/grammar/CHANGELOG.md) → 3.0 for the
  full list and migration steps.
- **Fix — plain triple-strings that look like a tagged block no longer break
  parsing.** A `"""…"""` whose first line is a bare ASCII word + newline (e.g.
  `cs: """Ne␊1 = Ano"""` in a `description`/`valueLabels`) lexes as
  `TAGGED_BLOCK_LITERAL` (that token wins over `TRIPLE_STRING_LITERAL`). The
  0.5.0 grammar only accepted that token under `sourceText`/`definitionSql`, so
  it became a **parse error everywhere else** — and because the Kotlin parser
  empties a file's definitions on any error, downstream cross-package references
  then failed too. `stringLiteralForm` now also accepts `TAGGED_BLOCK_LITERAL`
  and reads it as a plain triple-string (tag word kept as text); only
  `embeddedBlock` peels the tag. Fixes ai-platform's `ModelTtrLoadSpec`
  (49 reconcile errors → 0). Regression fixture `53-tagged-like-plain-string`.

- **Grammar — `primaryKey` accepts bare column ids.** In addition to the legacy
  quoted-string list (`primaryKey: ["IDSTRED"]`), a table's `primaryKey` now
  accepts bare identifiers — a single id (`primaryKey: IDSTRED`) or a bare-id
  list (`primaryKey: [ID, KOD]`). All forms collapse to the same column-name
  `List<String>` in the AST, so this is **additive and backward-compatible** for
  `org.tatrman:ttr-parser` (no consumer changes required). The TS formatter
  re-emits the bare form; the Kotlin `ttr-writer` still emits the quoted form
  (both are valid and round-trip). `TTR.g4` change → not yet synced to the
  ai-platform vendored copy.

## 0.5.0 — unreleased

Phase 1 of the embedded-SQL feature (`docs/features/embedded-sql/`): the parser
now recognises a **tagged triple-string carrier** (`"""<tag>␊…"""`) for the
`sourceText` / `definitionSql` properties and exposes the embedded foreign
language structurally. Minor (additive) per `PUBLISHING.md`, but **source-breaking
for exhaustive `when` consumers** (see below).

- **`org.tatrman:ttr-parser:0.5.0`** — adds the top-level
  `PropertyValue.TaggedBlockValue` variant (`tag`, `language`, `dialect`,
  `value`, `tagSource`, `valueSource`, `indentWidth`, `source`) and the
  `LanguageKind` typealias. The walker tag-peels `"""<tag>␊…"""`, dedents
  (shared `Dedent` contract), strips one trailing newline, and resolves the tag
  via a `TAG_REGISTRY` (mirrors the TS table) into `language`/`dialect`.
  `QueryDef` / `ViewDef` gain `sourceTextBlock` / `definitionSqlBlock` carrying
  the structured value; the existing `sourceText` / `definitionSql: String?`
  are retained (= the extracted text), so **text-only consumers are unaffected**.
  Three new `DiagnosticCode`s (`UnknownLanguageTag`, `LanguageTagMismatch`,
  `DeprecatedLanguageProperty`); `language:` on `query` is now inferred from the
  tag and **soft-deprecated**. **Breaking:** any exhaustive `when (v:
  PropertyValue)` must add a `TaggedBlockValue` branch (the compiler flags it).
- **`org.tatrman:ttr-writer:0.5.0`** — `TtrRenderer` renders `TaggedBlockValue`
  back to `"""<tag>␊<value>␊"""` (round-trip guarantee against the parser,
  modulo `SourceLocation`); renders queries/views from the structured block when
  present. Untagged triple-strings render unchanged.
- `ttr-semantics` re-cut at `0.5.0` for the `kotlin/v0.5.0` bundle tag (no
  behavioural change; the embedded SQL semantics land in Phase 3).

Conformance: 11 new fixtures (`tests/conformance/fixtures/41–51`) lock the
value-extraction contract (DESIGN §4 golden cases C1–C11) byte-for-byte across
the TS and Kotlin parsers; a tagged `sourceText`/`definitionSql` now serialises
to `{ kind, tag, language, dialect, value }` in both dumpers.

## 0.4.0 — unreleased

The next published bundle. Minor (additive) per `PUBLISHING.md`.

- **`org.tatrman:ttr-writer:0.4.0`** — `TtrRenderer` now renders the v2.1 inline
  `mapping:` property on entity / attribute / relation defs (additive — the
  parser model + walker already populated these fields; only rendering was
  missing). Both surface forms emit: bare-id (`mapping: i_category_id`,
  `mapping: db.dbo.fk_item_category`) and block (`mapping: { target: …,
  columns: { … } }` on entities, `{ target: … }` on attributes, `{ fk: … }` on
  relations). Each `columns:` entry is a short bare-id (`attr: COL`) when the
  target is a plain column, else the object form. Round-trip is a fixed point on
  `samples/2.1/er.ttr`. The standalone `def er2db_*` renderers are unchanged.
  Unblocks the ai-platform legacy-YAML→TTR converter's inline-mapping output.
- **`org.tatrman:ttr-semantics:0.4.0`** — first published bundle to carry the
  **kind-derived schema/namespace defaults** (the `0.3.0 — unreleased` entry
  below). That work postdates the tagged `kotlin/v0.3.0` (which stops at
  `SymbolEntry.namespace`), so it first reaches consumers in `0.4.0`. ai-platform
  bumps `tatrman-modeler` to `0.4.0` to consume both of the above.
- `ttr-parser` re-cut at `0.4.0` for the `kotlin/v0.4.0` bundle tag (no
  behavioural change).

## 0.3.0 — unreleased

Delivers the modeler-side half of the resolver-consolidation follow-up (the
deferred part of grammar-master Phase 2.8): exposes the file namespace on every
symbol so ai-platform's downstream proto adapter can build its
`QualifiedName` triple without re-parsing the qname string.

- **`org.tatrman:ttr-semantics:0.3.0`** — `SymbolEntry` gains a `namespace:
  String` field, populated in `DocumentSymbols` from the file's declared
  namespace (`""` when none is declared — **not** the `nsOrKind` qname
  fallback). Purely additive: the resolver algorithm, qname construction, and
  stock handling are unchanged, so both conformance harnesses are unaffected.
- `ttr-parser` / `ttr-writer` re-cut at `0.3.0` for the `kotlin/v0.3.0` bundle
  tag (no behavioural change).

Also in `ttr-semantics:0.3.0`: **schema/namespace are now optional with defaults
derived from the object kind** (namespace already fell back to the kind; the
schema now does too). When a file has **no `schema` directive**, each
definition's qname uses the default schema for its kind — `entity`/`attribute`/
`relation` → `er`, the `db`-family → `db`, `er2db_*` → `map`, `role`/`er2cnc_role`
→ `cnc`, `query`/`drill_map` → `query` (`defaultSchemaForKind`). An explicit
`schema` directive still wins for the whole file. **No grammar change — no
grammar-version bump** (both `packageDecl` and `schemaDirective` were already
optional in `TTR.g4`; only schema-less resolution changed). TS and Kotlin emit
identical qname + diagnostic sets, locked in by new schema-less conformance
fixtures (`tests/conformance/fixtures/35–40`).

Consuming `0.3.0`, ai-platform completed the **resolver consolidation**: its
hand-maintained `ReferenceResolver`/`SymbolTable` are deleted and
`ReferenceResolutionPass` now resolves through a thin adapter over
`org.tatrman.ttr.semantics.{SymbolTable, Resolver}` (proven equivalent by a
differential parity harness). This closes the deferred half of grammar-master
Phase 2.8 — a future grammar/version bump now reaches ai-platform as an
`org.tatrman:*` version-ref change with no hand-written semantics edits
(rehearsed). See [`docs/grammar-master/resolver-consolidation/`](docs/grammar-master/resolver-consolidation/).

## 0.2.1 — 2026-06-09

Reconciles the bundled stock CNC vocabulary (`StockLoader` /
`builtin/cnc-stock-roles.ttr`) with ai-platform's canonical content ahead of the
ai-platform stock-source switch: each `def role` now carries a localized
`label { cs, en }` and ai-platform's descriptions (tags dropped). Names are
unchanged, so resolution and the conformance harness are unaffected. This makes
the published artifact a true single source of truth for stock roles — including
their display labels — so ai-platform's `BuiltinStockSource` can delegate to
`StockLoader.load()` without losing data.

## 0.2.0 — 2026-06-09

Phase 2 of grammar-master. Adds the semantics artifact; replaces ai-platform's
hand-rolled resolver / symbol-table / stock-loader equivalent.

- **`org.tatrman:ttr-semantics:0.2.0`** — symbol table, six-step reference
  resolver, package inference + dependency graph (Tarjan cycle detection),
  per-kind + cross-reference `Validator`, and the bundled stock CNC vocabulary
  (`StockLoader`, `builtin/cnc-stock-roles.ttr`). Faithful Kotlin port of
  `packages/semantics/src/`. Depends on `org.tatrman:ttr-parser` (api).
- `ttr-parser` / `ttr-writer` re-cut at `0.2.0` for the `kotlin/v*` bundle tag
  (no behavioural change since `0.1.0`).

Conformance: a second harness (`SemanticsConformanceSpec` / `dump-sem` /
`diff-sem`) verifies the Kotlin resolver + validator against the TypeScript
semantics layer byte-for-byte (resolved-qname + diagnostic-code sets) across
the shared fixtures.

## 0.1.0 — 2026-06-03

Phase 1 of grammar-master. First published release of the modeler-owned Kotlin
parser stack, generated from the canonical `packages/grammar/src/TTR.g4` (v2.2).

- **`org.tatrman:ttr-parser:0.1.0`** — ANTLR-generated parser + typed AST
  (`TtrLoader`, `ParseResult`, the `Definition` hierarchy, `PropertyValue`,
  `SourceLocation`, `DiagnosticCode`, `Dedent`). Depends only on
  `org.antlr:antlr4-runtime` + `org.slf4j:slf4j-api`.
- **`org.tatrman:ttr-writer:0.1.0`** — deterministic AST → TTR-source renderer
  (`TtrRenderer`) with a round-trip guarantee against the parser. Depends on
  `org.tatrman:ttr-parser`.

Conformance: the Kotlin parser is verified byte-for-byte against the TypeScript
parser across the shared fixture set (`conformance.yml`).
