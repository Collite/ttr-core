// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

/**
 * A text of [TwoEnginesSpec] over the tables `o` and `l`. It gives the same rows on both engines, or the build
 * [refused] it with these words. [onDatabase] is what DuckDB runs where [text] is no SQL. A text that [fails] ends with
 * an error on both, for its values are what it cannot read; the one in Polars has the words [says].
 */
class TwoEnginesText(
    val name: String,
    val text: String,
    val language: String = "sql",
    val sorted: Boolean = false,
    val refused: String? = null,
    val onDatabase: String? = null,
    val fails: Boolean = false,
    val says: String = "",
)

object TwoEnginesTexts {
    private const val JOINED = "FROM o a JOIN l b ON b.status = a.order_id"
    private const val WITH = "WITH t AS (SELECT a.order_id, a.status FROM o a)\n"

    private fun same(
        name: String,
        text: String,
    ) = TwoEnginesText(name, text)

    private fun sorted(
        name: String,
        text: String,
    ) = TwoEnginesText(name, text, sorted = true)

    private fun refused(
        name: String,
        text: String,
        why: String,
    ) = TwoEnginesText(name, text, refused = why)

    private fun fails(
        name: String,
        text: String,
        says: String = "",
    ) = TwoEnginesText(name, text, fails = true, says = says)

    private fun flow(
        name: String,
        text: String,
        onDatabase: String,
        sorted: Boolean = false,
    ) = TwoEnginesText(name, text, "flow", sorted, onDatabase = onDatabase)

    private fun pandas(
        name: String,
        text: String,
        onDatabase: String,
        sorted: Boolean = false,
    ) = TwoEnginesText(name, text, "pandas", sorted, onDatabase = onDatabase)

    private fun unread(
        name: String,
        text: String,
    ) = TwoEnginesText(name, text, "pandas", refused = "TTR-pandas: the method does not read this")

    private val selects =
        listOf(
            same("SELECT *", "SELECT * FROM l"),
            same("SELECT t.*", "SELECT b.* FROM l b"),
            same("SELECT * over a WITH", "${WITH}SELECT * FROM t"),
            same("a list with a column twice", "SELECT a.order_id AS a, a.order_id AS b FROM o a"),
            same("two columns of one name, each with its own", "SELECT a.status AS x, b.status AS y $JOINED"),
            refused("two columns of one name", "SELECT a.status, b.status $JOINED", "TTRP-SQL-022"),
            refused(
                "a value without a name beside its column",
                "SELECT a.order_id, a.order_id + 1 FROM o a",
                "`order_id`",
            ),
            refused("SELECT without FROM", "SELECT 1 AS n", "without a FROM"),
            refused("VALUES", "VALUES (1), (2)", "TTRP-EMT-006"),
            same("DISTINCT", "SELECT DISTINCT a.email FROM o a"),
            same("DISTINCT over two", "SELECT DISTINCT b.status, b.email FROM l b"),
            same("a minus and a bracket", "SELECT a.order_id - (a.status - 5) - 1 AS n FROM o a"),
            same("whole numbers divided", "SELECT a.order_id / 2 AS n FROM o a"),
            same("a decimal divided", "SELECT a.amount / 4 AS n FROM o a"),
            same("a CASE without ELSE", "SELECT a.order_id, CASE WHEN a.email = 'ann' THEN 1 END AS k FROM o a"),
            same("a CASE with an empty condition", "SELECT CASE WHEN a.status > 1 THEN 1 ELSE 0 END AS k FROM o a"),
            same("COALESCE and NULLIF", "SELECT COALESCE(a.status, 0) AS k, NULLIF(a.status, 1) AS m FROM o a"),
            same("UPPER and LENGTH", "SELECT UPPER(a.email) AS k, LENGTH(a.email) AS n FROM o a"),
            same("CAST to a decimal with digits", "SELECT CAST(a.amount / 3 AS decimal(12, 1)) AS k FROM o a"),
            same("CAST to a text with a length", "SELECT CAST(a.email AS varchar(2)) AS k FROM o a"),
            same(
                "CAST of a decimal to a whole number",
                "SELECT CAST(a.amount AS int) AS k, CAST(a.amount + 1 AS int) AS m, " +
                    "CAST(0 - a.amount AS int) AS n, CAST(-1 - a.amount AS int) AS p FROM o a",
            ),
            same(
                "CAST of a float to a whole number",
                "SELECT CAST(a.order_id / 2 AS int) AS k, CAST(0 - a.order_id / 2 AS int) AS m, " +
                    "CAST(120 + a.order_id / 2 AS int) AS n FROM o a",
            ),
            same(
                "CAST of a text to a whole number",
                "SELECT CAST(CAST(a.amount AS varchar) AS int) AS k, " +
                    "CAST(CAST(a.amount + 1 AS varchar) AS int) AS m, " +
                    "CAST(CAST(0 - a.amount AS varchar) AS int) AS n, " +
                    "CAST(CAST(-1 - a.amount AS varchar) AS int) AS p, CAST(CAST(a.status AS varchar) AS int) AS q " +
                    "FROM o a",
            ),
            same(
                "CAST of a value with a decimal in the text to a whole number",
                "SELECT CAST(a.order_id * 0.5 AS int) AS k, CAST(a.order_id + 1.5 AS int) AS m FROM o a",
            ),
            same("CAST of a number in the text", "SELECT CAST(120.5 AS int) AS k, CAST(2.5 AS int) AS m FROM o a"),
            same(
                "CAST of a sum, and a sum of casts",
                "SELECT a.email, CAST(SUM(a.amount) AS int) AS k, SUM(CAST(a.amount AS int)) AS m " +
                    "FROM o a GROUP BY a.email",
            ),
            same(
                "CAST of a number in the text beside a column",
                "SELECT a.order_id, CAST(120.5 AS int) AS k FROM o a",
            ),
            same("SELECT of constants", "SELECT 1 AS n, 'x' AS m FROM o a"),
            refused("two constants without a name", "SELECT 1, 2 FROM o a", "`literal`"),
            refused(
                "two values without a name that have none in Polars",
                "SELECT NULLIF(a.status, 1), NULLIF(a.order_id, 2) FROM o a",
                "`literal`",
            ),
            same(
                "CONCAT with an empty value",
                "SELECT a.order_id, CONCAT(CAST(a.status AS varchar), '-', CAST(a.amount AS varchar)) AS k, " +
                    "CONCAT(NULLIF(a.email, 'ann'), CAST(a.status AS varchar)) AS m FROM o a",
            ),
            same(
                "CAST of a text to 20 digits after the point",
                "SELECT CONCAT('#', CAST(CAST('0.12345678901234567890' AS decimal(38, 20)) AS varchar)) AS k FROM o a",
            ),
            TwoEnginesText(
                "a division by zero",
                "SELECT a.order_id / 0 AS k FROM o a",
                onDatabase = "SELECT CAST(a.order_id / 0 AS varchar) AS k FROM o a",
            ),
            same(
                "CAST of a text to a decimal",
                "SELECT CAST(CAST(a.amount AS varchar) AS decimal(12, 1)) AS k, " +
                    "CAST(CAST(0 - a.amount AS varchar) AS decimal(12, 0)) AS m FROM o a",
            ),
            same(
                "CAST and ROUND of a float with three digits to two",
                "SELECT CAST(a.order_id * 2675 / 1000 AS decimal(12, 2)) AS k, " +
                    "ROUND(0 - a.order_id * 2675 / 1000, 2) AS m FROM o a",
            ),
            // As a float, 1.005 is less than a half. Polars multiplies by 1 / 1000, and that product is more than one.
            TwoEnginesText(
                "CAST and ROUND of a quotient on a half",
                "SELECT CAST(a.order_id * 1005 / 1000 AS decimal(12, 2)) AS k, " +
                    "ROUND(0 - a.order_id * 1005 / 1000, 2) AS m, " +
                    "ROUND(CAST(a.order_id * 201 AS decimal(19, 2)) / 200, 2) AS n FROM o a",
                onDatabase =
                    "SELECT CAST(CAST(a.order_id * 1005 / 1000 AS varchar) AS decimal(12, 2)) AS k, " +
                        "CAST(CAST(0 - a.order_id * 1005 / 1000 AS varchar) AS decimal(12, 2)) AS m, " +
                        "CAST(CAST(CAST(a.order_id * 201 AS decimal(19, 2)) / 200 AS varchar) AS decimal(12, 2)) " +
                        "AS n FROM o a",
            ),
            same(
                "ROUND of a quotient on a half, by a column",
                "SELECT ROUND(a.order_id * 1005 / (a.order_id * 1000), 2) AS k FROM o a",
            ),
            fails("CAST of a decimal that is too long", "SELECT CAST(a.amount AS decimal(5, 2)) AS k FROM o a"),
            fails(
                "CAST of a float that is too long",
                "SELECT CAST(a.order_id / 2 * 1000 AS decimal(5, 2)) AS k FROM o a",
            ),
            fails(
                "CAST of a text that is too long",
                "SELECT CAST(CAST(a.amount AS varchar) AS decimal(5, 2)) AS k FROM o a",
            ),
            fails("CAST of a word to a decimal", "SELECT CAST(a.email AS decimal(12, 2)) AS k FROM o a"),
            same("CAST in a condition", "SELECT a.order_id FROM o a WHERE CAST(a.amount AS int) = 121"),
            fails("CAST of a word to a whole number", "SELECT CAST(a.email AS int) AS k FROM o a"),
            same("ROUND to a digit", "SELECT ROUND(a.amount / 3, 1) AS k FROM o a"),
            same("ROUND of a half, a decimal", "SELECT ROUND(a.amount) AS k, ROUND(a.amount + 1) AS m FROM o a"),
            same(
                "ROUND of a half below zero, a decimal",
                "SELECT ROUND(0 - a.amount) AS k, ROUND(-1 - a.amount) AS m FROM o a",
            ),
            same(
                "ROUND of a half, a float",
                "SELECT ROUND(a.order_id / 2) AS k, ROUND(0 - a.order_id / 2) AS m FROM o a",
            ),
            same(
                "CAST of a half to a decimal, a decimal",
                "SELECT CAST(a.amount AS decimal(12, 0)) AS k, CAST(a.amount + 1 AS decimal(12, 0)) AS m FROM o a",
            ),
            same(
                "CAST of a half below zero to a decimal, a decimal",
                "SELECT CAST(0 - a.amount AS decimal(12, 0)) AS k, CAST(-1 - a.amount AS decimal(12, 0)) AS m FROM o a",
            ),
            same(
                "CAST of a half to a decimal, a float",
                "SELECT CAST(a.order_id / 2 AS decimal(12, 0)) AS k, " +
                    "CAST(0 - a.order_id / 2 AS decimal(12, 0)) AS m FROM o a",
            ),
            same("CAST to bigint", "SELECT CAST(a.status AS bigint) + 1 AS k FROM o a"),
            refused("CAST to a decimal without digits", "SELECT CAST(a.amount AS decimal) AS k FROM o a", "its digits"),
            refused("CAST to an unknown type", "SELECT CAST(a.email AS uuid) AS k FROM o a", "a cast to `uuid`"),
            refused("ROUND to digits from a column", "SELECT ROUND(a.amount, a.status) AS k FROM o a", "round takes"),
            refused("ROUND to digits below zero", "SELECT ROUND(a.amount, -1) AS k FROM o a", "round takes"),
            refused(
                "a function that a script does not have",
                "SELECT SUBSTRING(a.email, 1, 2) AS k FROM o a",
                "'substring' has no",
            ),
        )

