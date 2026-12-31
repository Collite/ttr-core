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
refused, with the place and what to write instead. Where databases differ among themselves, the script goes one way, and the list
[below](#where-two-engines-differ) says which.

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

The build refuses these:

| Form | Write instead |
|---|---|
| `IN (SELECT …)` beside another condition | `join(right: …, kind: semi, on: …)` in the flow form, `kind: anti` for `NOT IN` |
| `EXISTS`, `NOT EXISTS` | the same two joins |
| `INTERSECT`, `EXCEPT` | the same two joins and a `DISTINCT`; an empty value finds no partner in a join |
| a join on `<`, on `OR`, on an expression or on more than a key | the key in the `ON`, the rest in the `WHERE` of an inner join |
| a join without a condition, a `CROSS JOIN` with an `ON` | `CROSS JOIN` alone, or a `JOIN` with its `ON` |
| `HAVING COUNT(*) > 1` | give the count a name in the `SELECT`, and `HAVING n > 1` |
| a `SELECT` without a `FROM` | read a table, or run the text on a database |
| a cast to a type that Polars has not, or to `decimal` without its digits | `decimal(19, 2)` and the like |

## Where two engines differ

- **An empty value in a downward sort stands last** in Polars, as in a recipe and in DuckDB. PostgreSQL puts it first where the text does
  not say `NULLS LAST`. Write it, and all of them give one order.
- **Two whole numbers divided** give a number with a point in Polars and DuckDB, `5 / 2` is `2.5`. PostgreSQL gives `2`, and
  `2.5` with `CAST(a AS decimal(19, 2)) / b`.
- **A cast to a number rounds a half** away from zero, `120.5` to `121`. Only a float that is cast to a whole number goes to the even one,
  `120.5` to `120`. That is so in Polars as in DuckDB.
- **A float can be a little less than its digits say.** `1.005` with two digits is `1.01` in Polars, which goes by the digits, and `1.00` in
  DuckDB, both for `ROUND` and for `CAST`. A quotient is a float in both of them, whatever you cast before: `201 / 200` with two digits is
  `1.01` in Polars and in PostgreSQL, and `1.00` in DuckDB.
- **`ROUND` of a float on a half** goes away from zero in Polars and DuckDB, `2.5` to `3`. PostgreSQL takes the even number, `2`. A decimal goes
  to `3` on all of them.
- **`CAST(x AS varchar(3))` does not cut the text** in Polars or DuckDB. PostgreSQL cuts it.
- **A `UNION` of columns of different types** ends the run with an error in Polars. A database may find a common type. Cast both to one.

## Another target for a text

What a text may say depends on its engine, so it is checked for the one that the program names. When the target is changed after the
check, the build refuses an SQL or a TTR-pandas text that was checked for the other kind. Write the new target into the program and
build it again. A container in the flow form can change its target freely.
