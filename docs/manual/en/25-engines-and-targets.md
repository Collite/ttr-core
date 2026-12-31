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
among themselves, the script goes one way. In one case, a sum of 32-bit numbers, the script can be wrong.

The scripts are tried with Polars 1.42.1 and 2.2.0. With an older one a cast can give another last digit, and before 1.30 a `ROUND` ends the
run with an error.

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

## Where two engines differ

- **A sum of 32-bit whole numbers can turn negative in Polars.** This is a fault that is still open. A database adds them up as `bigint`, and
  Polars stays with 32 bits, up to 2,147,483,647. It concerns numbers that are written in the text, `SUM(CASE WHEN late THEN 1000000 ELSE 0 END)`, and
  an `integer` column that comes from a database. A product `a * b` turns over in the same way. Write `SUM(CAST(n AS bigint))` and
  `CAST(a AS bigint) * b`.
- **An empty value in a downward sort stands last** in Polars, as in a recipe and in DuckDB. PostgreSQL puts it first where the text does
  not say `NULLS LAST`. Write it, and all of them give one order.
- **Two whole numbers divided** give a number with a point in Polars and DuckDB, `5 / 2` is `2.5`. PostgreSQL gives `2`, and
  `2.5` with `CAST(a AS decimal(19, 2)) / b`. A recipe may run on either, so it [refuses that division](18-recipes.md#expressions-in-recipes).
- **A division by zero** gives `inf` in Polars and DuckDB, and `0 / 0` gives `nan`. PostgreSQL ends with an error.
- **A cast to a number rounds a half** away from zero, `120.5` to `121`. Only a float that is cast to a whole number goes to the even one,
  `120.5` to `120`. That is so in Polars as in DuckDB.
- **A quotient on a half can be rounded to either side.** It is a float in Polars and DuckDB, whatever you cast before, and its last bit can
  differ. `201 / 200` with two digits is `1.01` in Polars and `1.00` in DuckDB, both for `ROUND` and for `CAST`. Where the 200 is a column, it
  is `1.00` in Polars too. PostgreSQL gives `1.01` for a decimal.
- **`ROUND` of a float on a half** goes away from zero in Polars and DuckDB, `2.5` to `3`. PostgreSQL takes the even number, `2`. A decimal goes
  to `3` on all of them.
- **`CAST(x AS varchar(3))` does not cut the text** in Polars or DuckDB. PostgreSQL cuts it.
- **`CONCAT(a, b)` leaves an empty value out** in Polars, as the databases do. `concat(a, b)` in the flow form is empty as soon as
  one of them is, on every engine.
- **Texts are sorted by the codes of their characters** in Polars and DuckDB, so `Z` comes before `a`. PostgreSQL sorts them by the locale of the
  database.
- **A `UNION` of columns of different types** ends the run with an error in Polars. A database may find a common type. Cast both to one.

## Another target for a text

What a text may say depends on its engine, so it is checked for the one that the program names. When the target is changed after the
check, the build refuses an SQL or a TTR-pandas text that was checked for the other kind. Write the new target into the program and
build it again. A container in the flow form can change its target freely.