    private val conditions =
        listOf(
            same("IN a list", "SELECT a.order_id FROM o a WHERE a.status IN (1, 3)"),
            same("IN a list with NULL", "SELECT a.order_id FROM o a WHERE a.status IN (1, NULL)"),
            same("IN a list with a negative number", "SELECT a.order_id FROM o a WHERE a.status IN (-1, 1)"),
            same("IN a list of columns", "SELECT a.order_id FROM o a WHERE a.status IN (a.order_id, 3)"),
            same("NOT IN a list", "SELECT a.order_id FROM o a WHERE a.email NOT IN ('ann', 'bob')"),
            same("NOT IN a list, the value empty", "SELECT a.order_id FROM o a WHERE a.status NOT IN (1, 2)"),
            same("NOT IN a list with NULL", "SELECT a.order_id FROM o a WHERE a.status NOT IN (1, NULL)"),
            same("NOT x IN a list", "SELECT a.order_id FROM o a WHERE NOT a.status IN (1, 2)"),
            same("IS NOT NULL", "SELECT a.order_id FROM o a WHERE a.status IS NOT NULL"),
            same("NOT x IS NULL", "SELECT a.order_id FROM o a WHERE NOT a.status IS NULL"),
            same("NOT before a bracket", "SELECT a.order_id FROM o a WHERE NOT (a.email = 'ann' OR a.status = 3)"),
            same("NOT NOT", "SELECT a.order_id FROM o a WHERE NOT NOT a.email = 'ann'"),
            same("<> and !=", "SELECT a.order_id FROM o a WHERE a.email <> 'ann' AND a.status != 3"),
            same("BETWEEN", "SELECT a.order_id FROM o a WHERE a.status BETWEEN 2 AND 3"),
            same("NOT BETWEEN", "SELECT a.order_id FROM o a WHERE a.status NOT BETWEEN 2 AND 3"),
            same("OR with an empty value", "SELECT a.order_id FROM o a WHERE a.status = 1 OR a.amount < 100"),
            same("a quote in a text", "SELECT a.order_id FROM o a WHERE a.email <> 'it''s'"),
        )

