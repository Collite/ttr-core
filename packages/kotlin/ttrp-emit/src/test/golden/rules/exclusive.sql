WITH s0 AS MATERIALIZED (
  SELECT p."order_number" AS k0
  FROM orders p
),
s1 AS MATERIALIZED (
  SELECT p.*,
         CAST(:missing AS BIGINT) AS c0
  FROM s0 p
),
s2 AS MATERIALIZED (
  SELECT p.*,
         (p.c0 IS NULL) AS c1,
         ((p.c0 <= CAST(0 AS BIGINT) OR p.c0 IS NULL) IS TRUE) AS c2,
         ((p.c0 > CAST(0 AS BIGINT)) IS TRUE) AS c3
  FROM s1 p
),
s3 AS MATERIALIZED (
  SELECT p.*,
         (CASE WHEN p.c2 THEN 1 ELSE 0 END + CASE WHEN p.c3 THEN 1 ELSE 0 END) AS c4
  FROM s2 p
),
s4 AS MATERIALIZED (
  SELECT p.*,
         (p.c4 = 0) AS c5,
         (p.c4 > 1) AS c6
  FROM s3 p
),
s5 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c1 THEN 'missing_input' WHEN p.c5 THEN 'no_row' WHEN p.c6 THEN 'two_rows' END AS c7,
         CASE WHEN p.c1 THEN concat_ws(', ', CASE WHEN p.c1 THEN 'missing' END) WHEN p.c5 THEN concat_ws(', ', CASE WHEN p.c5 THEN 'stock' END) WHEN p.c6 THEN concat_ws(', ', CASE WHEN p.c6 THEN 'stock' END) END AS c8,
         '{"bindings":[' || '' || '],"tables":[' || '{"table":"stock","mode":"exclusive","rows":[' || CASE WHEN p.c2 THEN '{"row":1,"fired":true}' ELSE '{"row":1,"fired":false,"failed":{"column":"missing","test":"<= 0, null","actual":' || COALESCE(CAST(p.c0 AS TEXT), 'null') || '}}' END || ',' || CASE WHEN p.c3 THEN '{"row":2,"fired":true}' ELSE '{"row":2,"fired":false,"failed":{"column":"missing","test":"> 0","actual":' || COALESCE(CAST(p.c0 AS TEXT), 'null') || '}}' END || ']}' || ']}' AS c9
  FROM s4 p
),
s6 AS MATERIALIZED (
  SELECT p.*,
         CASE WHEN p.c7 IS NULL THEN CASE WHEN p.c2 THEN 1 WHEN p.c3 THEN 2 ELSE 3 END END AS c10
  FROM s5 p
)
SELECT p.k0 AS "order_number",
       CASE p.c10 WHEN 1 THEN CAST('release' AS TEXT) WHEN 2 THEN CAST('hand_over' AS TEXT) END AS route,
       CASE p.c10 WHEN 2 THEN CAST(COALESCE(CAST(p.c0 AS TEXT), '') || ' are missing' AS TEXT) END AS because,
       p.c7 AS ttr_refused,
       p.c8 AS ttr_refused_names,
       p.c9 AS ttr_explain
FROM s6 p
ORDER BY p.k0
