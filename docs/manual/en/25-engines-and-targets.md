# 25 — Engines and targets

A container of a program names the engine it runs on, `target <engine>`. The world that the program uses says what that
engine is: a database, or `type: polars`.

```
container review(in o, out found) target pl """sql
SELECT o.status, COUNT(*) AS n FROM o GROUP BY o.status ORDER BY n DESC
"""
```

**A database runs an SQL text as it is written.** It can say all that TTR-SQL reads. A TTR-pandas text is no SQL, so the build
refuses it for a database (`TTRP-EMT-006`).

**For Polars a script is made from the text.** Either the script gives the columns and rows that a database gives, or the program is
refused, with the place and what to write instead. The list [below](#where-two-engines-differ) has the exceptions. Where databases differ
among themselves, the script goes one way.

**A script needs Polars 2.0.0 or newer,** `pip install 'polars>=2.0.0'`. On an older one it ends with a sentence that says so, before it reads
anything: there two decimals with different digits could give an empty value without an error. The scripts are tried with 2.0.0 and 2.2.0. An SQL
text on PostgreSQL that hands a `numeric` column to Polars needs `adbc-driver-postgresql` 1.13.0 or newer.

**A container on PostgreSQL that loads a CSV needs Polars 2.0.0 or newer too:** its script reads the file with it, and asks for the version before it
connects. A container on PostgreSQL that reads tables alone needs no Polars.

## What a program on Polars cannot say

The check refuses these, in SQL and, where it has the form, in TTR-pandas:

| Form | Write instead |
|---|---|
| `GROUP BY a + b`, `GROUP BY 1` | give the value a name in a `WITH`, and group by the name |
| `ORDER BY a + b`, `ORDER BY 1` | give it a name in the `SELECT`, and sort by the name |
| `ORDER BY` a column that is not selected | select it too |
| `NULLS FIRST` | `CASE WHEN n IS NULL THEN 0 ELSE 1 END AS k` in the `SELECT`, and `ORDER BY k, n` |
| `OFFSET` | `LIMIT` alone |
| two result columns of one name | a name for each, `AS` |
| an argument that a TTR-pandas method does not read, as `.select(n: a + b)`; a recipe is refused for it too | the method that reads it, `.calc(n: a + b)` |
| a table by its full name in the brackets of a step, `join(right: erp.orders, …)`; a program on a database is refused for it too | `join(right: load(erp.orders), …)` |
| a table before the arrow of a `union` and in its brackets, `orders -> union(orders, late)` | `orders -> union(late)`, or `union(orders, late)` |
| another left table in the brackets of a `join` after an arrow, `orders -> join(left: late, right: lines, …)`; on a database and in a recipe too | `orders -> join(right: lines, …)`, or `join(left: late, right: lines, …)` |
| a `load` after an arrow, `orders -> load(erp.lines)`; on a database and in a recipe too | begin a chain with the `load` |
| an argument that a step does not read, `filter(a > 1, b > 2)` or `join(right: lines, how: left, …)`; on a database and in a recipe too | `filter(a > 1 and b > 2)`, `join(right: lines, kind: left, …)` |

On a database and in a recipe the check refuses a `union`, an `intersect` and an `except` of the steps, with `TTRP-CAP-006`. In a program on a
database write them in SQL.

The build refuses these:

| Form | Write instead |
|---|---|
| `IN (SELECT …)` beside another condition, after a join, or on a table with its full name, `FROM erp.orders` | the rest in a `WITH t`, and `FROM t WHERE x IN (SELECT …)` |
| `IN (SELECT …)` with an expression on one of its sides | a name for the value in a `WITH` |
| `EXISTS`, `NOT EXISTS` | `join(right: …, kind: semi, on: …)` in the flow form, or `kind: anti` |
| `INTERSECT`, `EXCEPT` | the same two joins and a `DISTINCT`; an empty value finds no partner in a join |
| a join on `<`, on `OR`, on an expression, or with a condition beside its keys | the keys in the `ON`, the rest in the `WHERE` of an inner join |
| a join without a condition, a `CROSS JOIN` with an `ON` | a `JOIN` with its `ON`; for every row with every row `join(right: …, kind: cross)` in the flow form, or `type: cross` in TTR-pandas. TTR-SQL has no join without an `ON` |
| `HAVING COUNT(*) > 1` | give the count a name in the `SELECT`, and `HAVING n > 1` |
| two values without a name that would have the same one, as `SELECT SUM(a), SUM(b)` | a name for each, `AS` |
| a `SELECT` without a `FROM`, `VALUES` | read a table, or run the text on a database |
| `ROUND(x, n)` with `n` from a column or below zero | a number from 0 upwards |
| a function that a script does not have, as `SUBSTRING` | compute it in a container on a database |
| a cast to a type that Polars has not, or to `decimal` without its digits | `decimal(19, 2)` and the like |

## What a CSV means

A container on Polars and one on PostgreSQL read a file in the same way, `load(files.orders, schema: orders_csv)`:

- **Only a field with nothing in it is empty.** Every word stays what it is: `NA`, `NULL` and `nan` are words in a column of texts.
- **In any other column a word ends the run** with an error that names the value, and so does a value of another type. Only `nan` in a `float` is not a
  number. Where a file writes `NA` for an empty number, declare the column as `string` and cast it in a step, `calc { n = cast(word as int) }`: with an
  output for [rejected rows](#from-one-container-to-the-next) the row goes there, and the run goes on.
- **Two quotes, `""`, are a text without a sign** in a column of texts, and empty in any other.
- **A space stays** in a column of texts. In a number it is empty, in a date, a timestamp or a `bool` it ends the run.
- **An empty line is a row with nothing in it,** at the end of the file too.
- **The header has the names of the schema,** in any order. A name that is missing and one that the schema does not have end the run.
- **A `bool` is `true` or `false`.** A timestamp without a zone is in UTC.
- **A date is `2026-09-18` or `18.09.2026`,** and all dates of a column have the same order. `2026/09/18` and `2026-9-18` are read too.
- **A date with a slash or a hyphen that does not begin with its year ends the run,** whatever its day is: `01/02/2026` can be read in two ways. So
  does such a date in a timestamp. The error names the column and the row. Write the year first, or declare the column as a `string`.
- **Write a year with four digits.** `18.09.26` is not in 2026, and no message says so.
- **A decimal keeps its digits or the run ends.** `7.555` ends it in a column with two digits after the point, and the error names the column and the
  row. `7.500` does not, for zeros at the end do not count. `number` is a decimal with two digits. For more, declare them,
  `{ type: decimal, length: 19, precision: 4 }`, or declare the column as a `float`.
- **A type in braces is the type:** `{ type: int }` is `int`.
- **A timestamp has six digits after the second.** More are cut off.

## Where two engines differ

- **A decimal has room for 38 digits in Polars,** as in DuckDB. PostgreSQL has room for more. A product with more than 38 digits after the point and
  a sum that needs more of them end the run with an error. For a sum the script goes by an estimate, so it ends a little before the limit. A
  product that is too long before the point ends it too, with "overflow in decimal multiplication". Give the value fewer digits before,
  `CAST(x AS decimal(38, 6))`.
- **A `numeric` of PostgreSQL has the digits of its column in Polars.** One that the SQL text computes, such as a sum or an average, and one whose
  column has no digits get 20 after the point, which leaves room for 18 before it. A value with more digits, before the point or after it, ends the
  run with an error that names the column. Cast it in the SQL text, `CAST(x AS decimal(38, 6))`, or to a `float`. In
  a step write `cast(x as decimal(38, 6))` or `cast(x as float)`; a value that is no number, a `nan`, has room in a `float` alone.
- **A number with a point in the text is a decimal,** `1.1` with one digit after the point. Beside a `float` column the result is a `float`.
- **A whole number has 64 bits in Polars,** whatever its column has. So `a * b` of two `integer` columns is right there past 2,147,483,647, where a
  database ends with an error. Past 64 bits, about 9.2 * 10^18, a sum or a product turns over in Polars, and no error says so. A database adds
  up further or ends with an error.
- **An empty value in a downward sort stands last** in Polars, as in a recipe and in DuckDB. PostgreSQL puts it first where the text does
  not say `NULLS LAST`. Write it, and all of them give one order.
- **Two whole numbers divided in an SQL text** give a number with a point in Polars and DuckDB, `5 / 2` is `2.5`. PostgreSQL gives `2`, and
  `2.5` with `CAST(a AS decimal(19, 2)) / b`. A recipe may run on either, so it [refuses that division](18-recipes.md#expressions-in-recipes).
- **In a step of the flow form `a / b` is `2.5`,** on Polars and on PostgreSQL. So the quotient is no `int`, and an `int` column of a display refuses
  it (`TTRP-DSP-002`): write `cast(a / b as int)`, which rounds. On PostgreSQL the build has to know whether a number is whole. Where nothing says the
  type of a column, the build, `ttrp check` and, from its next version on, the editor refuse the division (`TTRP-EXP-010`); cast the column. On SQL Server a step still
  gives `2`: write `cast(a as decimal(19, 2)) / b`.
- **A fixed date in a step is written as a text,** `sold >= "2026-09-18"`, or as `cast("2026-09-18" as date)`, on Polars and on PostgreSQL. A
  timestamp may have a time of day, `"2026-09-18 10:30:00"`. Without an offset it is meant in UTC on Polars, and on PostgreSQL in the time zone of
  the session. A step on Polars reads no other form: `18.9.2026`, `today`, an offset such as `+02:00`, and a time of day beside a date without one are
  refused (`TTRP-TYP-004`) by the build, `ttrp check` and the editor. PostgreSQL reads them by its own rules.
- **A column of texts beside a date is refused** on Polars and on PostgreSQL. Write `cast(ordered as date)`. In Polars the cast reads the same forms,
  and any other text in the column ends the run; the error names the column and how many texts there are, and not the texts.
- **A cast between a number and a date is refused** (`TTRP-TYP-002`) on every engine. For the days since 1900 on SQL Server, write
  `DATEDIFF(day, '1900-01-01', sold)` in an SQL text that the database runs.
- **A number beside a date in a step is refused** (`TTRP-TYP-003`), by the build, `ttrp check` and the editor: in `=`, `<>`, `<`, `>`, `<=`, `>=`,
  `between` and `in`, also as the keys of a join, and among the values of a `case` or a `coalesce`. In Polars most of these took the date as its days
  since 1970, PostgreSQL ended with an error, and SQL Server took a number beside a `datetime` as the days since 1900. Put a date there, such as another
  column, or ask `is null`. Where a whole number `n` stands for a day, make a date of it in an SQL text that the database runs, as
  `DATE '1970-01-01' + n` on PostgreSQL, with the day from which your numbers count. An SQL text that a database runs is the database's to refuse.
- **A division by zero** gives `inf` in Polars and DuckDB, and `0 / 0` gives `nan`. PostgreSQL ends with an error.
- **The `MAX` of a `float` column with `nan` in it** is the greatest number in Polars. In PostgreSQL it is `nan`, which is greater than every
  number there.
- **A cast to a number rounds a half** away from zero, `120.5` to `121`. Only a float that is cast to a whole number goes to the even one,
  `120.5` to `120`. That is so in Polars as in DuckDB.
- **A quotient on a half can be rounded to either side.** It is a float in Polars and DuckDB, whatever you cast before, and so is an average of
  decimals. Its last bit can differ. `201 / 200` with two digits is `1.01` in Polars and `1.00` in DuckDB, both for `ROUND` and for `CAST`. Where
  the 200 is a column, it is `1.00` in Polars too, and it can be so where there is one row instead of more. PostgreSQL gives `1.01` for a decimal and
  `1.00` for two whole numbers in a step.
- **`ROUND` of a float on a half in an SQL text** goes away from zero in Polars and DuckDB, `2.5` to `3`. PostgreSQL takes the even number, `2`, and
  has no `ROUND(x, 2)` for a float. A decimal goes to `3` on all of them. In a step of the flow form `round(x)` and `round(x, 2)` of a float give on
  PostgreSQL what Polars gives.
- **A decimal is rounded as a decimal, and a float as the float that it is,** in such a step and in Polars. `130.325` with two digits is `130.33` as
  a decimal and `130.32` as a float, for the float times 100 is 13032.499999999998. Amounts that have to hold are a `decimal`.
- **A text with spaces around it,** ` 2.5 `, ends the run on Polars where it is cast to a `float`. PostgreSQL and DuckDB read it. A cast to `int` or to
  a `decimal` leaves the spaces out on all of them.
- **`CAST(x AS varchar(3))` does not cut the text** in Polars or DuckDB. PostgreSQL cuts it.
- **`CONCAT(a, b)` leaves an empty value out** in Polars, as the databases do. `concat(a, b)` in the flow form is empty as soon as
  one of them is, on every engine.
- **Texts are sorted by the codes of their characters** in Polars and DuckDB, so `Z` comes before `a`. PostgreSQL sorts them by the locale of the
  database.
- **A `UNION` of columns of different types** ends the run with an error in Polars. A database may find a common type. Cast both to one.

## From one container to the next

An arrow from one container to another hands its rows over. Three ways work:

| First container | Next container | What happens |
|---|---|---|
| an SQL text on a database | on Polars | a script of its own asks the database for the text and writes a file |
| a flow form on a database | on Polars | the container writes the file itself |
| an SQL text on a database | a flow form on the same database | the text becomes a temporary table |

For every other way nobody would hand the rows over: after Polars, between two databases, and on one database from a flow form or to an SQL
text. `ttrp check`, the editor and the build refuse it with the place of the arrow (`TTRP-MOV-005`). Write such steps into one container.

- **Read a table with an SQL text on its own database,** and let an arrow take the rows on. A file whose `schema:` stands in the world is read by
  the container on Polars that takes its rows, wherever its `load` stands, inside or in front of the container. Two containers that take one file
  read it twice, once each.
- **Any other `load` outside every container hands nothing over,** with one exception: on a database an input with the table's name is the table itself,
  `raw = load(erp.accounts)` for an input `accounts`. The name is the one that the table has in the database, not that of the entity: `customers`
  and not `customer`. Any other `load` outside is refused before a container on a database.
- **A container on a database can hand on what it loads,** `rows = load(erp.accounts)`. An entity that stands for a query or a view of the model is
  refused: write its SELECT into an SQL text. An entity that calls a column otherwise than its table can be handed on, but no step of the container
  can read it: load the table.
- **Write into `modeler.toml` in which schema of the database the tables are,** `db-schema` under
  [`[schemas.<name>]`](10-packages-and-imports.md), in the upper and lower case that the database has. A container with steps on PostgreSQL reads a
  loaded table from there, whatever the search path is. Where the schema or the table does not exist, the run ends with an error that names both.
  - **Without a `db-schema`** the database looks for the table by its name alone. It reads the first one of this name on the search path, also if it is
    another table. `ttrp check`, the build and, from its next version on, the editor warn of it at the `load` (`TTRP-MOV-008`). If the container has an input or a file of the
    table's name too, the build refuses a `load` inside it, for the database would read that one.
  - **An SQL text keeps its own words.** If it reads a loaded table `accounts` without the schema, the search path decides. Where `modeler.toml` has
    the schema, the same warning says so at the arrow. A full name in a text begins with the package of the model, so `sales.accounts` can stand
    there only if the package is called like the schema. A file that is one SQL text gets no such warning.
- **Some programs build although nobody brings the rows.** `ttrp check`, the build and, from its next version on, the editor warn of each at its place (`TTRP-MOV-007`):
  - An input that no arrow leads to. On Polars the run ends with an error. A database reads its own table of that name, which can be meant.
  - A table that is loaded in front of a container on Polars or inside it, also with a `schema:`. The run ends with an error that names the missing
    file.
  - A file that a container on Polars loads and whose `schema:` stands in the program, not in the world. The run ends with such an error too. So it
    is with a file without `schema:` that is called like a schema of its storage, `load(files.sales_csv)`: write `schema: sales_csv` as well.

  A file that is one SQL or `pandas` text gets no such warning.
- **A file is read by the `schema:` of its own storage.** A container on PostgreSQL that loads a file without one is refused (`TTRP-MOV-005`), for the
  database would read its own table of that name. Where the program has a schema of that name too, with other columns, other types or in
  another order, `ttrp check`, the build and, from its next version on, the editor refuse the `load` (`TTRP-SCH-004`): the run would not read the file as the program says. Give
  the program's schema another name, or leave it out.
- **An output of a flow form on a database that two take is read twice,** once for each. When somebody writes the table between the two, they see
  different rows. The rows of an SQL text are [read once for all](#the-rows-of-an-sql-text-on-postgresql).
- **An output that somebody reads has a value** (`TTRP-CTL-008`): `big = filter(sales, amount > 100)` for an output `big`, or an arrow to it. The last
  step of a container is the value of its only output without being named, unless it fills the rejected rows. Of several outputs each is named, and
  so are rejected rows. A `pandas` text with several outputs ends with the name of one of them. With one output its last value is the output's, and
  it never takes the place of a value that the output has by name (`TTRP-PD-008`).
- **A step has a name, or an output takes its rows** (`TTRP-CTL-009`). `filter(sales, amount > 100)` in front of another step has neither, so nobody
  can read it, and it is refused at its place. So is the last step where the output has its value by name already, and a step with a `display` or a
  `store` behind it. These two need no name themselves. In a recipe it is the same for the candidates, the contexts and the decision, whose
  `switch` reads a name. A name alone on its line, `k`, is refused where no output takes its rows, also if another step reads `k`: take the line
  away. Only the name of an output that has its value may stand alone. A step that has a name is not refused when nobody reads it.
- **A `display` and a `store` take the output of a container,** or stand inside one on Polars. Behind a step outside every container they would get no
  rows, and are refused (`TTRP-MOV-005`).
- **Only a `calc` rejects rows,** where it casts a text to `int` or divides. Whoever reads `k.rejects` of another step gets no rows, with the columns of
  what `k` reads and the two of a rejection, `_ttrp_reject_code` and `_ttrp_reject_expr`. `ttrp check` says so (`TTRP-RJ-101`). In a recipe it
  is an error, for a recipe's statement has no rejected rows.
- **A text that is no number ends the run,** or it is a rejected row. It is a rejected row only for a cast to `int` in a `calc` whose own rejected rows
  are read. Whoever reads them changes nothing in the other steps, and nothing in a cast to `decimal` beside it.
- **On PostgreSQL a path into the multidimensional model has no place beside a cast** in the same `calc`. The build refuses it (`TTRP-EMT-006`):
  put the cast into a `calc` of its own.
- **Every container has a name of its own;** two of one name are refused (`TTRP-CTL-007`), and so are `few` and `Few`, which are one file on many
  computers. For the same reason a container has no two inputs `t` and `T`. Two containers may call their inputs alike: the file
  is `staging/<container>.in.<input>.arrow`, and that of a stored output `staging/<container>.out.<output>.arrow`.
- **This is so in a bundle that runs with `run.sh`,** which is what our tests run. The files that a build writes for Airflow and for Kestra were
  not run by us. A host that runs the SQL texts itself reads one container's output in the next, so there every way between databases is open.

## The rows of an SQL text on PostgreSQL

`psql` runs the text and prints its rows into the log of the run. Where a container on Polars, a `display` or a `store` takes them, a script of its
own asks the database for the text again and writes the files.

- **So the text runs twice,** and the files have the rows of the second time. A text with `random()` or `now()` gives other values in them than in
  the log, and `nextval()` counts on twice. Write such values into a table before the program runs, and let the text read the table. A function
  of the database that writes something does it twice too.
- **The script asks once, however many take the rows,** so all of them have the same ones. A container on the same PostgreSQL is not among them:
  it has the text as a temporary table of its own, and the text runs for it once more. Where a `display` has to show the rows that this container
  reads, let the container hand them on, `same = accounts` for its input `accounts`, and send that output to the `display`.
- **What runs `after` the text waits for both of them too,** the script and the container on the same PostgreSQL. So `close after prep` cannot change
  the table before they have read it. A container that the program itself lets run after `close` or together with it reads the changed table.
- **The script needs `python3` with `pyarrow` and with `adbc-driver-postgresql` 1.13.0 or newer.** So does a program that is one SQL file, for the
  rows of its text go to a `display`.
- **A whole number has 64 bits in the file, and a `numeric` the digits of its column,** or 20 digits after the point where the text computes it. A
  value that does not fit ends the run with an error that names the column. Cast it in the text, `CAST(a / b AS decimal(19, 4))`.
- **A `display` with a schema** takes every column of it from the text, also one that is `optional`. Write `NULL AS note` for a column
  that the text does not have. Without it PostgreSQL ends the run and names the column.

## Signs that a program does not take

The check refuses these with their place, for every engine:

- **The name of a `display`** has letters of any language, digits, spaces and `_ - . , ( )`, no `.` at its beginning and no `..`. It becomes the
  name of the file in `out/` and stands in the scripts. Another one is refused with `TTRP-DSP-006`.
- **In an SQL text:** a comment inside a comment (`TTRP-SQL-025`), a no-break space between two words (`-026`), and a letter right behind a
  number, as in `1e5` (`-027`).
- **In a bare file,** SQL, pandas or TTR-B: three double quotes in a row (`TTRP-FRG-006`), and a table whose name a program cannot write, such as
  `program` or `"order-items"` (`TTRP-FRG-007`). Write its full name, `erp.program`. A name that a model cannot have either, such as `"order-items"`,
  needs a view with a plain one.

A backslash is a plain sign in a condition and in a literal of an SQL text: `'C:\new'` is looked for as it stands here.

### Words that PostgreSQL has for itself

An SQL text goes to PostgreSQL as it is written. Some words are a name for us and something else for PostgreSQL, so the rows would be others than the
text says here. The check refuses them with their place:

| In the text | What PostgreSQL reads | Write |
|---|---|---|
| `SELECT user`, `FROM user` (`TTRP-SQL-028`) | the role that asks, and a table of one row with it | `"user"`, or `a.user` for a column |
| `FROM only accounts` (`-029`) | `accounts` without the tables that inherit from it | `FROM accounts`, or `"only"` for a table of this name |
| `SELECT region isnull`, `notnull` (`-030`) | a condition, true or false | `region IS NULL`, or `region AS isnull` for a name |
| `SELECT a FROM accounts a` (`-031`) | the whole row of the table as one value | `a.region`, or `a.*` |
| `amount !=-1` (`-033`) | one sign, `!=-`, which it does not have | `amount != -1`, or `amount <> -1` |

- **The words of the first row** are `current_catalog`, `current_date`, `current_role`, `current_schema`, `current_time`, `current_timestamp`, `current_user`,
  `localtime`, `localtimestamp`, `session_user`, `system_user` and `user`. Behind a dot, behind `AS` and in double quotes each is a name for PostgreSQL too. For
  the time of now write `now()`, and for the day of today `CAST(now() AS date)`.
- **The name of a table alone** is refused where the model or the program says the table's columns, and none has this name. Of another table
  nothing is said. `count(a)` counts its rows, and is free.
- **Write `AS` in a `WITH`.** `WITH region AS (SELECT lower(region) FROM accounts) SELECT region FROM region` is refused too, for PostgreSQL calls that
  column `lower`, and `region` is the whole row. With `lower(region) AS region` it is the column.

Two more are refused on every database:

- **A parameter that the program does not declare,** `region = :wanted` (`TTRP-SQL-032`). Declare it at the beginning, `param wanted: string`.
- **`ROLLUP` and `CUBE` in a `GROUP BY`** (`TTRP-SQL-034`). A database adds rows with subtotals for them, and TTR-SQL has no such grouping. Write one `SELECT`
  for each total, with `UNION ALL` between them.

On Polars and in a recipe a statement is made from our reading of the text, so there `user` is the column of this name. SQL Server has words of
its own too, and the check does not look for them.

## Another target for a text

What a text may say depends on its engine, so it is checked for the one that the program names. When the target is changed after the
check, the build refuses an SQL or a TTR-pandas text that was checked for the other kind. Write the new target into the program and
build it again. A container in the flow form is not checked for one engine alone, but its new target has to
leave a way to the containers before and after it, [as above](#from-one-container-to-the-next).