    private val subqueries =
        listOf(
            same("IN (SELECT)", "SELECT a.order_id FROM o a WHERE a.order_id IN (SELECT b.status FROM l b)"),
            same("NOT IN (SELECT)", "SELECT a.order_id FROM o a WHERE a.status NOT IN (SELECT b.order_id FROM l b)"),
            same(
                "NOT IN (SELECT) that leaves rows",
                "SELECT a.order_id FROM o a WHERE a.status NOT IN (SELECT b.order_id FROM l b WHERE b.order_id < 3)",
            ),
            same(
                "NOT IN (SELECT) with an empty value in it",
                "SELECT a.order_id FROM o a WHERE a.order_id NOT IN (SELECT b.status FROM l b)",
            ),
            same(
                "NOT IN (SELECT) without a row",
                "SELECT a.order_id FROM o a WHERE a.status NOT IN (SELECT b.order_id FROM l b WHERE b.order_id > 9)",
            ),
            same("NOT x IN (SELECT)", "SELECT a.order_id FROM o a WHERE NOT a.order_id IN (SELECT b.status FROM l b)"),
            refused(
                "IN (SELECT) beside a condition",
                "SELECT a.order_id FROM o a WHERE a.order_id > 1 AND a.order_id IN (SELECT b.status FROM l b)",
                "whole WHERE",
            ),
            refused(
                "NOT IN (SELECT) beside a condition",
                "SELECT a.order_id FROM o a WHERE a.order_id > 1 AND a.order_id NOT IN (SELECT b.order_id FROM l b)",
                "whole WHERE",
            ),
            refused(
                "IN (SELECT) after a join",
                "SELECT a.order_id $JOINED WHERE b.email IN (SELECT c.email FROM l c WHERE c.amount > 1)",
                "whole WHERE",
            ),
            refused(
                "IN (SELECT an expression)",
                "SELECT a.order_id FROM o a WHERE a.order_id IN (SELECT b.status + 1 FROM l b)",
                "one column on each side",
            ),
            refused(
                "an expression IN (SELECT)",
                "SELECT a.order_id FROM o a WHERE a.order_id + 1 IN (SELECT b.status FROM l b)",
                "one column on each side",
            ),
            same(
                "IN (SELECT) after a WITH that has the rest",
                "WITH t AS (SELECT a.order_id, b.email $JOINED WHERE a.order_id > 1)\n" +
                    "SELECT t.order_id FROM t WHERE t.email IN (SELECT c.email FROM l c WHERE c.order_id > 1)",
            ),
            refused(
                "EXISTS",
                "SELECT a.order_id FROM o a WHERE EXISTS (SELECT b.order_id FROM l b WHERE b.status = a.order_id)",
                "EXISTS has no form",
            ),
            refused(
                "NOT EXISTS",
                "SELECT a.order_id FROM o a WHERE NOT EXISTS (SELECT b.order_id FROM l b WHERE b.status = a.order_id)",
                "EXISTS has no form",
            ),
        )

    private fun joined(
        kind: String,
        on: String = "b.status = a.order_id",
    ) = "SELECT a.order_id AS x, b.order_id AS y FROM o a $kind l b ON $on"

    private val joins =
        listOf(
            same("JOIN", joined("JOIN")),
            same("LEFT JOIN", joined("LEFT JOIN")),
            same("RIGHT JOIN", joined("RIGHT JOIN")),
            same("FULL JOIN", joined("FULL JOIN")),
            same(
                "LEFT JOIN, the right key",
                "SELECT a.order_id AS x, b.status AS y FROM o a LEFT JOIN l b ON b.status = a.order_id",
            ),
            same(
                "FULL JOIN, both keys",
                "SELECT a.order_id AS x, b.status AS y FROM o a FULL JOIN l b ON b.status = a.order_id",
            ),
            same(
                "LEFT JOIN, the right side IS NULL",
                "SELECT a.order_id FROM o a LEFT JOIN l b ON b.status = a.order_id WHERE b.order_id IS NULL",
            ),
            refused(
                "JOIN on more than a key",
                joined("LEFT JOIN", "b.status = a.order_id AND b.email = 'x2'"),
                "non-equi ON",
            ),
            refused("JOIN on an inequality", joined("JOIN", "b.status < a.order_id"), "non-equi ON"),
            refused("JOIN with OR", joined("JOIN", "b.status = a.order_id OR b.order_id = 1"), "non-equi ON"),
            refused("JOIN on an expression", joined("JOIN", "b.status = a.order_id + 1"), "non-equi ON"),
            refused("CROSS JOIN with an ON", joined("CROSS JOIN"), "kind: cross"),
            same(
                "one WITH joined twice",
                "${WITH}SELECT p.order_id AS x, s.order_id AS y FROM t p JOIN t s ON s.status = p.status",
            ),
            same(
                "three tables",
                "SELECT a.email AS x, b.email AS y, c.email AS z $JOINED JOIN o c ON c.order_id = b.order_id",
            ),
            same(
                "three tables, the last one not read",
                "SELECT a.email AS x $JOINED JOIN o c ON c.order_id = b.order_id",
            ),
            same(
                "three tables, only the first one read",
                "SELECT a.email AS x $JOINED JOIN o c ON c.status = a.status",
            ),
        )

    /** Five rows with the greatest number that a decimal has room for. */
    private const val GREATEST =
        "WITH t AS (SELECT a.order_id, a.email, CASE WHEN a.order_id > 0 THEN 'x' ELSE a.email END AS k, " +
            "CAST('99999999999999999999999999999999999999' AS decimal(38, 0)) AS n FROM o a)\n"
    private const val TOO_LONG = "has more than 38 digits"

    /** One table with a number with a point to join by, and one with a float. */
    private const val KEYS =
        "WITH t AS (SELECT b.order_id, 1.5 AS k FROM l b), u AS (SELECT a.order_id, a.order_id / 2 AS f FROM o a)\n"

