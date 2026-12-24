WITH s0 AS MATERIALIZED (
  SELECT p."order_number" AS k0
  FROM orders p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         CAST(:owed AS BIGINT) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         (p.c0 IS NULL) AS c1,
         CAST(p.c0 AS BIGINT) AS c2
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         (((p.c2 > CAST(100 AS BIGINT))) IS TRUE) AS c3
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c3 THEN 1 ELSE 2 END AS c4
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         CASE p.c4 WHEN 1 THEN CAST('high' AS TEXT) WHEN 2 THEN CAST('low' AS TEXT) END AS c5,
         CASE p.c4 WHEN 1 THEN CAST(COALESCE(CAST(p.c2 AS TEXT), '') AS TEXT) END AS c6
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         (((NOT (p.c5 = 'low')) OR p.c5 IS NULL) IS TRUE) AS c7,
         (((p.c0 >= CAST(1 AS BIGINT) AND p.c0 < CAST(50 AS BIGINT))) IS TRUE) AS c8,
         CASE WHEN p.c1 THEN 'missing_input' END AS c9,
         CASE WHEN p.c1 THEN concat_ws(', ', CASE WHEN p.c1 THEN 'owed' END) END AS c10
  FROM s5 p
)
SELECT p.k0 AS "order_number",
       CASE CASE WHEN p.c9 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 3 ELSE r.n END WHEN 1 THEN CAST('ask' AS TEXT) WHEN 2 THEN CAST('note' AS TEXT) WHEN 3 THEN CAST('nothing' AS TEXT) END AS route,
       CASE CASE WHEN p.c9 IS NOT NULL THEN NULL WHEN r.n = 0 THEN 3 ELSE r.n END WHEN 1 THEN CAST(COALESCE(p.c6, '') AS TEXT) END AS because,
       p.c9 AS ttr_refused,
       p.c10 AS ttr_refused_names
FROM s6 p JOIN (VALUES (0), (1), (2)) AS r(n) ON CASE WHEN p.c9 IS NOT NULL THEN r.n = 0 ELSE CASE r.n WHEN 0 THEN NOT (p.c7 OR p.c8) WHEN 1 THEN p.c7 WHEN 2 THEN p.c8 END END
ORDER BY p.k0, r.n