    /** `amount` has two digits after the point. Polars by itself keeps those of one side, a database keeps them all. */
    private val decimals =
        listOf(
            same("a product of two decimals", "SELECT a.order_id, a.amount * a.amount AS p FROM o a"),
            same("a product of three decimals", "SELECT a.order_id, a.amount * a.amount * a.amount AS p FROM o a"),
            same("a SUM of a product of decimals", "SELECT SUM(a.amount * a.amount) AS p FROM o a"),
            same(
                "a SUM of a product of decimals by a key",
                "SELECT a.email, SUM(a.amount * a.amount) AS p FROM o a GROUP BY a.email",
            ),
            // By a key Polars turns such a sum over and says nothing: two of these give a negative number, five another one.
            fails(
                "a SUM of two too long ones",
                "${GREATEST}SELECT t.email, SUM(t.n) AS s FROM t GROUP BY t.email",
                TOO_LONG,
            ),
            fails(
                "a SUM of five too long ones",
                "${GREATEST}SELECT t.k, SUM(t.n) AS s FROM t GROUP BY t.k",
                TOO_LONG,
            ),
            fails("a SUM of all that is too long", "${GREATEST}SELECT SUM(t.n) AS s FROM t", TOO_LONG),
            same(
                "a SUM of long ones by a key",
                "WITH t AS (SELECT a.order_id, CAST('90000000000000000000000000000000000000' AS decimal(38, 0)) AS n " +
                    "FROM o a)\nSELECT t.order_id, SUM(t.n) AS s FROM t GROUP BY t.order_id",
            ),
            fails(
                "a product with more than 38 digits after the point",
                "SELECT CAST(a.amount AS decimal(38, 20)) * CAST(a.amount AS decimal(38, 20)) AS p FROM o a",
                "40 digits after the point",
            ),
            same("a product of a decimal and a whole number", "SELECT a.order_id, a.amount * a.status AS p FROM o a"),
            same("a product of a decimal and a number", "SELECT a.order_id, a.amount * 1.215 AS p FROM o a"),
            same(
                "a CAST of a product of a decimal and a number",
                "SELECT a.order_id, CAST(a.amount * 1.0049 AS decimal(19, 4)) AS p FROM o a",
            ),
            same("a sum of a decimal and a number", "SELECT a.order_id, a.amount + 0.125 AS p FROM o a"),
            // As floats, 3 * 1.1 is 3.3000000000000003 and 0.50 * 1.15 is a little less than 0.575.
            same("a whole number times a number with a point", "SELECT a.order_id, a.order_id * 1.1 AS p FROM o a"),
            same("the same in WHERE", "SELECT a.order_id FROM o a WHERE a.order_id * 1.1 = 3.3"),
            same("the same in a SUM", "SELECT SUM(a.order_id * 1.1) AS p, SUM(1.1) AS q FROM o a"),
            same("the same in a SUM by a key", "SELECT a.email, SUM(1.1) AS p FROM o a GROUP BY a.email"),
            same("a price with tax, rounded", "SELECT a.order_id, ROUND((a.amount - 120) * 1.15, 2) AS p FROM o a"),
            same(
                "a rate that a step before chose",
                "WITH t AS (SELECT a.order_id, a.amount - 120 AS d, " +
                    "CASE WHEN a.status = 1 THEN 1.15 ELSE 1 END AS rate FROM o a)\n" +
                    "SELECT t.order_id, ROUND(t.d * t.rate, 2) AS p FROM t",
            ),
            same(
                "a number with a point beside a float, in CASE and COALESCE",
                "SELECT a.order_id, CASE WHEN a.order_id = 1 THEN 1.1 ELSE a.order_id / 2 END AS k, " +
                    "COALESCE(a.status / 2, 1.1) AS m, CASE WHEN a.order_id = 1 THEN a.order_id / 2 END AS n FROM o a",
            ),
            same(
                "a float beside a decimal column in CASE, and one BETWEEN numbers with a point",
                "SELECT a.order_id, CASE WHEN a.status = 1 THEN a.order_id / 2 ELSE a.amount END AS k, " +
                    "NULLIF(a.order_id / 2, 0.5) AS m FROM o a WHERE a.order_id / 2 BETWEEN 0.5 AND 1.5",
            ),
            same(
                "a number with a point times a float",
                "SELECT a.order_id, a.order_id / 3 * 1.1 AS k, 1.1 / a.order_id AS m FROM o a",
            ),
            same(
                "a number with a point as a text",
                "SELECT CONCAT('x', 1.50) AS k, CAST(1.10 AS varchar) AS m FROM o a",
            ),
            same(
                "a number that has more digits than a decimal",
                "SELECT a.order_id * 0.5000000000000000000000000000000000000000 AS k FROM o a",
            ),
            same("an average of decimals", "SELECT AVG(a.amount) AS k, ROUND(AVG(a.amount), 2) AS m FROM o a"),
            same("a product in WHERE", "SELECT a.order_id FROM o a WHERE a.amount * a.amount = 2250750.0625"),
            same("a decimal beside a number with more digits", "SELECT a.order_id FROM o a WHERE a.amount < 120.504"),
            same("a decimal IN a list with more digits", "SELECT a.order_id FROM o a WHERE a.amount IN (120.504, 10)"),
            same("a decimal NOT IN such a list", "SELECT a.order_id FROM o a WHERE a.amount NOT IN (120.504)"),
            same(
                "a UNION of decimals of two and three digits",
                "SELECT a.amount AS k FROM o a UNION ALL SELECT CAST(1.125 AS decimal(19, 3)) AS k FROM l b",
            ),
            same(
                "a UNION of decimals of three and two digits",
                "SELECT CAST(1.125 AS decimal(19, 3)) AS k FROM l b UNION ALL SELECT a.amount FROM o a",
            ),
            same(
                "a UNION with a decimal of more digits before the point",
                "SELECT a.amount AS k FROM o a UNION ALL " +
                    "SELECT CAST('12345678901234567890.5' AS decimal(38, 2)) AS k FROM l b",
            ),
            same(
                "a UNION of decimals with an empty value between them",
                "SELECT a.amount AS k FROM o a UNION ALL SELECT NULL AS k FROM l b UNION ALL " +
                    "SELECT CAST(1.125 AS decimal(19, 3)) AS k FROM l c",
            ),
            same(
                "a UNION of a float and a number with a point",
                "SELECT a.order_id / 2 AS k FROM o a UNION ALL SELECT 1.5 AS k FROM l b",
            ),
            same(
                "a UNION of a number with a point and a float",
                "SELECT a.order_id * 1.1 AS k FROM o a UNION ALL SELECT b.order_id / 2 AS k FROM l b",
            ),
            same(
                "a UNION of a whole number, a number with a point and a decimal",
                "SELECT a.order_id AS k FROM o a UNION ALL SELECT 1.5 AS k FROM l b UNION ALL SELECT c.amount AS k FROM l c",
            ),
            same(
                "a UNION of a float and a decimal column",
                "SELECT a.order_id / 2 AS k FROM o a UNION ALL SELECT b.amount AS k FROM l b",
            ),
            same(
                "a SUM over a UNION of a float and a number with a point",
                "WITH t AS (SELECT a.order_id / 2 AS k FROM o a UNION ALL SELECT 0.5 AS k FROM l b)\n" +
                    "SELECT SUM(t.k) AS s FROM t",
            ),
            same(
                "a COALESCE of decimals of two and three digits",
                "SELECT a.order_id, COALESCE(a.amount, CAST(1.125 AS decimal(19, 3))) AS k FROM o a",
            ),
            same(
                "a join of decimals of two and three digits",
                "WITH t AS (SELECT b.order_id, CAST(b.amount AS decimal(19, 3)) AS k FROM l b)\n" +
                    "SELECT t.order_id FROM t JOIN l c ON c.amount = t.k",
            ),
            same(
                "a join of a number with a point and a whole number, beside a column called like the key and _right",
                "WITH t AS (SELECT a.order_id AS k, a.status AS k_right FROM o a), " +
                    "u AS (SELECT b.order_id * 1.0 AS k, b.amount FROM l b)\n" +
                    "SELECT t.k, t.k_right, u.amount FROM t JOIN u ON u.k = t.k",
            ),
            // The keys are compared as floats, and each column keeps its type: as a float, 1.5 * 1.1 is 1.6500000000000001.
            same(
                "a join of a number with a point and a float",
                "${KEYS}SELECT t.order_id, t.k * 1.1 AS p, u.f, u.order_id AS n FROM t JOIN u ON t.k = u.f",
            ),
            same(
                "a join of a float and a number with a point",
                "${KEYS}SELECT t.order_id, t.k * 1.1 AS p, u.f, u.order_id AS n FROM u JOIN t ON u.f = t.k",
            ),
            same(
                "a left join of a float and a number with a point",
                "${KEYS}SELECT u.order_id, u.f, t.k * 1.1 AS p, t.order_id AS n FROM u LEFT JOIN t ON u.f = t.k",
            ),
            same(
                "a full join of a float and a number with a point",
                "${KEYS}SELECT u.order_id, u.f, t.k * 1.1 AS p, t.order_id AS n FROM u FULL JOIN t ON u.f = t.k",
            ),
            same(
                "a join by one name of a float and a number with a point",
                "WITH t AS (SELECT b.order_id, 1.5 AS k FROM l b), u AS (SELECT a.order_id / 2 AS k FROM o a)\n" +
                    "SELECT t.order_id, t.k * 1.1 AS p, u.k AS m FROM t JOIN u ON t.k = u.k",
            ),
            same(
                "a join of a whole number and a number with a point",
                "WITH t AS (SELECT b.order_id, 2.0 AS k FROM l b)\n" +
                    "SELECT a.order_id, t.k * 1.1 AS p FROM o a JOIN t ON a.order_id = t.k",
            ),
            same(
                "a float IN (SELECT a number with a point)",
                "${KEYS}SELECT u.order_id, u.f FROM u WHERE u.f IN (SELECT t.k FROM t)",
            ),
            same(
                "a number with a point NOT IN (SELECT a float)",
                "${KEYS}SELECT t.order_id FROM t WHERE t.k NOT IN (SELECT u.f FROM u WHERE u.order_id > 3)",
            ),
        )

    private const val OF_CONSTANTS =
        "COUNT(1) AS n, SUM(2) AS m, MIN(3) AS k, MAX('x') AS p, AVG(1.5) AS q, COUNT(DISTINCT 1) AS r, " +
            "SUM(DISTINCT 2) AS s, SUM(CASE WHEN 1 = 1 THEN 2 ELSE 0 END) AS t, SUM(CAST('2' AS int)) AS u"

    private val groups =
        listOf(
            same("COUNT(*)", "SELECT COUNT(*) AS n FROM o a"),
            same("COUNT(*) of no row", "SELECT COUNT(*) AS n FROM o a WHERE a.order_id > 90"),
            same("COUNT(*) by a key", "SELECT a.status, COUNT(*) AS n FROM o a GROUP BY a.status"),
            same("COUNT(*) after a join", "SELECT a.email, COUNT(*) AS n $JOINED GROUP BY a.email"),
            same("COUNT of a column", "SELECT COUNT(a.status) AS n, COUNT(a.order_id) AS m FROM o a"),
            same("COUNT(DISTINCT)", "SELECT COUNT(DISTINCT a.status) AS n FROM o a"),
            same("aggregates of a constant", "SELECT $OF_CONSTANTS FROM o a"),
            same("aggregates of a constant by a key", "SELECT a.status, $OF_CONSTANTS FROM o a GROUP BY a.status"),
            same("aggregates of a constant over no row", "SELECT $OF_CONSTANTS FROM o a WHERE a.order_id > 90"),
            refused("two aggregates without a name", "SELECT SUM(a.amount), SUM(a.status) FROM o a", "`sum`"),
            refused(
                "an aggregate with the name of a key",
                "SELECT MAX(a.order_id) AS status FROM o a GROUP BY a.status",
                "`status`",
            ),
            same(
                "a SUM that is too long for 32 bits",
                "SELECT SUM(CAST(CASE WHEN a.order_id > 0 THEN 2000000000 ELSE 0 END AS bigint)) AS n FROM o a",
            ),
            same(
                "SUM and AVG of different values",
                "SELECT SUM(DISTINCT a.status) AS n, AVG(DISTINCT a.status) AS m FROM o a",
            ),
            same(
                "SUM of different values by a key",
                "SELECT a.email, SUM(DISTINCT a.status) AS n FROM o a GROUP BY a.email",
            ),
            same("SUM of nothing", "SELECT SUM(a.amount) AS n FROM o a WHERE a.order_id > 90"),
            same("SUM of empty values", "SELECT a.status, SUM(a.amount) AS n FROM o a GROUP BY a.status"),
            same("AVG", "SELECT AVG(a.amount) AS n FROM o a"),
            same("SUM of a CASE", "SELECT SUM(CASE WHEN a.email = 'ann' THEN 1 ELSE 0 END) AS n FROM o a"),
            // Polars gives a number of the text 32 bits, and a sum of such ones turns negative there.
            same(
                "a SUM of a CASE that is too long for 32 bits",
                "SELECT SUM(CASE WHEN a.order_id > 0 THEN 2000000000 ELSE 0 END) AS n FROM o a",
            ),
            same("a SUM of a number that is too long for 32 bits", "SELECT SUM(2000000000) AS n FROM o a"),
            same(
                "a SUM of a COALESCE that is too long for 32 bits",
                "SELECT SUM(COALESCE(NULLIF(1, 1), 2000000000)) AS n FROM o a",
            ),
            same(
                "a SUM by a key of a CASE that is too long for 32 bits",
                "SELECT a.email, SUM(CASE WHEN a.order_id > 0 THEN 2000000000 ELSE 0 END) AS n " +
                    "FROM o a GROUP BY a.email",
            ),
            same("LENGTH less a number", "SELECT LENGTH(a.email) - 5 AS n FROM o a"),
            same("a UNION of a number and a column", "SELECT 1 AS k FROM o a UNION ALL SELECT b.order_id FROM l b"),
            same("two aggregates in one item", "SELECT MAX(a.order_id) - MIN(a.order_id) AS n FROM o a"),
            same("a constant beside an aggregate", "SELECT 'all' AS kind, COUNT(a.order_id) AS n FROM o a"),
            same(
                "a key with a name of its own",
                "SELECT a.status AS s, COUNT(a.order_id) AS n FROM o a GROUP BY a.status",
            ),
            same(
                "an expression of a key",
                "SELECT a.status + 1 AS k, COUNT(a.order_id) AS n FROM o a GROUP BY a.status",
            ),
            same("a key that is not selected", "SELECT COUNT(a.order_id) AS n FROM o a GROUP BY a.status"),
            same("a key after its aggregate", "SELECT COUNT(a.order_id) AS n, a.status FROM o a GROUP BY a.status"),
            same(
                "two keys of one name",
                "SELECT a.status AS x, b.status AS y, COUNT(a.order_id) AS n $JOINED GROUP BY a.status, b.status",
            ),
            refused(
                "an expression as a key",
                "SELECT a.status + 1 AS k, COUNT(*) AS n FROM o a GROUP BY a.status + 1",
                "TTRP-SQL-016",
            ),
            refused("a key by its position", "SELECT a.status, COUNT(*) AS n FROM o a GROUP BY 1", "TTRP-SQL-016"),
            same("HAVING by a name", "SELECT a.status, COUNT(*) AS n FROM o a GROUP BY a.status HAVING n > 1"),
            same("HAVING by a key", "SELECT a.status, COUNT(*) AS n FROM o a GROUP BY a.status HAVING a.status > 1"),
            refused(
                "HAVING by an aggregate",
                "SELECT a.status, COUNT(*) AS n FROM o a GROUP BY a.status HAVING COUNT(*) > 1",
                "a condition over groups",
            ),
            same("DISTINCT over groups", "SELECT DISTINCT COUNT(a.order_id) AS n FROM o a GROUP BY a.status, a.email"),
        )

    private val sorts =
        listOf(
            sorted("ORDER BY", "SELECT a.email, a.order_id FROM o a ORDER BY a.email, a.order_id"),
            sorted("ORDER BY DESC", "SELECT a.order_id FROM o a ORDER BY a.order_id DESC"),
            sorted(
                "ORDER BY, the second one DESC",
                "SELECT a.email, a.order_id FROM o a ORDER BY a.email, a.order_id DESC",
            ),
            sorted("ORDER BY, an empty value", "SELECT a.order_id, a.amount FROM o a ORDER BY a.amount"),
            sorted(
                "ORDER BY DESC, an empty value",
                "SELECT a.order_id, a.amount FROM o a ORDER BY a.amount DESC NULLS LAST",
            ),
            sorted("ORDER BY a new name", "SELECT a.email, 0 - a.order_id AS k FROM o a ORDER BY k"),
            sorted(
                "ORDER BY texts with capital letters",
                "SELECT CASE WHEN a.order_id > 2 THEN UPPER(a.email) ELSE a.email END AS k FROM o a ORDER BY k",
            ),
            refused(
                "NULLS FIRST",
                "SELECT a.order_id, a.amount FROM o a ORDER BY a.amount NULLS FIRST",
                "TTRP-SQL-019",
            ),
            refused("ORDER BY an expression", "SELECT a.order_id FROM o a ORDER BY 0 - a.order_id", "TTRP-SQL-017"),
            refused("ORDER BY a position", "SELECT a.email, a.order_id FROM o a ORDER BY 2", "TTRP-SQL-017"),
            refused(
                "ORDER BY a column that is not selected",
                "SELECT a.order_id FROM o a ORDER BY a.email",
                "TTRP-SQL-024",
            ),
            refused(
                "ORDER BY a column whose name is given to a value",
                "SELECT a.email, 0 - a.order_id AS order_id FROM o a ORDER BY a.order_id",
                "TTRP-SQL-024",
            ),
            sorted("LIMIT", "SELECT a.order_id FROM o a ORDER BY a.order_id LIMIT 2"),
            sorted("LIMIT 0", "SELECT a.order_id FROM o a ORDER BY a.order_id LIMIT 0"),
            refused("LIMIT without ORDER BY", "SELECT a.order_id FROM o a LIMIT 2", "TTRP-SQL-014"),
            refused("OFFSET", "SELECT a.order_id FROM o a ORDER BY a.order_id LIMIT 2 OFFSET 1", "TTRP-SQL-020"),
            same(
                "ORDER BY DESC and LIMIT in a WITH",
                "WITH t AS (SELECT a.order_id FROM o a ORDER BY a.order_id DESC LIMIT 2)\n" +
                    "SELECT SUM(t.order_id) AS n FROM t",
            ),
        )

    /** What can stand around a number of the text, each function that Polars has among it. */
    private val around: Map<String, (String) -> String> =
        mapOf(
            "the number itself" to { n: String -> n },
            "a minus" to { n: String -> "-($n)" },
            "ABS" to { n: String -> "ABS($n)" },
            "CEIL" to { n: String -> "CEIL($n)" },
            "ROUND" to { n: String -> "ROUND($n)" },
            "ROUND to no digits" to { n: String -> "ROUND($n, 0)" },
            "NULLIF with a column" to { n: String -> "NULLIF($n, a.order_id)" },
            "NULLIF with a number" to { n: String -> "NULLIF($n, 5)" },
            "COALESCE with a number" to { n: String -> "COALESCE($n, 1)" },
            "COALESCE behind an empty value" to { n: String -> "COALESCE(NULLIF(1, 1), $n)" },
            "COALESCE with a column" to { n: String -> "COALESCE($n, a.order_id)" },
            "CASE" to { n: String -> "CASE WHEN a.order_id > 1 THEN $n ELSE 0 END" },
            "CASE without ELSE" to { n: String -> "CASE WHEN a.order_id > 1 THEN $n END" },
            "CASE with a column" to { n: String -> "CASE WHEN a.order_id > 1 THEN $n ELSE a.order_id END" },
            "a sum" to { n: String -> "($n + 1)" },
            "a difference" to { n: String -> "(1 - $n)" },
            "a product" to { n: String -> "($n * 1)" },
            "a quotient" to { n: String -> "($n / 1)" },
            "a sum with LENGTH" to { n: String -> "($n + LENGTH(a.email))" },
            "CAST" to { n: String -> "CAST($n AS bigint)" },
        )

    /**
     * 2,000,000,000 is the greatest round number that Polars keeps in 32 bits, and behind them it turns over. Each way
     * to write it stands in each other one, and is added up and multiplied. DuckDB has 32 bits for such a number too
     * and ends with an error where it needs more, so there the number is a `bigint`.
     */
    private val wholeNumbers =
        around.flatMap { (name, outer) ->
            fun text(use: (String) -> String): String {
                val columns = around.values.withIndex().map { (i, inner) -> "${use(outer(inner(BIG)))} AS c$i" }
                return "SELECT ${columns.joinToString(",\n")} FROM o a"
            }
            listOf(
                "its SUM" to text { "SUM($it)" },
                "its MAX twice" to text { "MAX($it) * 2" },
                "twice" to text { "$it * 2" },
            ).map { (use, text) ->
                TwoEnginesText(
                    "a great number of the text in 32 bits, $name, $use",
                    text,
                    onDatabase = text.replace(BIG, "CAST($BIG AS bigint)"),
                )
            }
        } +
            flow(
                "a great number of the text in a step, and its sum in the next",
                "x = o -> calc { k = ceil($BIG) }\nx -> aggregate { n = sum(k) } -> found",
                "SELECT SUM(CAST($BIG AS bigint)) AS n FROM o",
            )

    private const val BIG = "2000000000"

    private const val COUNTS = "SELECT COUNT(a.order_id) AS n FROM o a GROUP BY a.status"
    private const val OTHER_COUNTS = "SELECT COUNT(b.order_id) AS n FROM l b GROUP BY b.status"

    private val sets =
        listOf(
            same("UNION ALL", "SELECT a.status AS n FROM o a UNION ALL SELECT b.status AS n FROM l b"),
            same("UNION", "SELECT a.status AS n FROM o a UNION SELECT b.status AS n FROM l b"),
            same("UNION ALL of groups", "$COUNTS UNION ALL $OTHER_COUNTS"),
            same("UNION of groups", "$COUNTS UNION $OTHER_COUNTS"),
            same("UNION with other names", "SELECT a.status AS n FROM o a UNION ALL SELECT b.order_id AS m FROM l b"),
            same(
                "UNION with the names the other way round",
                "SELECT a.order_id AS n, a.status AS m FROM o a\n" +
                    "UNION ALL SELECT b.order_id AS m, b.status AS n FROM l b",
            ),
            refused("INTERSECT", "SELECT a.status AS n FROM o a INTERSECT SELECT b.status AS n FROM l b", "INTERSECT"),
            refused("EXCEPT", "SELECT a.status AS n FROM o a EXCEPT SELECT b.status AS n FROM l b", "EXCEPT"),
        )

    private const val JOIN = "join(right: l, kind: inner, on: left.order_id = right.status)"
    private const val SEMI = "join(right: l, kind: semi, on: left.order_id = right.status)"

    private val otherLanguages =
        listOf(
            flow(
                "a LEFT join, the right key empty",
                "o -> join(right: l, kind: left, on: left.order_id = right.status) -> filter(right.status is null) " +
                    "-> select(left.order_id) -> found",
                "SELECT a.order_id FROM o a LEFT JOIN l b ON b.status = a.order_id WHERE b.status IS NULL",
            ),
            flow(
                "a union",
                "a = o -> select(status)\nb = l -> select(status)\nunion(a, b) -> found",
                "SELECT status FROM o UNION ALL SELECT status FROM l",
            ),
            flow("a count", "o -> aggregate { n = count(amount) } -> found", "SELECT COUNT(amount) AS n FROM o"),
            flow(
                "every row with every row",
                "o -> join(right: l, kind: cross) -> select(left.order_id, other = right.order_id) -> found",
                "SELECT a.order_id, b.order_id AS other FROM o a CROSS JOIN l b",
            ),
            TwoEnginesText(
                "a join without a condition",
                "o -> join(right: l, kind: inner) -> select(left.order_id) -> found",
                "flow",
                refused = "`join` has no `on:`",
            ),
            // In the flow form `concat` is what `||` is in SQL, on every engine.
            flow(
                "concat with an empty value",
                "o -> calc { k = concat(email, cast(status as string)) } -> select(k) -> found",
                "SELECT email || CAST(status AS varchar) AS k FROM o",
            ),
            flow(
                "a column under a new name after a join",
                "o -> $JOIN -> calc { total = left.order_id } -> filter(right.total > 1) " +
                    "-> select(left.order_id) -> found",
                "SELECT a.order_id $JOINED WHERE a.order_id > 1",
            ),
            flow(
                "a value made after a semi join",
                "o -> $SEMI -> calc { total = left.order_id * 10 } -> filter(right.total > 10) " +
                    "-> select(order_id) -> found",
                "SELECT order_id FROM o WHERE order_id IN (SELECT status FROM l) AND order_id * 10 > 10",
            ),
            TwoEnginesText(
                "a column whose table a semi join has left out",
                "c = o -> select(order_id)\nc -> $SEMI -> calc { status = left.order_id } " +
                    "-> filter(right.status > 1) -> select(order_id) -> found",
                "flow",
                refused = "TTRP-EMT-007",
            ),
            pandas(
                "sort downwards",
                "o.sort(by: order_id, dir: desc).select(order_id)",
                "SELECT order_id FROM o ORDER BY order_id DESC",
                sorted = true,
            ),
            pandas(
                "aggregate",
                "o.aggregate(by: status, n: count(order_id))",
                "SELECT status, COUNT(order_id) AS n FROM o GROUP BY status",
            ),
            pandas(
                "a left join",
                "o.join(right: l, type: left, on: left.order_id == right.status).select(left.email, right.order_id)",
                "SELECT a.email, b.order_id FROM o a LEFT JOIN l b ON b.status = a.order_id",
            ),
            pandas(
                "a cross join",
                "o.join(right: l, type: cross).select(left.email, right.order_id)",
                "SELECT a.email, b.order_id FROM o a CROSS JOIN l b",
            ),
            pandas("a union of two tables", "o.union(l)", "SELECT * FROM o UNION ALL SELECT * FROM l"),
            pandas("a union by a named argument", "o.union(right: l)", "SELECT * FROM o UNION ALL SELECT * FROM l"),
            pandas(
                "a union of two chains",
                "o.filter(order_id > 2).select(status).union(l.filter(order_id > 3).select(status)).filter(status > 1)",
                "SELECT status FROM o WHERE order_id > 2 AND status > 1\n" +
                    "UNION ALL SELECT status FROM l WHERE order_id > 3 AND status > 1",
            ),
            unread("a kind of join by another word", "o.join(right: l, kind: left, on: left.order_id == right.status)"),
            unread("a kind of join that is none", "o.join(right: l, type: outer, on: left.order_id == right.status)"),
            unread("a select with a new name", "o.select(order_id, twice: order_id * 2)"),
            unread("a limit with an offset", "o.sort(by: order_id).limit(2, offset: 1)"),
            unread("a filter with two conditions", "o.filter(order_id > 1, status > 1)"),
            TwoEnginesText(
                "sort with the empty values first",
                "o.sort(by: amount, nulls: first).select(order_id, amount)",
                "pandas",
                refused = "TTRP-PD-012",
            ),
        )

    private const val BY_ID = "kind: inner, on: left.order_id = right.order_id"

    /** A table that the filter of [LINES] has left rows out of. Its name is the last part of `files.lines`. */
    private const val LINES = "lines = l -> filter(order_id > 3)\n"

    private fun noTable(
        name: String,
        text: String,
        table: String,
        language: String = "flow",
    ) = TwoEnginesText(name, text, language, refused = "`$table`")

    /** A name that is no variable and no input is refused, also where a variable is called like its last part. */
    private val tableNames =
        listOf(
            noTable(
                "a join with a full name that ends like a variable",
                "${LINES}o -> join(right: files.lines, $BY_ID) -> select(left.email) -> found",
                "files.lines",
            ),
            noTable(
                "a join whose left table is a full name that ends like a variable",
                "${LINES}join(left: files.lines, right: o, $BY_ID) -> select(left.email) -> found",
                "files.lines",
            ),
            noTable(
                "a filter of a full name that ends like a variable",
                "${LINES}filter(files.lines, order_id > 1) -> select(order_id) -> found",
                "files.lines",
            ),
            noTable(
                "a union with a full name that ends like a variable",
                "${LINES}union(o, files.lines) -> found",
                "files.lines",
            ),
            noTable(
                "a join with a table by its full name",
                "o -> join(right: files.lines, $BY_ID) -> select(left.email) -> found",
                "files.lines",
            ),
            noTable(
                "a filter of a table by its full name",
                "filter(files.lines, order_id > 1) -> found",
                "files.lines",
            ),
            noTable(
                "a chain that begins with a full name",
                "files.lines -> filter(order_id > 1) -> found",
                "files.lines",
            ),
            noTable("a union with a table that is not there", "union(o, nowhere) -> found", "nowhere"),
            noTable("a chain that begins with a table that is not there", "nowhere -> union(l) -> found", "nowhere"),
            noTable("a union with a full name in pandas", "o.union(files.lines)", "files.lines", "pandas"),
            noTable(
                "a union with a full name that ends like a variable of pandas",
                "lines = l.filter(order_id > 3)\no.union(files.lines)",
                "files.lines",
                "pandas",
            ),
            noTable(
                "a union with a full name of three parts in pandas",
                "o.union(north.files.lines)",
                "north.files.lines",
                "pandas",
            ),
            noTable(
                "a union with a table that is not there in a sentence",
                "Load o.\nAppend that with nowhere.\nSend that to output found.",
                "nowhere",
                "ttrb",
            ),
            TwoEnginesText(
                "a filter without a table",
                "filter(order_id > 1) -> found",
                "flow",
                refused = "`filter` has no table",
            ),
            TwoEnginesText(
                "a join without its right table",
                "o -> join(kind: cross) -> found",
                "flow",
                refused = "`join` has no right table",
            ),
            // The output would have the rows of the last variable, without the filter.
            noTable(
                "a chain that ends in a name that is no output",
                "a = o -> select(order_id)\na -> filter(order_id > 2) -> fuond",
                "fuond",
            ),
            // An arrow gives nothing a name, so what follows would read nothing.
            noTable(
                "a name after an arrow that is read later",
                "o -> filter(order_id > 2) -> kept\nkept -> select(order_id) -> found",
                "kept",
            ),
            // Read as a name, and the output would have every row of `a`.
            TwoEnginesText(
                "an operation without its brackets",
                "a = o -> select(status)\na -> distinct -> found",
                "flow",
                refused = "`distinct` stands here without its brackets",
            ),
            // Nobody names the output, and it has the last value.
            flow(
                "an output that nobody names, after a chain",
                "a = o -> filter(order_id > 2)\na -> select(order_id)",
                "SELECT order_id FROM o WHERE order_id > 2",
            ),
            flow(
                "an output that nobody names, after a variable",
                "a = o -> filter(order_id > 2)\nb = a -> select(order_id)",
                "SELECT order_id FROM o WHERE order_id > 2",
            ),
            // `<variable>.<port>` is a table too.
            flow(
                "a union of both sides of a branch",
                "b = branch(o, order_id > 2)\nunion(b.true, b.false) -> found",
                "SELECT * FROM o",
            ),
            flow(
                "a join with one side of a branch",
                "b = branch(l, order_id > 2)\no -> join(right: b.true, $BY_ID) -> select(left.email) -> found",
                "SELECT a.email FROM o a JOIN l b ON b.order_id = a.order_id WHERE b.order_id > 2",
            ),
        )

    private const val BOTH = "SELECT * FROM o UNION ALL SELECT * FROM l"

    private fun sentences(
        name: String,
        text: String,
        onDatabase: String,
    ) = TwoEnginesText(name, "$text\nSend that to output found.", "ttrb", onDatabase = onDatabase)

    /** A union has the rows of every table that its text names, the one before the arrow first. */
    private val unions =
        listOf(
            flow("a union after an arrow", "o -> union(l) -> found", BOTH),
            flow(
                "a union of three after an arrow",
                "x = l -> filter(order_id > 3)\no -> union(l, x) -> found",
                "$BOTH UNION ALL SELECT * FROM l WHERE order_id > 3",
            ),
            flow(
                "a union after a chain",
                "o -> filter(status > 1) -> union(l) -> found",
                "SELECT * FROM o WHERE status > 1 UNION ALL SELECT * FROM l",
            ),
            flow("a union after an arrow, with nothing in its brackets", "o -> union() -> found", "SELECT * FROM o"),
            flow(
                "a union of a table twice without an arrow",
                "union(o, o) -> found",
                "SELECT * FROM o UNION ALL SELECT * FROM o",
            ),
            flow(
                "a union of a filtered table and the whole one",
                "o -> filter(status > 1) -> union(o) -> found",
                "SELECT * FROM o WHERE status > 1 UNION ALL SELECT * FROM o",
            ),
            sentences("Append that with a table", "Load o.\nAppend that with l.", BOTH),
            sentences("Append a table with a table", "Append o with l.", BOTH),
            sentences("Append a table that is not the last one", "Load o.\nLoad l.\nAppend o with l.", BOTH),
            sentences(
                "Append twice",
                "Append o with l.\nAppend that with o.",
                "$BOTH UNION ALL SELECT * FROM o",
            ),
            sentences(
                "Append after a sentence that changes the rows",
                "Load o.\nKeep only the rows where status is more than 1.\nAppend that with l.",
                "SELECT * FROM o WHERE status > 1 UNION ALL SELECT * FROM l",
            ),
            sentences(
                "Append two results that have names",
                "Load o.\nKeep only the rows where status is more than 1.\nCall that a.\n" +
                    "Load l.\nKeep only the rows where status is more than 1.\nCall that b.\nAppend a with b.",
                "SELECT * FROM o WHERE status > 1 UNION ALL SELECT * FROM l WHERE status > 1",
            ),
            pandas(
                "a union of three in pandas",
                "o.union(l, o.filter(status > 1))",
                "$BOTH UNION ALL SELECT * FROM o WHERE status > 1",
            ),
            TwoEnginesText(
                "a join after an arrow with another left table",
                "o -> filter(status > 1) -> join(left: l, right: l, $BY_ID) -> select(left.email) -> found",
                "flow",
                refused = "`join` has a left table already",
            ),
            flow(
                "a join after an arrow that names the same left table",
                "o -> join(left: o, right: l, kind: semi, on: left.status = right.status) -> found",
                "SELECT * FROM o WHERE EXISTS (SELECT 1 FROM l WHERE l.status = o.status)",
            ),
            TwoEnginesText(
                "a table before the arrow and in the brackets",
                "o -> union(o, l) -> found",
                "flow",
                refused = "`o` is in this union already",
            ),
            TwoEnginesText(
                "a table before the point and in the brackets",
                "o.union(o, l)",
                "pandas",
                refused = "`o` is in this union already",
            ),
        )

    /** What an operation does not read was left out without a word. */
    private val arguments =
        listOf(
            TwoEnginesText(
                "a filter with two conditions, in the flow form",
                "o -> filter(status > 1, order_id > 2) -> found",
                "flow",
                refused = "`filter` does not read this",
            ),
            TwoEnginesText(
                "a join with two conditions",
                "o -> join(right: l, $BY_ID, on: left.status = right.status) -> select(left.email) -> found",
                "flow",
                refused = "`join` has `on:` twice",
            ),
            TwoEnginesText(
                "a join of a kind that is none",
                "o -> join(right: l, kind: outer, on: left.order_id = right.order_id) -> select(left.email) -> found",
                "flow",
                refused = "a join has no kind `outer`",
            ),
            TwoEnginesText(
                "an aggregate with its groups in the brackets",
                "o -> aggregate(by: status) { n = count(order_id) } -> found",
                "flow",
                refused = "`aggregate` does not read `by:`",
            ),
            TwoEnginesText(
                "a sort that names its way",
                "o -> sort(desc: order_id) -> found",
                "flow",
                refused = "`sort` does not read `desc:`",
            ),
            TwoEnginesText(
                "a filter that is not written right",
                "o -> fliter(status > 1) -> found",
                "flow",
                refused = "`fliter` is no operation",
            ),
            TwoEnginesText(
                "a filter inside a union",
                "o -> union(filter(l, status > 1)) -> found",
                "flow",
                refused = "`filter` stands inside `union`",
            ),
            flow(
                "a filter with its table in the brackets",
                "filter(o, status > 1) -> found",
                "SELECT * FROM o WHERE status > 1",
            ),
            flow(
                "a limit with its table in the brackets",
                "x = o -> sort(order_id)\nlimit(x, 2) -> found",
                "SELECT * FROM o ORDER BY order_id LIMIT 2",
            ),
        )

    val all: List<TwoEnginesText> =
        selects + conditions + subqueries + joins + decimals + groups + wholeNumbers + sorts + sets + otherLanguages +
            tableNames + unions + arguments
}
